@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package cc.noharry.bothy.mobile.core.ios

import cc.noharry.agent.appserver.IosAppServerHost
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.ios.IosKeychainStore
import cc.noharry.agent.appserver.models.CoreModelsPlugin
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.store.SessionStore
import cc.noharry.bothy.mobile.core.MOBILE_INITIAL_APPROVAL_MODE
import cc.noharry.bothy.mobile.core.MOBILE_SERVER_NAME
import cc.noharry.bothy.mobile.core.MOBILE_SERVER_VERSION
import cc.noharry.bothy.mobile.core.MOBILE_SYSTEM_INSTRUCTIONS
import cc.noharry.bothy.mobile.core.MobileConfigPersistence
import cc.noharry.bothy.mobile.core.MobileRawFileStore
import cc.noharry.bothy.mobile.core.MobileSecretStore
import cc.noharry.bothy.mobile.core.clearAllSessionsPaginated
import cc.noharry.bothy.mobile.core.createMobilePluginBundle
import cc.noharry.bothy.mobile.core.mobileProfilePolicy
import kotlin.concurrent.Volatile
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSLock
import platform.Foundation.dataWithBytes
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import platform.posix.memcpy

/**
 * Swift-callable embedded iOS backend wrapping real KMP 1.0 [IosAppServerHost],
 * `.flog` storage, [IosKeychainStore], and the unified pure-KMP plugin bundle
 * (`models`, `mobile-core`, `cards`, `pages`, `memory`).
 */
class BothyIosMobileBridge(
    private val profileRoot: String,
    keychainService: String = DEFAULT_KEYCHAIN_SERVICE,
    keychainAccessGroup: String? = null,
    allowKeychainFallback: Boolean = false,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lifecycleMutex = Mutex()
    private val connectionLock = NSLock()
    private val keychain = IosKeychainStore(
        service = keychainService,
        accessGroup = keychainAccessGroup,
        allowMissingEntitlementFallback = allowKeychainFallback,
    )
    private val configPersistence = MobileConfigPersistence(
        fileStore = IosRawFileStore("$profileRoot/$CONFIG_FILE_NAME"),
        secretStore = IosKeychainSecretAdapter(keychain),
    )
    @Volatile private var activeStore: SessionStore? = null
    @Volatile private var host: IosAppServerHost? = null
    private val pluginBundle = createMobilePluginBundle(
        profileRoot = profileRoot,
        sessionStoreProvider = { activeStore },
        onClearSessions = {
            val activeHost = checkNotNull(host) { "iOS mobile host is not started." }
            clearAllSessionsPaginated(
                openChannel = { activeHost.openInProcessChannel(connectionId = nextConnectionId("ios-data-clear")) },
                clientName = "bothy-ios-clear",
            )
        },
        planModeSupplier = { host?.server?.currentConfig()?.planMode == true },
    )

    private var generationCounter: Long = 0L
    private var inProcessCounter: Long = 0L
    private var activeConnection: ActiveConnection? = null

    /** Starts the embedded [IosAppServerHost] (idempotent). Invokes [completion] with null on success or error message. */
    fun start(completion: (String?) -> Unit) {
        scope.launch {
            val error = runCatching { ensureStarted() }.exceptionOrNull()?.message
            completion(error)
        }
    }

    /** Opens a zero-serialization in-process [MessageChannel] directly against the embedded [IosAppServerHost]. */
    suspend fun openInProcessChannel(connectionId: String? = null): MessageChannel {
        val resolvedId = connectionId?.takeIf { it.isNotBlank() } ?: nextConnectionId("ios-inproc")
        return ensureStarted().openInProcessChannel(connectionId = resolvedId)
    }

    private fun nextConnectionId(prefix: String): String = connectionLock.withLock {
        inProcessCounter += 1L
        "$prefix-$inProcessCounter"
    }

    /** Opens a new generation-scoped JSON-RPC channel to the live [IosAppServerHost]. */
    fun connect(onFrame: (String) -> Unit, onClosed: (String) -> Unit): Long {
        val prevAndGen = connectionLock.withLock {
            val prev = activeConnection
            activeConnection = null
            generationCounter += 1L
            prev to generationCounter
        }
        prevAndGen.first?.close("replaced by reconnect")
        val gen = prevAndGen.second
        val conn = ActiveConnection(gen, onFrame, onClosed)
        connectionLock.withLock { activeConnection = conn }
        conn.attachJob = scope.launch { attachConnection(conn) }
        return gen
    }

    /** Sends one JSON-RPC frame on [generation]. Returns `"ok"` or `"error:<reason>"`. */
    fun sendFrame(generation: Long, frame: String): String {
        val trimmed = frame.trim()
        if (trimmed.isEmpty()) return "error:empty_frame"
        val conn = connectionLock.withLock { activeConnection }
        if (conn == null || conn.generation != generation || conn.isClosed) return "error:not_connected"
        val channel = conn.channel
        if (channel == null) {
            conn.enqueuePending(trimmed)
            return "ok"
        }
        scope.launch {
            runCatching { channel.send(trimmed) }.onFailure { err ->
                closeConnection(generation, "send failed: ${err.message ?: "io"}")
            }
        }
        return "ok"
    }

    /** Disconnects [generation] (or the current generation if [generation] <= 0). */
    fun disconnect(generation: Long): Boolean {
        val toClose = connectionLock.withLock {
            val current = activeConnection ?: return@withLock null
            if (generation > 0L && current.generation != generation) return@withLock null
            activeConnection = null
            current
        } ?: return false
        toClose.close("client requested disconnect")
        return true
    }

    /**
     * Apple `0xdead10cc` background suspension discipline: drains active turns and closes `.flog`/`.lock` FDs.
     */
    fun prepareForBackground(timeoutMillis: Long = IosAppServerHost.DEFAULT_BACKGROUND_DRAIN_TIMEOUT_MS, completion: (Boolean) -> Unit) {
        scope.launch {
            val drained = lifecycleMutex.withLock {
                host?.prepareForBackground(timeoutMillis) ?: true
            }
            completion(drained)
        }
    }

    /** Re-opens turn admission when the iOS app returns to foreground. */
    fun resumeFromBackground() {
        scope.launch {
            lifecycleMutex.withLock { host?.resumeFromBackground() }
        }
    }

    /** Shuts down the embedded host and cancels background jobs cleanly. */
    fun shutdown(completion: () -> Unit) {
        val existing = connectionLock.withLock { activeConnection.also { activeConnection = null } }
        existing?.close("host shutdown")
        scope.launch {
            lifecycleMutex.withLock {
                host?.let { runCatching { it.shutdown() } }
                host = null
                activeStore = null
            }
            completion()
            scope.cancel()
        }
    }

    /** Reports iOS platform capabilities to the client layer. */
    fun deviceStatus(): Map<String, Any> = mapOf(
        "platform" to "ios",
        "androidUseSupported" to false,
        "deviceToolsSupported" to false,
        "embeddedRuntime" to true,
        "runtimeVersion" to MOBILE_SERVER_VERSION,
    )

    internal suspend fun ensureStarted(): IosAppServerHost = lifecycleMutex.withLock {
        host?.let { return@withLock it }
        ensureDirectory(profileRoot)
        val opened = IosAppServerHost.open(
            appGroupProfileRoot = profileRoot,
            clientFactory = CoreModelsPlugin.clientFactory(),
            serverName = MOBILE_SERVER_NAME,
            profilePolicy = mobileProfilePolicy(allowUnsignedPackages = false),
            plugins = pluginBundle.plugins,
            configure = { base ->
                activeStore = base.store
                AppServerConfig(
                    store = base.store,
                    clientFactory = base.clientFactory,
                    serverName = MOBILE_SERVER_NAME,
                    serverVersion = MOBILE_SERVER_VERSION,
                    profileId = "mobile-ios",
                    profilePolicy = base.profilePolicy,
                    initialApprovalMode = MOBILE_INITIAL_APPROVAL_MODE,
                    officialEndpoints = CoreModelsPlugin.officialEndpoints(),
                    configFileReader = configPersistence::readConfigBytes,
                    configFileWriter = configPersistence::writeConfigBytes,
                    systemInstructions = MOBILE_SYSTEM_INSTRUCTIONS,
                    plugins = base.plugins,
                )
            },
        )
        host = opened
        try {
            opened.start()
        } catch (error: Throwable) {
            host = null
            activeStore = null
            runCatching { opened.shutdown() }
            throw error
        }
        opened
    }

    private suspend fun attachConnection(conn: ActiveConnection) {
        try {
            val started = ensureStarted()
            val channel = started.openInProcessChannel(connectionId = "ios-gen-${conn.generation}")
            if (conn.isClosed) {
                channel.close()
                return
            }
            conn.bindChannel(channel)
            for (queued in conn.drainPending()) {
                channel.send(queued)
            }
            readLoop(conn, channel)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            closeConnection(conn.generation, error.message ?: "connection failed")
        }
    }

    private suspend fun readLoop(conn: ActiveConnection, channel: BoundedMessageChannel) {
        var reason = "server stream closed"
        try {
            while (!conn.isClosed) {
                val frame = channel.receive() ?: break
                if (!conn.isClosed) conn.onFrame(frame)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            reason = error.message ?: "reader failed"
        } finally {
            closeConnection(conn.generation, reason)
        }
    }

    private fun closeConnection(generation: Long, reason: String) {
        val removed = connectionLock.withLock {
            val current = activeConnection
            if (current == null || current.generation != generation) return@withLock null
            activeConnection = null
            current
        } ?: return
        removed.close(reason)
    }

    private class ActiveConnection(
        val generation: Long,
        val onFrame: (String) -> Unit,
        private val onClosed: (String) -> Unit,
    ) {
        private val lock = NSLock()
        private val pendingFrames = ArrayList<String>()
        var channel: BoundedMessageChannel? = null
            private set
        var isClosed: Boolean = false
            private set
        var attachJob: Job? = null

        fun enqueuePending(frame: String) = lock.withLock {
            if (!isClosed) pendingFrames += frame
        }

        fun bindChannel(ch: BoundedMessageChannel) = lock.withLock {
            channel = ch
        }

        fun drainPending(): List<String> = lock.withLock {
            val copy = pendingFrames.toList()
            pendingFrames.clear()
            copy
        }

        fun close(reason: String) {
            val ch = lock.withLock {
                if (isClosed) return
                isClosed = true
                pendingFrames.clear()
                channel.also { channel = null }
            }
            runCatching { ch?.close() }
            attachJob?.cancel()
            onClosed(reason)
        }
    }

    companion object {
        const val DEFAULT_KEYCHAIN_SERVICE: String = "cc.noharry.bothy.mobile"
        private const val CONFIG_FILE_NAME = "mobile-config.json"
    }
}

private class IosKeychainSecretAdapter(private val store: IosKeychainStore) : MobileSecretStore {
    override fun getString(account: String): String? = store.getString(account)
    override fun putString(account: String, value: String) = store.putString(account, value)
    override fun delete(account: String) { store.delete(account) }
}

private class IosRawFileStore(private val path: String) : MobileRawFileStore {
    override suspend fun readBytes(): ByteArray? {
        val data = NSData.dataWithContentsOfFile(path) ?: return null
        val size = data.length.toInt()
        if (size == 0) return ByteArray(0)
        val out = ByteArray(size)
        out.usePinned { pinned -> memcpy(pinned.addressOf(0), data.bytes, data.length) }
        return out
    }

    override suspend fun writeBytes(bytes: ByteArray) {
        val parent = path.substringBeforeLast('/', "")
        if (parent.isNotEmpty()) ensureDirectory(parent)
        val data = if (bytes.isEmpty()) {
            NSData()
        } else {
            bytes.usePinned { pinned -> NSData.dataWithBytes(pinned.addressOf(0), bytes.size.convert()) }
        }
        data.writeToFile(path, atomically = true)
    }
}

private fun ensureDirectory(path: String) {
    NSFileManager.defaultManager.createDirectoryAtPath(
        path = path,
        withIntermediateDirectories = true,
        attributes = null,
        error = null,
    )
}

private inline fun <T> NSLock.withLock(block: () -> T): T {
    lock()
    return try { block() } finally { unlock() }
}
