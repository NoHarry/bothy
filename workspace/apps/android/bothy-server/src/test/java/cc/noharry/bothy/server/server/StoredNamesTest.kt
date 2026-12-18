package cc.noharry.bothy.server.server

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.androiduse.appserver.loadAndroidUseEnabled
import cc.noharry.agent.appserver.image.loadImageModelConfig
import cc.noharry.agent.appserver.memory.userMemoryEnabled
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.McpServerKind
import cc.noharry.bothy.server.mcp.McpSecrets
import cc.noharry.bothy.server.mcp.loadMcpProviders
import cc.noharry.bothy.server.mcp.loadMcpServers
import cc.noharry.bothy.server.mcp.saveMcpServer
import cc.noharry.bothy.server.model.FetchFallback
import cc.noharry.bothy.server.model.ProviderConfig
import cc.noharry.bothy.server.model.SearchBackend
import cc.noharry.bothy.server.tools.loadSubagentSettings
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class StoredNamesTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val workspace get() = File(app.filesDir, "runtime-debug-workspace")

    @org.junit.Before
    fun isolateLocalOverrides() {
        ProviderConfig.includeLocalOverridesByDefault = false
    }

    @After
    fun bareHost() {
        ProviderConfig.includeLocalOverridesByDefault = true
        BothyServer.resetForTests()
    }

    @Test fun retiredCompanionPreferencesAndPlaintextCredentialsAreRemovedOnUpgrade() {
        prefs("debug_companion").edit().putString("service", "retired").commit()
        val keys = File(app.noBackupFilesDir, "companion-keys").apply { mkdirs() }
        File(keys, "retired-api-key").writeText("fixture-retired-credential")
        prefs("debug_voice").edit().putBoolean("keep_history", true).commit()
        StoredNames.migrate(app)
        StoredNames.migrate(app)
        assertFalse(File(app.dataDir, "shared_prefs/debug_companion.xml").exists())
        assertFalse(keys.exists())
        assertTrue(prefs("debug_voice").getBoolean("keep_history", false))
    }

    @Test
    fun theModelKeyMovesAndASetupThatWasDoneStaysDone() {
        seedV030ModelKey()
        prefs("debug_onboarding").edit().putBoolean("started", true).putBoolean("done", true).commit()

        StoredNames.migrate(app)

        val config = ProviderConfig.load(app, includeLocalOverrides = false)
        assertEquals("deepseek-anthropic", config.activeProfileId)
        assertEquals(V030_KEY, config.activeProfile.apiKey)
        assertTrue(config.isReady(config.activeProfile))
        assertFalse(Onboarding.needed(app))
        assertFalse(Onboarding.needed(app))
        assertNoOldNames()
    }

    @Test
    fun aSetupWhoseKeyDidNotComeOverShowsAgain() {
        prefs("debug_provider_config").edit().putBoolean("manual_profile_enabled", true).putString("selected_profile_id", "deepseek-anthropic").commit()
        prefs("debug_onboarding").edit().putBoolean("started", true).putBoolean("done", true).commit()

        StoredNames.migrate(app)

        assertTrue(Onboarding.needed(app))
        assertNoOldNames()
    }

    @Test
    fun aSetupNeverFinishedIsNotCheckedAgainAndOneWithoutModelSettingsStaysDone() {
        prefs("debug_onboarding").edit().putBoolean("started", true).putBoolean("done", true).commit()
        prefs("debug_user_memory").edit().putBoolean("enabled", false).commit()

        StoredNames.migrate(app)

        assertFalse(Onboarding.needed(app))
    }

    @Test
    fun mcpServersTheirTokensAndTheConnectionSettingsAreReadWhereTheyMoved() {
        prefs("debug_mcp_servers").edit().putString("servers", """[{"id":"maps","label":"地图","kind":"HTTP","enabled":true,"url":"https://mcp.example.com/mcp"}]""").commit()
        val legacySecret = File(app.noBackupFilesDir, "mcp-secrets/maps.json").apply { parentFile!!.mkdirs() }
        legacySecret.writeText("""{"token":"tok-v030","headers":{},"query":{}}""")
        prefs("debug_mcp_provider_config").edit().putBoolean("mcp_provider_tools_json", true).commit()
        prefs("debug_search_backend").edit().putBoolean("deepseek-anthropic", true).commit()
        prefs("debug_fetch_fallback").edit().putBoolean("enabled", false).commit()
        prefs("debug_subagents").edit().putBoolean("allow_device_control", true).putBoolean("enabled", false).commit()
        prefs("debug_image_model").edit().putBoolean("enabled", true).putString("base_url", "https://images.example.com/v1").putString("model", "draw").commit()

        StoredNames.migrate(app)

        val server = loadMcpServers(app).single()
        assertEquals("maps" to "https://mcp.example.com/mcp", server.id to server.url)
        assertTrue(legacySecret.isFile)
        assertEquals(emptyMap<String, String>(), McpSecrets.requestHeaders(app, "maps"))
        val blankEdit = saveMcpServer(app, McpServerDraft("maps", "地图", McpServerKind.HTTP, url = "https://mcp.example.com/mcp"))
        assertNotNull(blankEdit)
        val migrated = saveMcpServer(app, McpServerDraft("maps", "地图", McpServerKind.HTTP, url = "https://mcp.example.com/mcp", token = "tok-v100"))
        assertNull(migrated)
        assertFalse(legacySecret.exists())
        assertEquals(mapOf("Authorization" to "Bearer tok-v100"), McpSecrets.requestHeaders(app, "maps"))
        assertTrue(loadMcpProviders(app).first { it.id == "tools_json" }.enabled)
        assertTrue(SearchBackend.usesApi(app, "deepseek-anthropic"))
        assertFalse(FetchFallback.enabled(app))
        val subagents = loadSubagentSettings(app)
        assertTrue(subagents.allowDeviceControl && !subagents.enabled)
        assertEquals("draw", loadImageModelConfig(app).model)
        assertNoOldNames()
    }

    @Test
    fun switchesTurnedOffStayOff() {
        prefs("debug_user_memory").edit().putBoolean("enabled", false).commit()
        prefs("debug_android_use").edit().putBoolean("enabled", false).commit()

        StoredNames.migrate(app)

        assertFalse(userMemoryEnabled(app))
        assertFalse(loadAndroidUseEnabled(app))
        assertNoOldNames()
    }

    @Test
    fun conversationsMoveIntoTheDirectoryTheServerListsUnchanged() {
        val meta = """{"schemaVersion":1,"sessionId":"debug-session-1","title":"导航回家","updatedAtEpochMillis":2,"turnCount":1,"compactedSummary":""}"""
        val turn = """{"schemaVersion":1,"turnId":"t1","sessionId":"debug-session-1","userText":"导航回家","finalResponse":"好的"}"""
        File(workspace, "debug-sessions/debug-session-1/meta.json").apply { parentFile!!.mkdirs() }.writeText(meta)
        File(workspace, "debug-sessions/debug-session-1/turns.jsonl").writeText(turn + "\n")
        File(workspace, "debug-sessions/index.json").writeText("{}")

        StoredNames.migrate(app)

        assertEquals(meta, File(workspace, "sessions/debug-session-1/meta.json").readText())
        assertEquals(turn + "\n", File(workspace, "sessions/debug-session-1/turns.jsonl").readText())
        assertNoOldNames()
    }

    @Test
    fun whatBothNamesHoldKeepsTheNewAndDropsTheOld() {
        prefs("app_server_user_memory").edit().putBoolean("enabled", true).commit()
        prefs("debug_user_memory").edit().putBoolean("enabled", false).putString("note", "old only").commit()
        File(workspace, "sessions/s1/meta.json").apply { parentFile!!.mkdirs() }.writeText("new")
        File(workspace, "debug-sessions/s1/meta.json").apply { parentFile!!.mkdirs() }.writeText("old")
        File(workspace, "debug-sessions/s2/meta.json").apply { parentFile!!.mkdirs() }.writeText("only old")
        File(workspace, "debug-sessions/index.json").writeText("{}")

        StoredNames.migrate(app)

        assertEquals(mapOf("enabled" to true, "note" to "old only"), prefs("app_server_user_memory").all)
        assertEquals("new", File(workspace, "sessions/s1/meta.json").readText())
        assertEquals("only old", File(workspace, "sessions/s2/meta.json").readText())
        assertFalse(File(workspace, "sessions/index.json").exists())
        assertNoOldNames()
    }

    @Test
    fun aSecondStartFindsNothingAndNothingOddStopsTheStart() {
        File(app.dataDir, "shared_prefs/debug_subagent_types.xml").apply { parentFile!!.mkdirs() }.writeText("<map><boolean name=")
        workspace.mkdirs()
        File(workspace, "debug-sessions").writeText("not a directory")
        seedV030ModelKey()

        StoredNames.migrate(app)
        val moved = prefs("app_server_provider_config").all
        StoredNames.migrate(app)

        assertEquals(moved, prefs("app_server_provider_config").all)
        assertNoOldNames()
    }

    private fun seedV030ModelKey() {
        prefs("debug_provider_config").edit()
            .putBoolean("manual_profile_enabled", true)
            .putString("selected_profile_id", "deepseek-anthropic")
            .putString("profile.deepseek_anthropic.label", "deepseek anthropic")
            .putString("profile.deepseek_anthropic.provider", "anthropic")
            .putString("profile.deepseek_anthropic.api_key", V030_KEY)
            .putString("profile.deepseek_anthropic.model", "deepseek-flash")
            .putString("profile.deepseek_anthropic.base_url", "https://api.deepseek.com/anthropic")
            .putString("profile.deepseek_anthropic.endpoint", "messages")
            .putString("ANTHROPIC_API_KEY", V030_KEY)
            .putString("ANTHROPIC_MODEL", "deepseek-flash")
            .putString("ANTHROPIC_BASE_URL", "https://api.deepseek.com/anthropic")
            .commit()
    }

    private fun assertNoOldNames() {
        val left = StoredNames.RENAMED_PREFS.map { it.first }.filter { File(app.dataDir, "shared_prefs/$it.xml").exists() }
        assertEquals(emptyList<String>(), left)
        assertFalse(File(workspace, "debug-sessions").exists())
    }

    private fun prefs(name: String) = app.getSharedPreferences(name, Context.MODE_PRIVATE)

    private companion object {
        const val V030_KEY = "sk-v030-test"
    }
}
