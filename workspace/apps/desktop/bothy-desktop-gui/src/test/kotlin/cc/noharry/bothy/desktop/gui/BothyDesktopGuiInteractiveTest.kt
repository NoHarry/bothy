package cc.noharry.bothy.desktop.gui

import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import cc.noharry.bothy.client.state.AppLanguage
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.AppThemeMode
import cc.noharry.bothy.client.state.InMemoryPreferencesStorage
import cc.noharry.bothy.desktop.gui.shell.DesktopWorkbenchApp
import cc.noharry.bothy.desktop.gui.shell.WorkbenchShortcutAction
import cc.noharry.bothy.desktop.gui.shell.WorkbenchShortcutBridge
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class BothyDesktopGuiInteractiveTest {

    @Test
    fun workbenchEndToEndInteractiveFlowsAndSnapshots() {
        val tempRoot = Files.createTempDirectory("bothy-gui-e2e-")
        val ws = tempRoot.resolve("demo-workspace").also { Files.createDirectories(it) }
        val siblingWs = tempRoot.resolve("picked-workspace").also { Files.createDirectories(it) }
        val storage = tempRoot.resolve("storage")
        val cfgFile = tempRoot.resolve("config.json")
        Files.writeString(ws.resolve("README.md"), "# Demo Workspace\n")
        Files.writeString(cfgFile, """{"model":"mock/default","approvalMode":"approve_all"}""")
        val prefs = AppPreferences(
            storage = InMemoryPreferencesStorage(),
            initial = AppPreferencesSnapshot(
                language = AppLanguage.ZH,
                themeMode = AppThemeMode.LIGHT,
                activeWorkspace = ws.toString(),
            ),
        )
        val overrides = DesktopConfigOverrides(
            workspaceDir = ws,
            storageDir = storage,
            configFile = cfgFile,
            protocol = "mock",
            model = "default",
            approvalPolicy = "approve_all",
        )
        val session = runBlocking { openDesktopGuiSession(overrides, sharedPreferences = prefs) }
        val captureDir = System.getenv("BOTHY_CAPTURE_GUI_DIR")?.takeIf { it.isNotBlank() }?.let(Path::of)
        try {
            runInteractiveWorkbenchAudit(session, siblingWs, captureDir)
        } finally {
            session.close()
            tempRoot.toFile().deleteRecursively()
        }
    }

    private fun runInteractiveWorkbenchAudit(session: DesktopGuiSession, siblingWs: Path, captureDir: Path?) {
        val shortcuts = WorkbenchShortcutBridge()
        val switchedWorkspaces = mutableListOf<Path>()
        val pickerInvoked = mutableListOf<Path>()
        runDesktopComposeUiTest(width = 1360, height = 860) {
            setContent {
                DesktopWorkbenchApp(
                    store = session.store,
                    preferences = session.preferences,
                    workspaceRoot = session.workspaceDir,
                    onSwitchWorkspace = { switchedWorkspaces.add(it) },
                    shortcutBridge = shortcuts,
                    onPickWorkspaceDirectory = { current -> pickerInvoked.add(current); siblingWs },
                )
            }
            waitForIdle()
            verifyWelcomeAndSlashPopup(captureDir)
            verifyConversationTurn(session, captureDir)
            verifyCommandPaletteAndZoom(shortcuts, captureDir)
            verifySettingsModalFlows(shortcuts, captureDir)
            verifyInspectorAndSidebar(shortcuts, captureDir)
            verifyWorkspaceFolderPicker(siblingWs, pickerInvoked, switchedWorkspaces)
        }
    }

    private fun ComposeUiTest.verifyWorkspaceFolderPicker(
        siblingWs: Path,
        pickerInvoked: List<Path>,
        switchedWorkspaces: List<Path>,
    ) {
        onNodeWithContentDescription("添加项目目录").performClick()
        waitUntil(timeoutMillis = 3_000L) { switchedWorkspaces.isNotEmpty() }
        waitForIdle()
        assertTrue("Expected native picker hook to be invoked", pickerInvoked.size == 1)
        assertTrue(
            "Expected onSwitchWorkspace with $siblingWs, got $switchedWorkspaces",
            switchedWorkspaces.lastOrNull()?.normalize() == siblingWs.toAbsolutePath().normalize(),
        )
    }

    private fun ComposeUiTest.verifyWelcomeAndSlashPopup(captureDir: Path?) {
        onNodeWithText("梳理项目架构").assertIsDisplayed()
        onNodeWithText("工具与插件").assertIsDisplayed()
        captureIfRequested(captureDir, "01_welcome.png")

        onNode(hasSetTextAction()).performClick()
        onNode(hasSetTextAction()).performTextInput("/")
        waitForIdle()
        onNodeWithText("/models").assertIsDisplayed()
        captureIfRequested(captureDir, "02_slash_popup.png")
        onNode(hasSetTextAction()).performTextReplacement("")
        waitForIdle()
    }

    private fun ComposeUiTest.verifyConversationTurn(session: DesktopGuiSession, captureDir: Path?) {
        onNodeWithText("梳理项目架构").performClick()
        waitForIdle()
        onNodeWithContentDescription("发送").performClick()
        try {
            waitUntil(timeoutMillis = 10_000L) {
                onAllNodesWithText("Mock response.", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (t: Throwable) {
            val st = session.store.state.value
            throw AssertionError(
                "Timed out waiting for Mock response. phase=${st.connectionPhase}, " +
                    "isRunning=${st.isRunning}, lastActionError=${st.lastActionError}, items=${st.items.size}",
                t,
            )
        }
        waitForIdle()
        onAllNodesWithText("总结当前仓库", substring = true).onFirst().assertIsDisplayed()
        onAllNodesWithText("Mock response.", substring = true).onFirst().assertIsDisplayed()
        captureIfRequested(captureDir, "03_conversation.png")

        onNodeWithContentDescription("上下文窗口").performClick()
        waitForIdle()
        onNodeWithText("上下文窗口").assertIsDisplayed()
        onNodeWithText("可用空间").assertIsDisplayed()
        captureIfRequested(captureDir, "11_context_window_popover.png")
        onAllNodes(isRoot()).onLast().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
    }

    private fun ComposeUiTest.verifyCommandPaletteAndZoom(shortcuts: WorkbenchShortcutBridge, captureDir: Path?) {
        assertTrue(shortcuts.dispatch(WorkbenchShortcutAction.OPEN_COMMAND_PALETTE))
        waitForIdle()
        onAllNodesWithText("新建对话").onFirst().assertIsDisplayed()
        captureIfRequested(captureDir, "04_command_palette.png")
        assertTrue(shortcuts.dispatch(WorkbenchShortcutAction.ESCAPE))
        waitForIdle()

        assertTrue(shortcuts.dispatch(WorkbenchShortcutAction.ZOOM_IN))
        assertTrue(shortcuts.dispatch(WorkbenchShortcutAction.ZOOM_IN))
        waitForIdle()
        captureIfRequested(captureDir, "05_zoomed.png")
        assertTrue(shortcuts.dispatch(WorkbenchShortcutAction.ZOOM_RESET))
        waitForIdle()
    }

    private fun ComposeUiTest.verifySettingsModalFlows(shortcuts: WorkbenchShortcutBridge, captureDir: Path?) {
        assertTrue(shortcuts.dispatch(WorkbenchShortcutAction.OPEN_SETTINGS))
        waitForIdle()
        onNodeWithText("模型与服务商").performClick()
        waitForIdle()
        captureIfRequested(captureDir, "06_settings_models.png")

        onAllNodesWithText("工具与插件").onLast().performClick()
        waitForIdle()
        onAllNodesWithText("ACP", substring = true).onFirst().assertIsDisplayed()
        captureIfRequested(captureDir, "07_settings_tools_acp.png")

        onNodeWithText("快捷键").performClick()
        waitForIdle()
        onNodeWithText("放大 / 缩小字号").assertIsDisplayed()
        captureIfRequested(captureDir, "08_settings_shortcuts.png")

        assertTrue(shortcuts.dispatch(WorkbenchShortcutAction.ESCAPE))
        waitForIdle()
    }

    private fun ComposeUiTest.verifyInspectorAndSidebar(shortcuts: WorkbenchShortcutBridge, captureDir: Path?) {
        assertTrue(shortcuts.dispatch(WorkbenchShortcutAction.TOGGLE_RIGHT_INSPECTOR))
        waitForIdle()
        onNodeWithText("ACP").performClick()
        waitForIdle()
        captureIfRequested(captureDir, "09_inspector_acp.png")

        assertTrue(shortcuts.dispatch(WorkbenchShortcutAction.TOGGLE_RIGHT_INSPECTOR))
        assertTrue(shortcuts.dispatch(WorkbenchShortcutAction.TOGGLE_LEFT_SIDEBAR))
        waitForIdle()
        assertTrue(shortcuts.dispatch(WorkbenchShortcutAction.TOGGLE_LEFT_SIDEBAR))
        waitForIdle()
    }

    private fun ComposeUiTest.captureIfRequested(dir: Path?, filename: String) {
        if (dir == null) return
        Files.createDirectories(dir)
        val bmp = onAllNodes(isRoot()).onLast().captureToImage().asSkiaBitmap()
        val data = Image.makeFromBitmap(bmp).encodeToData(EncodedImageFormat.PNG) ?: return
        Files.write(dir.resolve(filename), data.bytes)
    }
}
