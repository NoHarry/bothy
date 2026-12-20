package cc.noharry.bothy.client

import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.ConfiguredModelMeta
import cc.noharry.bothy.client.state.createJvmPreferencesStorage
import java.util.UUID
import java.util.prefs.Preferences as JavaPreferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class JvmAppPreferencesTest {
    @Test
    fun jvmPreferencesRoundTripsWorkspacesAndPinnedSessions() = runBlocking {
        val nodePath = "cc/noharry/bothy/client/test/${UUID.randomUUID()}"
        try {
            val storage = createJvmPreferencesStorage(nodePath)
            val prefs = AppPreferences(storage)
            prefs.addWorkspace("/Users/dev/project-a")
            prefs.addWorkspace("/Users/dev/project-b")
            prefs.setActiveWorkspace("/Users/dev/project-b")
            prefs.togglePinnedSession("sess-1")
            prefs.togglePinnedSession("sess-2")

            val reloaded = AppPreferences(createJvmPreferencesStorage(nodePath)).apply { load() }
            assertEquals(listOf("/Users/dev/project-b", "/Users/dev/project-a"), reloaded.workspaces)
            assertEquals("/Users/dev/project-b", reloaded.activeWorkspace)
            assertEquals(setOf("sess-1", "sess-2"), reloaded.pinnedSessionIds)

            reloaded.removeWorkspace("/Users/dev/project-b")
            reloaded.removeWorkspace("/Users/dev/project-a")
            reloaded.togglePinnedSession("sess-1")
            reloaded.togglePinnedSession("sess-2")

            val cleared = AppPreferences(createJvmPreferencesStorage(nodePath)).apply { load() }
            assertTrue(cleared.workspaces.isEmpty())
            assertEquals("", cleared.activeWorkspace)
            assertTrue(cleared.pinnedSessionIds.isEmpty())
        } finally {
            runCatching {
                val node = JavaPreferences.userRoot().node(nodePath)
                node.removeNode()
                node.flush()
            }
        }
    }

    @Test
    fun jvmPreferencesRoundTripsLargeProviderModelCatalogBeyond8KbLimit() = runBlocking {
        val nodePath = "cc/noharry/bothy/client/test/${UUID.randomUUID()}"
        try {
            val largeCatalog = (1..150).map { i ->
                ConfiguredModelMeta(
                    id = "provider-org/model-catalog-entry-name-$i",
                    enabled = i % 2 == 0,
                    contextWindow = 128_000 + i * 1000,
                    supportsImages = i % 3 == 0,
                    supportsReasoning = i % 5 == 0,
                )
            }
            val prefs = AppPreferences(createJvmPreferencesStorage(nodePath))
            prefs.setProviderModelCatalog("openrouter", largeCatalog)

            val reloaded = AppPreferences(createJvmPreferencesStorage(nodePath)).apply { load() }
            assertEquals(largeCatalog, reloaded.providerModelCatalogs["openrouter"])

            reloaded.setProviderModelCatalog("openrouter", emptyList())
            val cleared = AppPreferences(createJvmPreferencesStorage(nodePath)).apply { load() }
            assertTrue(cleared.providerModelCatalogs.isEmpty())
        } finally {
            runCatching {
                val node = JavaPreferences.userRoot().node(nodePath)
                node.removeNode()
                node.flush()
            }
        }
    }
}
