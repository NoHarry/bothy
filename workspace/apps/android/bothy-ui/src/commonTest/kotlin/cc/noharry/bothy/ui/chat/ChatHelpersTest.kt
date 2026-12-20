package cc.noharry.bothy.ui.chat

import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.view.BoundCall
import cc.noharry.agent.appserver.protocol.view.ChoiceOffer
import cc.noharry.agent.appserver.protocol.view.ChoiceOption
import cc.noharry.agent.appserver.protocol.view.SliderOffer
import cc.noharry.agent.appserver.protocol.view.SwitchOffer
import cc.noharry.bothy.client.state.ApprovalSessionKey
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.ConnectionPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ChatHelpersTest {
    @Test
    fun parseMarkdownCoversHeadingsInlinesAndCodeFence() {
        val sample = """
            # Hello **World**

            Text with *italic*, ~~strike~~, `code()`, and [link](https://example.com).

            ```kotlin
            val x = 1
            val y = 2
            ```
        """.trimIndent()

        val blocks = parseMarkdownBlocks(sample)
        assertEquals(3, blocks.size)
        val heading = assertIs<MarkdownBlock.Heading>(blocks[0])
        assertEquals(1, heading.level)
        assertTrue(heading.inlines.any { it is MarkdownInline.Strong })

        val paragraph = assertIs<MarkdownBlock.Paragraph>(blocks[1])
        assertTrue(paragraph.inlines.any { it is MarkdownInline.Emphasis })
        assertTrue(paragraph.inlines.any { it is MarkdownInline.Strikethrough })
        assertTrue(paragraph.inlines.any { it is MarkdownInline.InlineCode && it.code == "code()" })
        assertTrue(paragraph.inlines.any { it is MarkdownInline.Link && it.destination == "https://example.com" })

        val codeBlock = assertIs<MarkdownBlock.CodeBlock>(blocks[2])
        assertEquals("kotlin", codeBlock.language)
        assertEquals("val x = 1\nval y = 2", codeBlock.code)
    }

    @Test
    fun parseMarkdownCoversListsBlockQuoteRuleAndTable() {
        val sample = """
            > Quoted line

            - First
            - Second

            1. One
            2. Two

            ---

            | Name | Score |
            | --- | --- |
            | Alice | 10 |
        """.trimIndent()

        val blocks = parseMarkdownBlocks(sample)
        assertEquals(5, blocks.size)
        assertIs<MarkdownBlock.BlockQuote>(blocks[0])
        val unordered = assertIs<MarkdownBlock.ListBlock>(blocks[1])
        assertEquals(false, unordered.ordered)
        assertEquals(2, unordered.items.size)

        val ordered = assertIs<MarkdownBlock.ListBlock>(blocks[2])
        assertEquals(true, ordered.ordered)
        assertEquals(2, ordered.items.size)

        assertIs<MarkdownBlock.HorizontalRule>(blocks[3])

        val table = assertIs<MarkdownBlock.Table>(blocks[4])
        assertEquals(2, table.headers.size)
        assertEquals(1, table.rows.size)
    }

    @Test
    fun extractSafeHtmlBlocksStripsScriptsStylesIframesAndDecodesEntities() {
        val html = """
            <html>
              <head><style>body{color:red;}</style></head>
              <body>
                <script>alert('xss')</script>
                <iframe src="https://evil.example">hidden</iframe>
                <!-- comment -->
                <h1>Report &amp; Summary</h1>
                <div><p>Line 1<br/>Line 2 &lt;ok&gt;</p></div>
                <ul><li>Bullet &quot;A&quot;</li></ul>
                <table><tr><td>Col1</td><td>Col2</td></tr></table>
              </body>
            </html>
        """.trimIndent()

        val blocks = extractSafeHtmlBlocks(html)
        assertEquals(
            listOf(
                HtmlSafeBlock(HtmlBlockKind.HEADING, "Report & Summary"),
                HtmlSafeBlock(HtmlBlockKind.PARAGRAPH, "Line 1\nLine 2 <ok>"),
                HtmlSafeBlock(HtmlBlockKind.BULLET, "Bullet \"A\""),
                HtmlSafeBlock(HtmlBlockKind.ROW, "Col1 | Col2"),
            ),
            blocks,
        )
    }

    @Test
    fun controlPanelReconciliationPreservesEditsAndRemapsReorderedChoices() {
        val call = BoundCall("dev", "set", "dev__set", "{}")
        val slider = SliderOffer("Volume", call, "v", 0.0, 100.0, 10.0, 20.0, "%", integer = true)
        val toggle = SwitchOffer("Heat", call, call, value = false)
        val choice = ChoiceOffer(
            label = "Mode",
            options = listOf(ChoiceOption("Auto", call), ChoiceOption("Cool", call)),
            value = listOf(0),
            multiple = false,
        )

        val initial = reconcileControlPanelState(ControlPanelSnapshot(), listOf(slider, toggle, choice))
        assertEquals(9, composeSliderSteps(slider))
        val edited = initial
            .withEditedValue(initial.controlKeys[0], 50.0)
            .withEditedValue(initial.controlKeys[1], true)
            .withEditedValue(initial.controlKeys[2], listOf(1))

        val reorderedChoice = choice.copy(
            options = listOf(ChoiceOption("Cool", call), ChoiceOption("Auto", call)),
        )
        val reconciled = reconcileControlPanelState(edited, listOf(slider, toggle, reorderedChoice))
        assertEquals(listOf(50.0, true, listOf(0)), reconciled.orderedValues(listOf(slider, toggle, reorderedChoice)))
    }

    @Test
    fun parseMarkdownHandlesStreamingUnclosedCodeFenceAndTaskCheckboxes() {
        val streaming = """
            - [x] Done task
            - [ ] Pending task

            ```python
            def greet():
                return "hi"
        """.trimIndent()
        val blocks = parseMarkdownBlocks(streaming)
        assertEquals(2, blocks.size)
        val list = assertIs<MarkdownBlock.ListBlock>(blocks[0])
        assertEquals(true, list.items[0].checkbox)
        assertEquals(false, list.items[1].checkbox)
        val code = assertIs<MarkdownBlock.CodeBlock>(blocks[1])
        assertEquals("python", code.language)
        assertTrue(code.code.contains("def greet():"))
    }

    @Test
    fun formatToolDurationFormatsMillisAndTenthsOfSecond() {
        assertEquals(null, formatToolDuration(0L, 100L))
        assertEquals(null, formatToolDuration(100L, null))
        assertEquals(null, formatToolDuration(200L, 100L))
        assertEquals("450ms", formatToolDuration(1_000L, 1_450L))
        assertEquals("1.3s", formatToolDuration(1_000L, 2_260L))
        assertEquals("2.0s", formatToolDuration(1_000L, 3_000L))
    }

    @Test
    fun resolveTranscriptApprovalReopenPreservesSessionIdAcrossSessions() {
        val focusedReq = ApprovalRequestParams(
            sessionId = "session-focused",
            turnId = "turn-1",
            approvalId = "apr-1",
            callId = "call-1",
            tool = "shell",
            argumentsJson = "{}",
            domain = "shell",
            reason = "run command",
        )
        val otherReq = ApprovalRequestParams(
            sessionId = "session-other",
            turnId = "turn-2",
            approvalId = "apr-1",
            callId = "call-2",
            tool = "shell",
            argumentsJson = "{}",
            domain = "shell",
            reason = "run command",
        )
        val state = BothyState(
            connectionPhase = ConnectionPhase.CONNECTED,
            focusedSessionId = "session-focused",
            scopedReverseApprovals = mapOf(
                ApprovalSessionKey("session-focused", "apr-1") to focusedReq,
                ApprovalSessionKey("session-other", "apr-1") to otherReq,
            ),
        )

        assertEquals("apr-1" to "session-focused", resolveTranscriptApprovalReopen(state, "apr-1", null))
        assertEquals("apr-1" to "session-other", resolveTranscriptApprovalReopen(state, "apr-1", "session-other"))
        assertEquals(null, resolveTranscriptApprovalReopen(state, "apr-1", "session-missing"))
    }
}
