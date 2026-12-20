package cc.noharry.bothy.desktop.gui.shell

import androidx.compose.ui.input.key.Key
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.ConnectionPhase
import cc.noharry.bothy.client.state.InMemoryPreferencesStorage
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopWorkbenchLogicTest {

    @Test
    fun clampLeftAndRightWidthsRespectBoundsAndCenterMinimum() {
        assertEquals(LEFT_SIDEBAR_MIN_DP, clampLeftSidebarWidth(100f, 1360f, 380f, true), 0.01f)
        assertEquals(LEFT_SIDEBAR_MAX_DP, clampLeftSidebarWidth(500f, 1360f, 380f, true), 0.01f)
        // Tight viewport: 1100 - 460 (center) - 4 - 384 (right+div) = 252
        assertEquals(252f, clampLeftSidebarWidth(340f, 1100f, 380f, true), 0.01f)

        assertEquals(RIGHT_INSPECTOR_MIN_DP, clampRightInspectorWidth(120f, 1360f, 260f, true), 0.01f)
        assertEquals(RIGHT_INSPECTOR_MAX_DP, clampRightInspectorWidth(900f, 1600f, 260f, true), 0.01f)
        // Tight viewport: 1100 - 460 - 4 - 264 = 372
        assertEquals(372f, clampRightInspectorWidth(500f, 1100f, 260f, true), 0.01f)
    }

    @Test
    fun resolveSplitWidthsPreservesCenterMinimumAcrossWindowSizes() {
        val state = SplitLayoutState(leftWidthDp = 280f, rightWidthDp = 420f, leftOpen = true, rightOpen = true)
        val wide = resolveSplitWidths(state, 1360f)
        assertTrue(wide.showLeft && wide.showRight)
        assertEquals(280f, wide.leftWidthDp, 0.01f)
        assertEquals(420f, wide.rightWidthDp, 0.01f)
        assertTrue(wide.centerWidthDp >= CENTER_MIN_DP)

        val medium = resolveSplitWidths(state, 1020f)
        assertTrue(medium.showLeft && medium.showRight)
        assertTrue(medium.rightWidthDp < 420f)
        assertTrue(medium.centerWidthDp >= CENTER_MIN_DP)

        // At 900dp, both sidebars cannot coexist with 460dp center -> right inspector wins, left hides
        val narrow = resolveSplitWidths(state, 900f)
        assertFalse(narrow.showLeft)
        assertTrue(narrow.showRight)
        assertTrue(narrow.centerWidthDp >= CENTER_MIN_DP)

        val collapsed = resolveSplitWidths(SplitLayoutState(leftOpen = false, rightOpen = false), 1200f)
        assertFalse(collapsed.showLeft)
        assertFalse(collapsed.showRight)
        assertEquals(1200f, collapsed.centerWidthDp, 0.01f)
    }

    @Test
    fun shortcutsMapAllWorkbenchChordsAndRejectInvalidModifiers() {
        assertEquals(WorkbenchShortcutAction.NEW_THREAD, resolveWorkbenchShortcut(Key.N, true, true))
        assertEquals(WorkbenchShortcutAction.TOGGLE_LEFT_SIDEBAR, resolveWorkbenchShortcut(Key.B, true, true))
        assertEquals(WorkbenchShortcutAction.TOGGLE_RIGHT_INSPECTOR, resolveWorkbenchShortcut(Key.Backslash, true, true))
        assertEquals(WorkbenchShortcutAction.OPEN_SETTINGS, resolveWorkbenchShortcut(Key.Comma, true, true))
        assertEquals(WorkbenchShortcutAction.OPEN_COMMAND_PALETTE, resolveWorkbenchShortcut(Key.K, true, true))
        assertEquals(WorkbenchShortcutAction.ZOOM_IN, resolveWorkbenchShortcut(Key.Equals, true, true))
        assertEquals(WorkbenchShortcutAction.ZOOM_IN, resolveWorkbenchShortcut(Key.Equals, true, true, hasShift = true))
        assertEquals(WorkbenchShortcutAction.ZOOM_OUT, resolveWorkbenchShortcut(Key.Minus, true, true))
        assertEquals(WorkbenchShortcutAction.ZOOM_RESET, resolveWorkbenchShortcut(Key.Zero, true, true))
        assertEquals(WorkbenchShortcutAction.ESCAPE, resolveWorkbenchShortcut(Key.Escape, true, false))

        assertNull(resolveWorkbenchShortcut(Key.K, isKeyDown = false, hasPrimaryModifier = true))
        assertNull(resolveWorkbenchShortcut(Key.K, isKeyDown = true, hasPrimaryModifier = false))
        assertNull(resolveWorkbenchShortcut(Key.K, isKeyDown = true, hasPrimaryModifier = true, hasShift = true))
        assertNull(resolveWorkbenchShortcut(Key.K, isKeyDown = true, hasPrimaryModifier = true, hasAlt = true))
        assertEquals("⌘K", shortcutHint("K", isMac = true))
        assertEquals("Ctrl+K", shortcutHint("K", isMac = false))
    }

    @Test
    fun workspaceListDeduplicatesAndAlwaysIncludesActiveWorkspace() {
        val list = buildSidebarWorkspaceList(
            savedWorkspaces = listOf("/Users/dev/alpha/", "/Users/dev/beta", "/Users/dev/alpha"),
            activeWorkspace = "/Users/dev/gamma/",
        )
        assertEquals(listOf("/Users/dev/alpha", "/Users/dev/beta", "/Users/dev/gamma"), list)
        assertEquals("/", normalizeWorkspacePath("/"))
        assertTrue(shouldRefreshGitAfterRun(wasRunning = true, isRunning = false))
        assertFalse(shouldRefreshGitAfterRun(wasRunning = false, isRunning = true))
        assertFalse(shouldRefreshGitAfterRun(wasRunning = true, isRunning = true))
    }

    @Test
    fun sidebarThreadSectionsSeparatePinnedAndFilterSearchQueries() {
        val dayMs = 86_400_000L
        val todayStart = 10_000L * dayMs
        val sessions = listOf(
            SessionSummaryDto(sessionId = "s-pinned", title = "Release Checklist", updatedAtEpochMillis = todayStart - 10 * dayMs),
            SessionSummaryDto(sessionId = "s-today", title = "Fix Desktop Layout", updatedAtEpochMillis = todayStart + 1000L),
            SessionSummaryDto(sessionId = "s-yest", title = "Git Diff Inspector", updatedAtEpochMillis = todayStart - 1000L),
            SessionSummaryDto(sessionId = "s-old", title = "Legacy Migration", updatedAtEpochMillis = todayStart - 30 * dayMs),
        )
        val sections = buildSidebarThreadSections(
            sessions = sessions,
            pinnedSessionIds = setOf("s-pinned"),
            searchQuery = "",
            strings = AppStrings.EN,
            todayStartMillis = todayStart,
        )
        assertEquals(listOf("s-pinned"), sections.pinned.map { it.sessionId })
        assertEquals(listOf("today", "yesterday", "older"), sections.dateGroups.map { it.key })

        val filtered = buildSidebarThreadSections(
            sessions = sessions,
            pinnedSessionIds = setOf("s-pinned"),
            searchQuery = "desktop",
            strings = AppStrings.EN,
            todayStartMillis = todayStart,
        )
        assertTrue(filtered.pinned.isEmpty())
        assertEquals(listOf("s-today"), filtered.dateGroups.flatMap { it.threads }.map { it.sessionId })
    }

    @Test
    fun commandPaletteFiltersActionsAndRanksPinnedThreadsFirst() {
        val actions = defaultCommandPaletteActions(AppStrings.EN, isMac = true)
        assertEquals(12, actions.size)
        val sessions = listOf(
            SessionSummaryDto(sessionId = "t1", title = "Refactor parser", updatedAtEpochMillis = 2000L),
            SessionSummaryDto(sessionId = "t2", title = "Refactor shell", updatedAtEpochMillis = 1000L),
        )
        val all = filterCommandPaletteItems("", actions, sessions, setOf("t2"), setOf("t1"), AppStrings.EN)
        val threads = all.filterIsInstance<CommandPaletteItem.Thread>()
        assertEquals(listOf("t2", "t1"), threads.map { it.sessionId })

        val gitMatches = filterCommandPaletteItems("git diff", actions, sessions, emptySet(), emptySet(), AppStrings.EN)
        assertTrue(gitMatches.filterIsInstance<CommandPaletteItem.Action>().any { it.id == CommandPaletteActionId.OPEN_CHANGES })

        val threadMatches = filterCommandPaletteItems("refactor shell", actions, sessions, setOf("t2"), emptySet(), AppStrings.EN)
        assertEquals(listOf("t2"), threadMatches.filterIsInstance<CommandPaletteItem.Thread>().map { it.sessionId })

        assertEquals(
            "Connected · Local",
            formatSidebarConnectionLabel(ConnectionPhase.CONNECTED, TransportKind.EMBEDDED, "127.0.0.1", 8080, AppStrings.EN),
        )
        assertEquals(
            "Remote 10.0.0.5:9090",
            formatSidebarConnectionLabel(ConnectionPhase.CONNECTED, TransportKind.TCP, "10.0.0.5", 9090, AppStrings.EN),
        )
    }

    @Test
    fun escapeResolutionFollowsModalBeforeInterruptPriority() {
        assertEquals(EscapeResolution.CLOSE_COMMAND_PALETTE, resolveWorkbenchEscape(true, true, true, true))
        assertEquals(EscapeResolution.CLOSE_SETTINGS_MODAL, resolveWorkbenchEscape(false, true, true, true))
        assertEquals(EscapeResolution.CLOSE_ELICITATION_MODAL, resolveWorkbenchEscape(false, false, true, true))
        assertEquals(EscapeResolution.INTERRUPT_TURN, resolveWorkbenchEscape(false, false, false, true))
        assertEquals(EscapeResolution.PASS_THROUGH, resolveWorkbenchEscape(false, false, false, false))
    }

    @Test
    fun workspaceResolutionAndSwitchingValidateDirectories() {
        val dirA = Files.createTempDirectory("bothy-ws-a")
        val dirB = Files.createTempDirectory("bothy-ws-b")
        try {
            val prefs = AppPreferences(
                storage = InMemoryPreferencesStorage(),
                initial = AppPreferencesSnapshot(activeWorkspace = dirA.toString()),
            )
            assertEquals(dirB.toAbsolutePath().normalize(), resolveInitialWorkspaceDir(DesktopConfigOverrides(workspaceDir = dirB), prefs, dirA))
            assertEquals(dirA.toAbsolutePath().normalize(), resolveInitialWorkspaceDir(DesktopConfigOverrides(), prefs, dirB))
            assertNull(resolveWorkspaceSwitchTarget(dirA, dirA.toString()))
            assertNull(resolveWorkspaceSwitchTarget(dirA, dirA.resolve("does-not-exist").toString()))
            assertEquals(dirB.toAbsolutePath().normalize(), resolveWorkspaceSwitchTarget(dirA, dirB.toString()))

            assertEquals("@src/App.kt", formatFileMentionInsert("src/App.kt"))
            assertEquals("@src/App.kt", formatFileMentionInsert("@src/App.kt"))
            assertEquals("Bothy — my-repo", formatWorkbenchWindowTitle("my-repo"))
            assertEquals("Bothy", formatWorkbenchWindowTitle("  "))

            val k1 = DesktopTransportKey(TransportKind.EMBEDDED, "127.0.0.1", 8080)
            val k2 = DesktopTransportKey(TransportKind.TCP, "127.0.0.1", 8080)
            assertFalse(shouldReconnectDesktopTransport(null, k1))
            assertFalse(shouldReconnectDesktopTransport(k1, k1))
            assertTrue(shouldReconnectDesktopTransport(k1, k2))
        } finally {
            dirA.toFile().deleteRecursively()
            dirB.toFile().deleteRecursively()
        }
    }

    @Test
    fun sidebarProjectsPartitionAndFlatThreadsSupportShowMoreAndSearch() {
        val partition = partitionSidebarWorkspaces(
            savedWorkspaces = listOf("/Users/dev/alpha", "/Users/dev/beta/", "/Users/dev/gamma"),
            activeWorkspace = "/Users/dev/beta",
        )
        assertEquals("/Users/dev/beta", partition.activeWorkspace)
        assertEquals(listOf("/Users/dev/alpha", "/Users/dev/gamma"), partition.otherWorkspaces)

        val sessions = (1..8).map { i ->
            SessionSummaryDto(sessionId = "s$i", title = "Thread $i", updatedAtEpochMillis = i * 1000L)
        }
        val collapsed = buildSidebarFlatThreads(sessions, pinnedSessionIds = setOf("s7"), searchQuery = "", strings = AppStrings.EN)
        assertEquals(6, collapsed.threads.size)
        assertEquals(2, collapsed.hiddenCount)
        assertEquals("s7", collapsed.threads.first().sessionId)

        val expanded = buildSidebarFlatThreads(sessions, pinnedSessionIds = setOf("s7"), searchQuery = "", strings = AppStrings.EN, expanded = true)
        assertEquals(8, expanded.threads.size)
        assertEquals(0, expanded.hiddenCount)

        val filtered = buildSidebarFlatThreads(sessions, pinnedSessionIds = setOf("s7"), searchQuery = "thread 8", strings = AppStrings.EN)
        assertEquals(listOf("s8"), filtered.threads.map { it.sessionId })
        assertEquals(0, filtered.hiddenCount)
    }

    @Test
    fun compactRelativeTimeBadgeCapAndFooterStatusFormatCleanly() {
        val now = 1_000_000_000_000L
        assertEquals("", formatCompactRelativeTime(0L, now))
        assertEquals("1m", formatCompactRelativeTime(now - 5_000L, now))
        assertEquals("12m", formatCompactRelativeTime(now - 12 * 60_000L, now))
        assertEquals("3h", formatCompactRelativeTime(now - 3 * 3_600_000L, now))
        assertEquals("6d", formatCompactRelativeTime(now - 6 * 86_400_000L, now))
        assertEquals("2mo", formatCompactRelativeTime(now - 65 * 86_400_000L, now))
        assertEquals("1y", formatCompactRelativeTime(now - 400 * 86_400_000L, now))

        assertEquals("", formatCompactBadgeCount(0))
        assertEquals("7", formatCompactBadgeCount(7))
        assertEquals("99", formatCompactBadgeCount(99))
        assertEquals("99+", formatCompactBadgeCount(427))

        assertEquals("本地", formatSidebarFooterStatus(ConnectionPhase.CONNECTED, TransportKind.EMBEDDED, AppStrings.ZH))
        assertEquals("Remote", formatSidebarFooterStatus(ConnectionPhase.CONNECTED, TransportKind.TCP, AppStrings.EN))
        assertEquals("连接中", formatSidebarFooterStatus(ConnectionPhase.CONNECTING, TransportKind.EMBEDDED, AppStrings.ZH))
        assertEquals("Offline", formatSidebarFooterStatus(ConnectionPhase.DISCONNECTED, TransportKind.EMBEDDED, AppStrings.EN))

        assertTrue(shouldFetchMoreSessionsForSearch("auth", connected = true, hasMoreSessions = true, isLoading = false))
        assertFalse(shouldFetchMoreSessionsForSearch("   ", connected = true, hasMoreSessions = true, isLoading = false))
        assertFalse(shouldFetchMoreSessionsForSearch("auth", connected = false, hasMoreSessions = true, isLoading = false))
        assertFalse(shouldFetchMoreSessionsForSearch("auth", connected = true, hasMoreSessions = false, isLoading = false))
        assertFalse(shouldFetchMoreSessionsForSearch("auth", connected = true, hasMoreSessions = true, isLoading = true))
    }
}
