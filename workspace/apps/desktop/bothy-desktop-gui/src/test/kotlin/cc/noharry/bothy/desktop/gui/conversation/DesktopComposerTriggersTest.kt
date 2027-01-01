package cc.noharry.bothy.desktop.gui.conversation

import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.ConfiguredModelMeta
import cc.noharry.bothy.client.state.TodoItem
import cc.noharry.bothy.client.state.TodoStatus
import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto
import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopComposerTriggersTest {
    @Test
    fun detectActiveSlashQueryMatchesLeadingSlashWithoutWhitespace() {
        assertEquals("", detectActiveSlashQuery("/"))
        assertEquals("mod", detectActiveSlashQuery("/mod"))
        assertEquals("worktrees", detectActiveSlashQuery("/worktrees"))
        assertNull(detectActiveSlashQuery(""))
        assertNull(detectActiveSlashQuery("hello"))
        assertNull(detectActiveSlashQuery(" /new"))
        assertNull(detectActiveSlashQuery("/new extra"))
        assertNull(detectActiveSlashQuery("/new\nline2"))
        assertNull(detectActiveSlashQuery("please run /undo"))
    }

    @Test
    fun filterSlashCommandsSupportsPrefixAndLocalizedTitle() {
        assertEquals(DESKTOP_SLASH_COMMANDS.size, filterSlashCommands("").size)
        val modMatches = filterSlashCommands("mod")
        assertEquals(listOf("/models"), modMatches.map { it.command })
        val zhMatches = filterSlashCommands("工作树")
        assertEquals(listOf("/worktrees"), zhMatches.map { it.command })
        val expectedBuiltins = setOf("/new", "/models", "/undo", "/changes", "/files", "/worktrees", "/swarm", "/settings", "/clear")
        assertTrue(DESKTOP_SLASH_COMMANDS.map { it.command }.toSet().containsAll(expectedBuiltins))
    }

    @Test
    fun detectActiveAtMentionMatchesTrailingTokenAndIgnoresEmails() {
        assertEquals(AtMentionMatch(0, 1, ""), detectActiveAtMention("@"))
        assertEquals(AtMentionMatch(0, 11, "src/Main.k"), detectActiveAtMention("@src/Main.k"))
        assertEquals(AtMentionMatch(7, 15, "build.g"), detectActiveAtMention("Review @build.g"))
        assertEquals(AtMentionMatch(8, 12, "app"), detectActiveAtMention("line 1\n(@app"))
        assertNull(detectActiveAtMention(""))
        assertNull(detectActiveAtMention("hello @src/Main.kt "))
        assertNull(detectActiveAtMention("email user@example.com"))
    }

    @Test
    fun applyAtMentionReplacesMatchedTokenWithTrailingSpace() {
        val draft = "Please inspect @src/Main"
        val match = detectActiveAtMention(draft)!!
        assertEquals(
            "Please inspect @src/main/kotlin/Main.kt ",
            applyAtMention(draft, match, "./src/main/kotlin/Main.kt"),
        )
        assertEquals("@README.md ", applyAtMention("@RE", AtMentionMatch(0, 3, "RE"), "README.md"))
    }

    @Test
    fun appendInsertedSnippetJoinsCleanlyWithSpacing() {
        assertEquals("@src/App.kt ", appendInsertedSnippet("", "@src/App.kt"))
        assertEquals("Explain @src/App.kt ", appendInsertedSnippet("Explain", "@src/App.kt"))
        assertEquals("Explain @src/App.kt ", appendInsertedSnippet("Explain ", "@src/App.kt"))
    }

    @Test
    fun extractToolCallSummaryExtractsCommandsPathsAndSearchQueries() {
        val execSummary = extractToolCallSummary(
            toolName = "exec_command",
            argumentsJson = """{"command": "git status\n--short"}""",
        )
        assertEquals("git status --short", execSummary.command)
        assertNull(execSummary.filePath)
        assertEquals("git status --short", execSummary.displayText)

        val readSummary = extractToolCallSummary(
            toolName = "read_file",
            argumentsJson = """{"file_path": "./workspace/apps/desktop/build.gradle.kts"}""",
        )
        assertNull(readSummary.command)
        assertEquals("workspace/apps/desktop/build.gradle.kts", readSummary.filePath)
        assertEquals("workspace/apps/desktop/build.gradle.kts", readSummary.displayText)

        val searchSummary = extractToolCallSummary(
            toolName = "search",
            argumentsJson = """{"query": "DesktopConversationPane", "path": "src/main"}""",
        )
        assertEquals("src/main", searchSummary.filePath)
        assertEquals("DesktopConversationPane · src/main", searchSummary.displayText)
    }

    @Test
    fun extractToolCallDiffLinesBuildsSyntaxLinesFromEditFileArgs() {
        val editArgs = """
            {
              "path": "src/App.kt",
              "old_string": "val a = 1\nval b = 2\nval c = 3",
              "new_string": "val a = 1\nval b = 42\nval c = 3"
            }
        """.trimIndent()
        val lines = extractToolCallDiffLines(editArgs)
        assertEquals(
            listOf(
                ToolDiffLine(ToolDiffLineKind.CONTEXT, "  val a = 1"),
                ToolDiffLine(ToolDiffLineKind.REMOVED, "- val b = 2"),
                ToolDiffLine(ToolDiffLineKind.ADDED, "+ val b = 42"),
                ToolDiffLine(ToolDiffLineKind.CONTEXT, "  val c = 3"),
            ),
            lines,
        )
    }

    @Test
    fun extractToolCallDiffLinesParsesUnifiedDiffOutput() {
        val unified = """
            --- a/Foo.kt
            +++ b/Foo.kt
            @@ -1,2 +1,2 @@
            -oldLine()
            +newLine()
             keep()
        """.trimIndent()
        val lines = extractToolCallDiffLines(argumentsJson = """{"path": "Foo.kt"}""", resultJson = unified)
        assertEquals(ToolDiffLineKind.HEADER, lines[0].kind)
        assertEquals(ToolDiffLineKind.HEADER, lines[2].kind)
        assertEquals(ToolDiffLineKind.REMOVED, lines[3].kind)
        assertEquals(ToolDiffLineKind.ADDED, lines[4].kind)
        assertEquals(ToolDiffLineKind.CONTEXT, lines[5].kind)
    }

    @Test
    fun formatToolCallCollapsedLabelProducesQuietVerbAndShortTarget() {
        val readSummary = ToolCallSummary(filePath = "workspace/apps/desktop/DesktopTopChrome.kt", preview = "workspace/apps/desktop/DesktopTopChrome.kt")
        assertEquals("Read DesktopTopChrome.kt", formatToolCallCollapsedLabel("read_file", readSummary, isRunning = false, isZh = false))
        assertEquals("正在读取 DesktopTopChrome.kt", formatToolCallCollapsedLabel("read_file", readSummary, isRunning = true, isZh = true))

        val editSummary = ToolCallSummary(filePath = "src/BothyState.kt", preview = "src/BothyState.kt")
        assertEquals("Edited BothyState.kt", formatToolCallCollapsedLabel("edit_file", editSummary, isRunning = false, isZh = false))

        val cmdSummary = ToolCallSummary(command = "./gradlew test", preview = "./gradlew test")
        assertEquals("Ran ./gradlew test", formatToolCallCollapsedLabel("exec_command", cmdSummary, isRunning = false, isZh = false))
        assertEquals("正在运行 ./gradlew test", formatToolCallCollapsedLabel("exec_command", cmdSummary, isRunning = true, isZh = true))

        val mcpSummary = ToolCallSummary(preview = "repo=bothy")
        assertEquals("list_issues · repo=bothy", formatToolCallCollapsedLabel("mcp__github__list_issues", mcpSummary, isRunning = false, isZh = false))
    }

    @Test
    fun formatModelContextShortAndFooterTimestampFormatCleanly() {
        assertNull(formatModelContextShort(null))
        assertNull(formatModelContextShort(0))
        assertEquals("512", formatModelContextShort(512))
        assertEquals("8k", formatModelContextShort(8_192))
        assertEquals("128k", formatModelContextShort(128_000))
        assertEquals("200k", formatModelContextShort(200_000))
        assertEquals("1M", formatModelContextShort(1_000_000))
        assertEquals("1M", formatModelContextShort(1_048_576))
        assertEquals("1.5M", formatModelContextShort(1_500_000))

        val now = ZonedDateTime.of(2026, 12, 18, 10, 30, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        val sameDay = ZonedDateTime.of(2026, 12, 18, 5, 24, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        val prevDay = ZonedDateTime.of(2026, 12, 17, 19, 5, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        assertEquals("05:24", formatMessageFooterTime(sameDay, isZh = false, zoneId = ZoneOffset.UTC, nowMillis = now))
        assertEquals("Thu 19:05", formatMessageFooterTime(prevDay, isZh = false, zoneId = ZoneOffset.UTC, nowMillis = now))
        assertEquals("星期四 19:05", formatMessageFooterTime(prevDay, isZh = true, zoneId = ZoneOffset.UTC, nowMillis = now))
        assertNull(formatMessageFooterTime(null, isZh = false))
    }

    @Test
    fun enabledComposerModelsFilterHonorsEnabledCatalogAndSearchQuery() {
        val catalog = listOf(
            ConfiguredModelMeta("deepseek-chat", enabled = true, contextWindow = 128_000, supportsImages = false, supportsReasoning = false),
            ConfiguredModelMeta("deepseek-reasoner", enabled = true, contextWindow = 128_000, supportsImages = true, supportsReasoning = true),
            ConfiguredModelMeta("deepseek-legacy", enabled = false, contextWindow = 32_000),
        )
        val state = BothyState(config = ConfigSnapshotDto(revision = 1L, providerId = "deepseek", model = "deepseek-chat"))
        val prefs = AppPreferencesSnapshot(providerModelCatalogs = mapOf("deepseek" to catalog))
        val enabled = state.enabledComposerModels(prefs)
        assertEquals(listOf("deepseek-chat", "deepseek-reasoner"), enabled.map { it.id })
        assertEquals(listOf("deepseek-reasoner"), filterEnabledComposerModels(enabled, "REASON").map { it.id })
        assertEquals("128k", formatModelContextShort(enabled[1].contextWindow))
        assertEquals(true, enabled[1].supportsImages)
        assertEquals(true, enabled[1].supportsReasoning)
    }

    @Test
    fun extractToolCallDiffLinesPrefersEmbeddedServerJsonDiffOverArguments() {
        val args = """{"path":"src/App.kt","old_string":"fallbackOld","new_string":"fallbackNew"}"""
        val serverResult = """{"ok":true,"path":"src/App.kt","diff":"--- a/src/App.kt\n+++ b/src/App.kt\n@@ -10,2 +10,2 @@\n-serverOld()\n+serverNew()"}"""
        val lines = extractToolCallDiffLines(argumentsJson = args, resultJson = serverResult)
        assertEquals(ToolDiffLineKind.HEADER, lines[0].kind)
        assertEquals("@@ -10,2 +10,2 @@", lines[2].text)
        assertEquals(ToolDiffLine(ToolDiffLineKind.REMOVED, "-serverOld()"), lines[3])
        assertEquals(ToolDiffLine(ToolDiffLineKind.ADDED, "+serverNew()"), lines[4])

        val nestedResult = """{"result":{"files":[{"path":"B.kt","diff":"@@ -1 +1 @@\n-before\n+after"}]}}"""
        val nestedLines = extractToolCallDiffLines(argumentsJson = args, resultJson = nestedResult)
        assertEquals(ToolDiffLine(ToolDiffLineKind.REMOVED, "-before"), nestedLines[1])
        assertEquals(ToolDiffLine(ToolDiffLineKind.ADDED, "+after"), nestedLines[2])
    }

    @Test
    fun resolveComposerSubmitActionHandlesSwarmTasksPlanModeAndTodosSummary() {
        val swarmTask = resolveComposerSubmitAction("/swarm build a snake game") as ComposerSubmitAction.SwarmTask
        assertEquals("build a snake game", swarmTask.task)
        assertTrue("swarm_add" in swarmTask.modelPrompt)
        assertTrue("swarm_wait" in swarmTask.modelPrompt)
        assertTrue("wait_for_updates" !in swarmTask.modelPrompt && "await_results" !in swarmTask.modelPrompt)
        assertTrue("build a snake game" in swarmTask.modelPrompt)
        assertEquals(ComposerSubmitAction.SlashCommand("/swarm"), resolveComposerSubmitAction("/swarm"))
        assertEquals(ComposerSubmitAction.PlanModeCommand(null), resolveComposerSubmitAction("/plan"))
        assertEquals(ComposerSubmitAction.PlanModeCommand(true), resolveComposerSubmitAction("/plan on"))
        assertEquals(ComposerSubmitAction.PlanModeCommand(false), resolveComposerSubmitAction("/plan off"))
        assertEquals(ComposerSubmitAction.SendMessage("hello"), resolveComposerSubmitAction(" hello "))

        val summary = summarizeTodoProgress(
            listOf(
                TodoItem("1", "Analyze", TodoStatus.COMPLETED),
                TodoItem("2", "Patch", TodoStatus.IN_PROGRESS),
                TodoItem("3", "Verify", TodoStatus.PENDING),
            ),
        )
        assertEquals(3, summary.total)
        assertEquals(1, summary.completed)
        assertEquals(1, summary.inProgress)
        assertEquals("Patch", summary.activeItem?.content)
        assertEquals(1f / 3f, summary.fraction, 0.001f)
    }

    @Test
    fun resolveComposerSubmitActionAndPopupCatalogSupportSkillsAndReloadSkills() {
        val skills = listOf(
            DesktopSkillItemDto("code-review", "Review PR diffs carefully", "workspace", ".agents/skills/code-review/SKILL.md"),
            DesktopSkillItemDto("deploy", "Run deployment checklist", "global", "~/.agents/skills/deploy/SKILL.md"),
            DesktopSkillItemDto("models", "Should not shadow built-in /models", "workspace", ".agents/skills/models/SKILL.md"),
        )
        val merged = mergeDesktopSlashCommands(skills)
        assertTrue(merged.any { it.command == "/skills" })
        assertTrue(merged.any { it.command == "/reload-skills" })
        assertTrue(merged.any { it.command == "/code-review" && it.titleEn == "workspace" && it.insertDraftOnSelect })
        assertTrue(merged.any { it.command == "/deploy" && it.titleEn == "global" && it.insertDraftOnSelect })
        assertTrue(merged.first { it.command == "/swarm" }.insertDraftOnSelect)
        assertTrue(!merged.first { it.command == "/models" }.insertDraftOnSelect)
        assertTrue(!merged.first { it.command == "/skills" }.insertDraftOnSelect)
        assertEquals(1, merged.count { it.command == "/models" })

        val filtered = filterSlashCommands("code-r", merged)
        assertEquals(listOf("/code-review"), filtered.map { it.command })

        assertEquals(ComposerSubmitAction.SlashCommand("/skills"), resolveComposerSubmitAction("/skills", skills))
        assertEquals(ComposerSubmitAction.SlashCommand("/reload-skills"), resolveComposerSubmitAction("/reload-skills", skills))

        val noArgs = resolveComposerSubmitAction("/deploy", skills) as ComposerSubmitAction.SkillInvocation
        assertEquals("deploy", noArgs.skillName)
        assertEquals("", noArgs.args)
        assertTrue("read_skill" in noArgs.modelPrompt && "deploy" in noArgs.modelPrompt)

        val withArgs = resolveComposerSubmitAction("/code-review focus on auth.kt", skills) as ComposerSubmitAction.SkillInvocation
        assertEquals("code-review", withArgs.skillName)
        assertEquals("focus on auth.kt", withArgs.args)
        assertTrue("read_skill" in withArgs.modelPrompt && "focus on auth.kt" in withArgs.modelPrompt)
    }
}
