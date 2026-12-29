@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.tools

import android.content.Context
import cc.noharry.agent.appserver.android.SafWorkspaceBridge
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.BasicToolView
import cc.noharry.agent.kit.workspace.VirtualWorkspaceAdapter
import cc.noharry.agent.kit.workspace.VirtualWorkspaceToolProvider
import cc.noharry.agent.vfs.VfsFileSource
import cc.noharry.agent.vfs.VfsFileSystem
import cc.noharry.agent.vfs.VfsMount
import cc.noharry.agent.vfs.VfsMountMode
import cc.noharry.agent.vfs.VfsPath
import cc.noharry.agent.vfs.VfsWorkspaceManifest
import cc.noharry.agent.vfs.saf.SafVfsSource
import java.io.File

private const val BASIC_TOOLS_PREFS = "app_server_basic_tools"
private const val WORKSPACE_ROOT_DIR = "runtime-debug-workspace"

private data class BothyBasicToolSpec(
    val name: String,
    val description: String,
    val defaultEnabled: Boolean = true,
)

private val BOTHY_BASIC_TOOL_SPECS = listOf(
    BothyBasicToolSpec(VirtualWorkspaceToolProvider.TOOL_LIST_DIR, "List workspace and scratch directories."),
    BothyBasicToolSpec(VirtualWorkspaceToolProvider.TOOL_READ_FILE, "Read text files from the workspace with line numbers."),
    BothyBasicToolSpec(VirtualWorkspaceToolProvider.TOOL_GREP, "Search text or regex matches across workspace files."),
    BothyBasicToolSpec(VirtualWorkspaceToolProvider.TOOL_WRITE_FILE, "Create, overwrite, or append workspace files."),
    BothyBasicToolSpec(VirtualWorkspaceToolProvider.TOOL_EDIT_FILE, "Edit workspace files with exact text replacement."),
)

internal fun loadBothyBasicTools(context: Context): List<BasicToolView> {
    val app = context.applicationContext ?: context
    val prefs = app.getSharedPreferences(BASIC_TOOLS_PREFS, Context.MODE_PRIVATE)
    return BOTHY_BASIC_TOOL_SPECS.map { spec ->
        BasicToolView(
            name = spec.name,
            description = spec.description,
            enabled = prefs.getBoolean(spec.name, spec.defaultEnabled),
            required = false,
        )
    }
}

internal fun setBothyBasicTool(context: Context, name: String, enabled: Boolean) {
    if (BOTHY_BASIC_TOOL_SPECS.none { it.name == name }) return
    val app = context.applicationContext ?: context
    app.getSharedPreferences(BASIC_TOOLS_PREFS, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(name, enabled)
        .apply()
}

internal fun enabledBothyBasicToolNames(context: Context): Set<String> {
    val app = context.applicationContext ?: context
    val prefs = app.getSharedPreferences(BASIC_TOOLS_PREFS, Context.MODE_PRIVATE)
    return BOTHY_BASIC_TOOL_SPECS
        .filter { prefs.getBoolean(it.name, it.defaultEnabled) }
        .mapTo(linkedSetOf()) { it.name }
}

internal fun buildBothyWorkspaceAdapter(context: Context): VirtualWorkspaceAdapter {
    val app = context.applicationContext ?: context
    val base = File(app.filesDir, WORKSPACE_ROOT_DIR)
    val privateWorkspace = File(base, "workspace").apply { mkdirs() }
    val scratchDir = File(base, "scratch").apply { mkdirs() }
    val safSource = SafWorkspaceBridge.selectedWorkspace(app)?.let { SafVfsSource.fromTreeUri(app, it.uri) }
    val workspaceSource = safSource ?: VfsFileSource(privateWorkspace)
    val scratchSource = VfsFileSource(scratchDir)
    val manifest = VfsWorkspaceManifest(
        schemaVersion = 1,
        vfsContractVersion = "1.0",
        bundleVersion = null,
        workspaceRoot = VfsPath("/"),
        mounts = listOf(
            VfsMount("workspace", "bothy://workspace", VfsPath("/workspace"), VfsMountMode.READ_WRITE, 10),
            VfsMount("scratch", "bothy://scratch", VfsPath("/scratch"), VfsMountMode.READ_WRITE, 20),
        ),
    )
    val vfs = VfsFileSystem(manifest) { uri ->
        if (uri == "bothy://scratch") scratchSource else workspaceSource
    }
    return VirtualWorkspaceAdapter(vfs)
}

/**
 * First-party KMP 1.0 workspace plugin for Bothy Android (`bothy-server`), exposing the shared
 * [VirtualWorkspaceToolProvider] basic tools (`list_dir`, `read_file`, `grep`, `write_file`, `edit_file`)
 * backed by SAF (when granted via [SafWorkspaceBridge]) or app-private storage, plus `/scratch`.
 */
internal class BothyWorkspacePlugin(private val context: Context) : AppServerPlugin {
    override val pluginId: String = PLUGIN_ID

    private val app: Context = context.applicationContext ?: context

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addToolProvider(
            VirtualWorkspaceToolProvider(
                adapterProvider = { buildBothyWorkspaceAdapter(app) },
                enabledToolsProvider = { enabledBothyBasicToolNames(app) },
            ),
        )
    }

    companion object {
        const val PLUGIN_ID: String = "bothy-workspace"
    }
}
