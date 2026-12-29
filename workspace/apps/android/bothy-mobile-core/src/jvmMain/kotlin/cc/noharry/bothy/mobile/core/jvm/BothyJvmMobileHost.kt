package cc.noharry.bothy.mobile.core.jvm

import cc.noharry.agent.appserver.JvmAppServerHost
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.models.CoreModelsPlugin
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.kit.workspace.VirtualWorkspaceAdapter
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.vfs.VfsFileSource
import cc.noharry.agent.vfs.VfsFileSystem
import cc.noharry.agent.vfs.VfsMount
import cc.noharry.agent.vfs.VfsMountMode
import cc.noharry.agent.vfs.VfsPath
import cc.noharry.agent.vfs.VfsWorkspaceManifest
import cc.noharry.bothy.mobile.core.MOBILE_INITIAL_APPROVAL_MODE
import cc.noharry.bothy.mobile.core.MOBILE_SERVER_NAME
import cc.noharry.bothy.mobile.core.MOBILE_SERVER_VERSION
import cc.noharry.bothy.mobile.core.MOBILE_SYSTEM_INSTRUCTIONS
import cc.noharry.bothy.mobile.core.MobileConfigPersistence
import cc.noharry.bothy.mobile.core.MobilePlanModePlugin
import cc.noharry.bothy.mobile.core.clearAllSessionsPaginated
import cc.noharry.bothy.mobile.core.createMobilePluginBundle
import cc.noharry.bothy.mobile.core.mobileProfilePolicy
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * JVM host factory assembling [JvmAppServerHost] with the shared pure-KMP `:bothy-mobile-core`
 * plugin bundle (`models`, `mobile-core`, `mobile-frontier`, `cards`, `pages`, `memory`) for
 * Desktop GUI and JVM tests.
 */
object BothyJvmMobileHost {
    fun open(
        profileDir: File,
        configPersistence: MobileConfigPersistence? = null,
        extraPlugins: List<AppServerPlugin> = emptyList(),
        bindableProviders: () -> List<ToolProvider> = { emptyList() },
        allowUnsignedPackages: Boolean = false,
        profileId: String = "mobile-jvm",
    ): JvmAppServerHost {
        val activeStore = AtomicReference<SessionStore?>(null)
        val activeHost = AtomicReference<JvmAppServerHost?>(null)
        val clearCounter = AtomicLong(0L)
        val planModeSupplier: () -> Boolean = { activeHost.get()?.server?.currentConfig()?.planMode == true }
        val bundle = createMobilePluginBundle(
            profileRoot = profileDir.absolutePath,
            extraPluginIds = extraPlugins.map { it.pluginId },
            bindableProviders = bindableProviders,
            sessionStoreProvider = { activeStore.get() },
            onClearSessions = {
                val host = checkNotNull(activeHost.get()) { "JVM mobile host is not started." }
                clearAllSessionsPaginated(
                    openChannel = { host.openInProcessChannel(connectionId = "jvm-data-clear-${clearCounter.incrementAndGet()}") },
                    clientName = "bothy-jvm-clear",
                )
            },
            planModeSupplier = planModeSupplier,
            workspaceAdapterProvider = { buildJvmWorkspaceAdapter(profileDir) },
        )
        val wrappedExtra = extraPlugins.map { MobilePlanModePlugin(it, planModeSupplier) }
        val opened = JvmAppServerHost.open(
            profileDir = profileDir,
            clientFactory = CoreModelsPlugin.clientFactory(),
            serverName = MOBILE_SERVER_NAME,
            profilePolicy = mobileProfilePolicy(allowUnsignedPackages = allowUnsignedPackages),
            plugins = bundle.plugins + wrappedExtra,
            configure = { base ->
                activeStore.set(base.store)
                jvmMobileServerConfig(base, profileId, configPersistence)
            },
        )
        activeHost.set(opened)
        return opened
    }

    private fun jvmMobileServerConfig(
        base: AppServerConfig,
        profileId: String,
        configPersistence: MobileConfigPersistence?,
    ): AppServerConfig = AppServerConfig(
        store = base.store,
        clientFactory = base.clientFactory,
        serverName = MOBILE_SERVER_NAME,
        serverVersion = MOBILE_SERVER_VERSION,
        profileId = profileId,
        profilePolicy = base.profilePolicy,
        initialApprovalMode = MOBILE_INITIAL_APPROVAL_MODE,
        officialEndpoints = CoreModelsPlugin.officialEndpoints(),
        configFileReader = configPersistence?.let { it::readConfigBytes },
        configFileWriter = configPersistence?.let { it::writeConfigBytes },
        systemInstructions = MOBILE_SYSTEM_INSTRUCTIONS,
        plugins = base.plugins,
    )

    private fun buildJvmWorkspaceAdapter(profileDir: File): VirtualWorkspaceAdapter {
        val wsDir = File(profileDir, "workspace").apply { mkdirs() }
        val scratchDir = File(profileDir, "scratch").apply { mkdirs() }
        val wsSource = VfsFileSource(wsDir)
        val scratchSource = VfsFileSource(scratchDir)
        val manifest = VfsWorkspaceManifest(
            schemaVersion = 1,
            vfsContractVersion = "1.0",
            bundleVersion = null,
            workspaceRoot = VfsPath("/"),
            mounts = listOf(
                VfsMount("workspace", "file://workspace", VfsPath("/workspace"), VfsMountMode.READ_WRITE, 10),
                VfsMount("scratch", "file://scratch", VfsPath("/scratch"), VfsMountMode.READ_WRITE, 20),
            ),
        )
        return VirtualWorkspaceAdapter(VfsFileSystem(manifest) { uri ->
            if (uri == "file://scratch") scratchSource else wsSource
        })
    }
}
