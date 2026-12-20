package cc.noharry.bothy.desktop.gui

import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BothyDesktopGuiHostTest {
    @Test
    fun desktopGuiSessionConnectsInProcessWithDesktopCapabilities() = runBlocking {
        val tempWorkspace = Files.createTempDirectory("bothy-desktop-gui-ws")
        try {
            openDesktopGuiSession(DesktopConfigOverrides(workspaceDir = tempWorkspace)).use { session ->
                val state = session.store.currentState
                assertTrue("Expected desktop GUI store to connect in-process", state.connected)
                assertEquals("desktop", state.deviceStatus.platform)
                assertTrue(state.deviceStatus.embeddedRuntime)
            }
        } finally {
            tempWorkspace.toFile().deleteRecursively()
        }
    }
}
