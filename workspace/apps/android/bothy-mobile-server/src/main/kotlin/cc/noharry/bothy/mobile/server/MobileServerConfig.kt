package cc.noharry.bothy.mobile.server

import android.app.Application
import android.content.Context
import cc.noharry.agent.androiduse.appserver.AndroidUsePlugin
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.android.SafWorkspaceBridge
import cc.noharry.agent.appserver.a2ui.CardsPlugin
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.memory.MemoryPlugin
import cc.noharry.agent.appserver.memory.UserMemoryStore
import cc.noharry.agent.appserver.models.CoreModelsPlugin
import cc.noharry.agent.appserver.pages.PagesPlugin
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.SessionListParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.device.appserver.DeviceToolsPlugin
import cc.noharry.agent.kit.workspace.VirtualWorkspaceAdapter
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.vfs.VfsFileSource
import cc.noharry.agent.vfs.VfsFileSystem
import cc.noharry.agent.vfs.VfsMount
import cc.noharry.agent.vfs.VfsMountMode
import cc.noharry.agent.vfs.VfsPath
import cc.noharry.agent.vfs.VfsWorkspaceManifest
import cc.noharry.agent.vfs.saf.SafVfsSource
import cc.noharry.bothy.mobile.core.MOBILE_INITIAL_APPROVAL_MODE
import cc.noharry.bothy.mobile.core.MOBILE_MEMORY_PAGE
import cc.noharry.bothy.mobile.core.MOBILE_PAGES_RULE
import cc.noharry.bothy.mobile.core.MOBILE_SCENE
import cc.noharry.bothy.mobile.core.MOBILE_SERVER_NAME
import cc.noharry.bothy.mobile.core.MOBILE_SERVER_VERSION
import cc.noharry.bothy.mobile.core.MOBILE_SYSTEM_INSTRUCTIONS
import cc.noharry.bothy.mobile.core.MobileCatalogPlugin
import cc.noharry.bothy.mobile.core.MobileConfigPersistence
import cc.noharry.bothy.mobile.core.MobileFrontierPlugin
import cc.noharry.bothy.mobile.core.MobilePlanModePlugin
import cc.noharry.bothy.mobile.core.MobileRawFileStore
import cc.noharry.bothy.mobile.core.MobileSecretStore
import cc.noharry.bothy.mobile.core.mobileProfilePolicy
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext

internal const val MOBILE_PROFILE_DIR: String = "bothy-mobile-profile"
internal val MOBILE_PLUGIN_IDS: List<String> = listOf(
    "models", "mobile-core", MobileFrontierPlugin.PLUGIN_ID, "android-use", "device-tools", "cards", "pages", "memory",
)

/**
 * Installs the standalone KMP 1.0 [AndroidAppServerHost] for Bothy Mobile with `.flog` storage,
 * shared `:bothy-mobile-core` catalog/persona/frontier/policy, screen automation, device tools,
 * cards, drawn pages, and user memory.
 */
internal fun installMobileHost(app: Application): AndroidAppServerHost {
    AndroidUsePlugin.bindContext(app)
    DeviceToolsPlugin.bindContext(app)
    val hostRef = AtomicReference<AndroidAppServerHost?>(null)
    val storeRef = AtomicReference<SessionStore?>(null)
    val planModeSupplier: () -> Boolean = { hostRef.get()?.server?.currentConfig()?.planMode == true }
    val persistence = MobileConfigPersistence(
        fileStore = AndroidRawConfigFileStore(File(app.filesDir, "bothy-mobile-config.json")),
        secretStore = AndroidNoBackupSecretStore(File(app.noBackupFilesDir, "bothy-mobile-secrets")),
    )
    val frontierPlugin = MobileFrontierPlugin(
        planModeSupplier = planModeSupplier,
        workspaceAdapterProvider = { buildAndroidMobileWorkspaceAdapter(app) },
    )
    val catalogPlugin = MobileCatalogPlugin(
        pluginIdsSupplier = { MOBILE_PLUGIN_IDS },
        registerAppInFront = false,
        onClearData = { also -> clearMobileData(app, hostRef.get(), frontierPlugin, also) },
    )
    val plugins = listOf(
        CoreModelsPlugin,
        catalogPlugin,
        frontierPlugin,
        MobilePlanModePlugin(AndroidUsePlugin, planModeSupplier),
        MobilePlanModePlugin(DeviceToolsPlugin, planModeSupplier),
        CardsPlugin(app),
        PagesPlugin(app, whenToDraw = listOf(MOBILE_PAGES_RULE), storeProvider = { storeRef.get() }),
        MobilePlanModePlugin(MemoryPlugin(app, page = MOBILE_MEMORY_PAGE), planModeSupplier),
    )
    val host = AndroidAppServerHost.install(
        context = app,
        serverName = MOBILE_SERVER_NAME,
        profileName = MOBILE_PROFILE_DIR,
        profilePolicy = mobileProfilePolicy(allowUnsignedPackages = BuildConfig.DEBUG),
        plugins = plugins,
        discoverManifestPlugins = false,
        configure = { base ->
            storeRef.set(base.store)
            buildMobileServerConfig(base, persistence)
        },
    )
    hostRef.set(host)
    return host
}

private fun buildMobileServerConfig(
    base: AppServerConfig,
    persistence: MobileConfigPersistence,
): AppServerConfig = AppServerConfig(
    store = base.store,
    clientFactory = base.clientFactory,
    serverName = MOBILE_SERVER_NAME,
    serverVersion = MOBILE_SERVER_VERSION,
    profileId = "mobile-android",
    profilePolicy = base.profilePolicy,
    initialApprovalMode = MOBILE_INITIAL_APPROVAL_MODE,
    officialEndpoints = CoreModelsPlugin.officialEndpoints(),
    configFileReader = persistence::readConfigBytes,
    configFileWriter = persistence::writeConfigBytes,
    systemInstructions = MOBILE_SYSTEM_INSTRUCTIONS,
    plugins = base.plugins,
)

private const val CLEAR_SESSIONS_PAGE_LIMIT: Int = 200

internal suspend fun clearAllSessionsPaginated(
    pageLimit: Int = CLEAR_SESSIONS_PAGE_LIMIT,
    listPage: suspend (limit: Int) -> List<String>,
    deleteSession: suspend (sessionId: String) -> Unit,
): Int {
    require(pageLimit > 0) { "pageLimit must be positive" }
    val deletedIds = HashSet<String>()
    while (true) {
        val ids = listPage(pageLimit)
        if (ids.isEmpty()) break
        for (sessionId in ids) {
            check(deletedIds.add(sessionId)) {
                "Session $sessionId remained listed after deletion."
            }
            deleteSession(sessionId)
        }
    }
    return deletedIds.size
}

private suspend fun clearMobileData(
    context: Context,
    host: AndroidAppServerHost?,
    frontierPlugin: MobileFrontierPlugin,
    also: List<String>,
): Boolean {
    val activeHost = checkNotNull(host) { "Mobile server host is not initialized." }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val client = AppClient(activeHost.openInProcessChannel(connectionId = "mobile-data-clear"), scope)
    try {
        client.initialize(InitializeParams(clientName = "bothy-mobile-clear", clientVersion = MOBILE_SERVER_VERSION))
        clearAllSessionsPaginated(
            pageLimit = CLEAR_SESSIONS_PAGE_LIMIT,
            listPage = { limit ->
                client.listSessions(SessionListParams(limit = limit)).items.map { it.sessionId }
            },
            deleteSession = { sessionId -> client.deleteSession(sessionId) },
        )
    } finally {
        client.close()
        scope.cancel()
    }
    frontierPlugin.clearData()
    if ("memory" in also) {
        check(UserMemoryStore.clear(context)) { "Failed to clear mobile user memory." }
    }
    return true
}

internal fun mobileServerScene(): String = MOBILE_SCENE
internal fun mobileSystemInstructions(): String = MOBILE_SYSTEM_INSTRUCTIONS

private class AndroidRawConfigFileStore(private val file: File) : MobileRawFileStore {
    override suspend fun readBytes(): ByteArray? = withContext(Dispatchers.IO) {
        if (!file.isFile) null else runCatching { file.readBytes() }.getOrNull()
    }

    override suspend fun writeBytes(bytes: ByteArray) = withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            file.writeBytes(bytes)
            tmp.delete()
        }
    }
}

private class AndroidNoBackupSecretStore(private val dir: File) : MobileSecretStore {
    override fun getString(account: String): String? {
        val target = secretFile(account)
        return if (target.isFile) runCatching { target.readText() }.getOrNull() else null
    }

    override fun putString(account: String, value: String) {
        dir.mkdirs()
        val target = secretFile(account)
        val tmp = File(dir, "${target.name}.tmp")
        tmp.writeText(value)
        if (!tmp.renameTo(target)) {
            target.writeText(value)
            tmp.delete()
        }
    }

    override fun delete(account: String) {
        secretFile(account).delete()
    }

    private fun secretFile(account: String): File {
        val safe = account.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(dir, "$safe.key")
    }
}

private fun buildAndroidMobileWorkspaceAdapter(app: Application): VirtualWorkspaceAdapter {
    val base = File(app.filesDir, "bothy-mobile-workspace")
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
            VfsMount("workspace", "mobile://workspace", VfsPath("/workspace"), VfsMountMode.READ_WRITE, 10),
            VfsMount("scratch", "mobile://scratch", VfsPath("/scratch"), VfsMountMode.READ_WRITE, 20),
        ),
    )
    return VirtualWorkspaceAdapter(VfsFileSystem(manifest) { uri ->
        if (uri == "mobile://scratch") scratchSource else workspaceSource
    })
}
