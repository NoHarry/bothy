package cc.noharry.bothy.mobile.core

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.kit.compaction.TieredCompactionStrategy
import cc.noharry.agent.kit.workspace.VirtualWorkspaceAdapter
import cc.noharry.agent.kit.workspace.VirtualWorkspaceToolProvider
import cc.noharry.agent.vfs.VfsFileSystem
import cc.noharry.agent.vfs.VfsMemorySource
import cc.noharry.agent.vfs.VfsMount
import cc.noharry.agent.vfs.VfsMountMode
import cc.noharry.agent.vfs.VfsPath
import cc.noharry.agent.vfs.VfsWorkspaceManifest

/**
 * Pure-KMP Frontier Agent plugin shared identically across Android (`BothyMobileServer`),
 * iOS (`BothyIosMobileBridge`), and JVM (`BothyJvmMobileHost`).
 *
 * Registers trusted `ask_user`, `update_todo`, SSRF-guarded `web_fetch`, and shared workspace
 * basic tools (`list_dir`, `read_file`, `grep`, `write_file`, `edit_file`) aligned with Desktop/TUI,
 * plus live checklist and Plan Mode context contributors.
 */
class MobileFrontierPlugin(
    private val planModeSupplier: () -> Boolean = { false },
    webFetchTransport: MobileWebFetchTransport = createDefaultMobileWebFetchTransport(),
    workspaceAdapterProvider: (() -> VirtualWorkspaceAdapter)? = null,
) : AppServerPlugin {
    override val pluginId: String = PLUGIN_ID

    val todoProvider: MobileTodoToolProvider = MobileTodoToolProvider()
    val webProvider: MobileWebToolProvider = MobileWebToolProvider(transport = webFetchTransport)
    private val defaultWorkspaceAdapter: VirtualWorkspaceAdapter by lazy { createDefaultMemoryWorkspaceAdapter() }
    val workspaceProvider: VirtualWorkspaceToolProvider = VirtualWorkspaceToolProvider(
        adapterProvider = workspaceAdapterProvider ?: { defaultWorkspaceAdapter },
    )

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addToolProvider(MobileAskUserToolProvider(runtimeBridge::askQuestion))
        registrar.addToolProvider(todoProvider)
        registrar.addToolProvider(webProvider)
        registrar.addToolProvider(MobilePlanModeToolProvider(workspaceProvider, planModeSupplier))
        registrar.addContextContributor(todoProvider.asContextContributor())
        registrar.addContextContributor(MobilePlanMode.asContextContributor(planModeSupplier))
        registrar.setCompactionStrategy(TieredCompactionStrategy())
        registrar.addTurnLifecycleHook(todoProvider.asTurnLifecycleHook())
    }

    suspend fun clearData(): Boolean {
        todoProvider.clearAll()
        return true
    }

    companion object {
        const val PLUGIN_ID: String = "mobile-frontier"

        private fun createDefaultMemoryWorkspaceAdapter(): VirtualWorkspaceAdapter {
            val workspace = VfsMemorySource()
            val scratch = VfsMemorySource()
            val manifest = VfsWorkspaceManifest(
                schemaVersion = 1,
                vfsContractVersion = "1.0",
                bundleVersion = null,
                workspaceRoot = VfsPath("/"),
                mounts = listOf(
                    VfsMount("workspace", "mem://workspace", VfsPath("/workspace"), VfsMountMode.READ_WRITE, 10),
                    VfsMount("scratch", "mem://scratch", VfsPath("/scratch"), VfsMountMode.READ_WRITE, 20),
                ),
            )
            val vfs = VfsFileSystem(manifest) { uri ->
                if (uri == "mem://scratch") scratch else workspace
            }
            return VirtualWorkspaceAdapter(vfs)
        }
    }
}
