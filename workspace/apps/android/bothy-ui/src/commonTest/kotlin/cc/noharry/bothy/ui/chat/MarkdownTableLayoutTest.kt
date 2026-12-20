package cc.noharry.bothy.ui.chat

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MarkdownTableLayoutTest {
    @Test
    fun emptyAndRaggedRowsProduceUniformColumnCount() {
        assertEquals(emptyList(), computeMarkdownTableColumnWidths(emptyList()))
        assertEquals(emptyList(), computeMarkdownTableColumnWidths(listOf(emptyList())))

        val ragged = listOf(
            listOf(textCell("Col1"), textCell("Col2"), textCell("Col3")),
            listOf(textCell("A"), textCell("B")),
            listOf(textCell("1"), textCell("2"), textCell("3"), textCell("4")),
        )
        val widths = computeMarkdownTableColumnWidths(ragged)
        assertEquals(4, widths.size)
        assertTrue(widths.all { it >= 104.dp })
    }

    @Test
    fun enforcesMinAndMaxColumnWidthBounds() {
        val longText = "Long description segment ".repeat(12)
        val rows = listOf(
            listOf(textCell("ID"), textCell("Details")),
            listOf(textCell("1"), textCell(longText)),
            listOf(textCell("2"), textCell(longText)),
        )

        val defaultWidths = computeMarkdownTableColumnWidths(rows)
        assertEquals(104.dp, defaultWidths[0])
        assertEquals(320.dp, defaultWidths[1])

        val customWidths = computeMarkdownTableColumnWidths(
            rows = rows,
            minColWidth = 80.dp,
            maxColWidth = 220.dp,
        )
        assertEquals(80.dp, customWidths[0])
        assertEquals(220.dp, customWidths[1])
    }

    @Test
    fun weightsCjkCharactersWiderThanAsciiAndMeasuresVisibleText() {
        val asciiTwelve = "abcdefghijkl"
        val cjkTwelve = "核心架构设计原则规范说明"
        val longHiddenUrl = "https://example.com/" + "path/".repeat(40)
        val rows = listOf(
            listOf(textCell("ASCII"), textCell("CJK"), textCell("Link")),
            listOf(
                textCell(asciiTwelve),
                listOf(MarkdownInline.Strong(listOf(MarkdownInline.Text(cjkTwelve)))),
                listOf(MarkdownInline.Link(listOf(MarkdownInline.Text("简述")), longHiddenUrl)),
            ),
        )

        val widths = computeMarkdownTableColumnWidths(rows)
        assertEquals(3, widths.size)
        assertTrue(widths[0] > 104.dp, "Expected 12-char ASCII column above min, got ${widths[0]}")
        assertTrue(widths[1] < 320.dp, "Expected 12-char CJK column below max, got ${widths[1]}")
        assertTrue(widths[1] > widths[0], "Expected CJK (${widths[1]}) > ASCII (${widths[0]})")
        assertEquals(104.dp, widths[2], "Hidden link destination should not inflate column width")
    }

    @Test
    fun singleLongOutlierCellDoesNotBlowOutCompactColumn() {
        val rows = listOf(
            listOf(textCell("ID"), textCell("Status")),
            listOf(textCell("1"), textCell("OK")),
            listOf(textCell("2"), textCell("OK")),
            listOf(textCell("3"), textCell("OK")),
            listOf(textCell("4"), textCell("outlier ".repeat(30))),
        )

        val widths = computeMarkdownTableColumnWidths(rows)
        assertEquals(104.dp, widths[0])
        assertTrue(widths[1] > 104.dp, "Outlier column should expand past min, got ${widths[1]}")
        assertTrue(widths[1] < 320.dp, "Single outlier should not blow out to max, got ${widths[1]}")
    }

    @Test
    fun stretchesColumnsProportionallyToFillAvailableWidthWhenFitting() {
        val rows = listOf(
            listOf(textCell("ID"), textCell("Module"), textCell("Summary")),
            listOf(
                textCell("1"),
                listOf(MarkdownInline.InlineCode("agent-runtime-core")),
                textCell("核心协程状态机与事件总线驱动"),
            ),
            listOf(
                textCell("2"),
                listOf(MarkdownInline.InlineCode("agent-store-flog")),
                textCell("纯 Kotlin 二进制帧日志持久化存储"),
            ),
        )
        val raw = computeMarkdownTableColumnWidths(rows)
        val viewport = 760.dp
        val stretched = computeMarkdownTableColumnWidths(rows, availableWidth = viewport)

        assertEquals(raw.size, stretched.size)
        val totalWithDividers = stretched.fold(0f) { acc, w -> acc + w.value } + (stretched.size - 1)
        assertTrue(abs(totalWithDividers - viewport.value) < 0.01f, "Expected $viewport, got $totalWithDividers")
        for (i in raw.indices) {
            assertTrue(stretched[i] > raw[i], "Expected col $i to stretch: ${stretched[i]} vs ${raw[i]}")
        }
        val rawRatio = raw[2].value / raw[0].value
        val stretchedRatio = stretched[2].value / stretched[0].value
        assertTrue(abs(rawRatio - stretchedRatio) < 0.05f, "Ratio drifted: $rawRatio vs $stretchedRatio")
    }

    @Test
    fun preservesRawWidthsWhenExceedingViewportOrUnbounded() {
        val rows = listOf(
            listOf(textCell("Col1"), textCell("Col2"), textCell("Col3"), textCell("Col4"), textCell("Col5")),
            listOf(
                textCell("agent-api"),
                textCell("agent-models"),
                textCell("agent-store"),
                textCell("agent-runtime"),
                textCell("agent-app-server"),
            ),
        )
        val raw = computeMarkdownTableColumnWidths(rows)

        assertEquals(raw, computeMarkdownTableColumnWidths(rows, availableWidth = 360.dp))
        assertEquals(raw, computeMarkdownTableColumnWidths(rows, availableWidth = Dp.Infinity))
        assertEquals(raw, computeMarkdownTableColumnWidths(rows, availableWidth = Dp.Unspecified))
    }

    @Test
    fun parsedGfmTableProducesAlignedColumnWidths() {
        val markdown = """
            ## 核心架构思想

            | 模块 | 核心职责 | 关键依赖 |
            | --- | --- | --- |
            | `agent-api` | 协程原生契约与 SPI | Coroutines |
            | `agent-store` | 纯 Kotlin `.flog` 帧存储 | CRC32C |
        """.trimIndent()

        val blocks = parseMarkdownBlocks(markdown)
        val table = assertIs<MarkdownBlock.Table>(blocks.last())
        val allRows = buildList {
            if (table.headers.isNotEmpty()) add(table.headers)
            addAll(table.rows)
        }

        val raw = computeMarkdownTableColumnWidths(allRows)
        assertEquals(3, raw.size)
        assertTrue(raw.all { it in 104.dp..320.dp })

        val desktopWidths = computeMarkdownTableColumnWidths(allRows, availableWidth = 800.dp)
        val total = desktopWidths.fold(0f) { acc, w -> acc + w.value } + 2f
        assertTrue(abs(total - 800f) < 0.01f, "Expected 800dp total width, got $total")
    }

    private fun textCell(text: String): List<MarkdownInline> = listOf(MarkdownInline.Text(text))
}
