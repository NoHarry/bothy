@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.DesktopTransports
import cc.noharry.bothy.desktop.protocol.LoopbackBrokerTransport
import cc.noharry.bothy.desktop.protocol.workspaceStatus
import cc.noharry.bothy.desktop.tools.process.DesktopExecutionSandbox
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay

/**
 * Per-workspace broker daemon launcher & client connector over canonical `AppClient` with
 * UDS (POSIX) or authenticated `127.0.0.1` loopback transport and `InitializeResult` security attestation.
 */
object DesktopBrokerLauncher {
    private const val MAX_SUN_PATH_SAFE_BYTES = 96
    private const val DEFAULT_IDLE_TIMEOUT_SEC = 300L
    private const val STARTUP_WAIT_MS = 10_000L

    suspend fun connectOrStart(
        overrides: DesktopConfigOverrides,
        scope: CoroutineScope,
        onApprovalRequest: (suspend (ApprovalRequestParams) -> ApprovalRespondParams)? = null,
        envLookup: (String) -> String? = { System.getenv(it) },
        allowUnconfiguredModel: Boolean = true,
        idleTimeoutSeconds: Long = DEFAULT_IDLE_TIMEOUT_SEC,
        forceLoopbackForTest: Boolean = false,
    ): DesktopLauncher.ClientLease {
        if (overrides.storageDir != null || overrides.protocol.equals("mock", ignoreCase = true)) {
            return openEmbeddedLease(overrides, scope, onApprovalRequest, envLookup, allowUnconfiguredModel)
        }
        val expected = DesktopConfigLoader.load(overrides, envLookup)
        val workspaceDir = runCatching { expected.workspaceDir.toRealPath() }.getOrElse { expected.workspaceDir.toAbsolutePath().normalize() }
        val runDir = DesktopConfigLoader.bothyHome(envLookup).toAbsolutePath().normalize().resolve("run")
        ensurePrivateRunDir(runDir)
        val slug = shortHash(workspaceDir.toString())
        val useLoopback = forceLoopbackForTest || isWindows()
        val socketPath = if (!useLoopback) resolveSafeSocketPath(runDir, slug) else null
        val endpointFile = if (useLoopback) runDir.resolve("broker-$slug.endpoint") else null
        val lockFile = runDir.resolve("broker-$slug.lock")
        val metaFile = metaPathForLock(lockFile)

        evictStaleBrokerIfNeeded(socketPath, endpointFile, lockFile, metaFile)
        tryConnectBroker(socketPath, endpointFile, overrides, expected, scope, onApprovalRequest)?.let { return it }
        val spawned = spawnBrokerDaemon(overrides, workspaceDir, socketPath, endpointFile, lockFile, runDir.resolve("broker-$slug.log"), idleTimeoutSeconds, envLookup)
        if (!spawned) return openEmbeddedLease(overrides, scope, onApprovalRequest, envLookup, allowUnconfiguredModel)
        val deadline = System.currentTimeMillis() + STARTUP_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            tryConnectBroker(socketPath, endpointFile, overrides, expected, scope, onApprovalRequest)?.let { return it }
            delay(80L)
        }
        return openEmbeddedLease(overrides, scope, onApprovalRequest, envLookup, allowUnconfiguredModel)
    }

    suspend fun tryConnectRunningBroker(
        overrides: DesktopConfigOverrides,
        scope: CoroutineScope,
        onApprovalRequest: (suspend (ApprovalRequestParams) -> ApprovalRespondParams)? = null,
        envLookup: (String) -> String? = { System.getenv(it) },
    ): DesktopLauncher.ClientLease? {
        val expected = DesktopConfigLoader.load(overrides, envLookup)
        val workspaceDir = runCatching { expected.workspaceDir.toRealPath() }.getOrElse { expected.workspaceDir.toAbsolutePath().normalize() }
        val runDir = DesktopConfigLoader.bothyHome(envLookup).toAbsolutePath().normalize().resolve("run")
        val slug = shortHash(workspaceDir.toString())
        return tryConnectBroker(
            if (!isWindows()) resolveSafeSocketPath(runDir, slug) else null,
            if (isWindows()) runDir.resolve("broker-$slug.endpoint") else null,
            overrides, expected, scope, onApprovalRequest,
        )
    }

    private suspend fun tryConnectBroker(
        socketPath: Path?, endpointFile: Path?, overrides: DesktopConfigOverrides, expected: DesktopHostConfig,
        scope: CoroutineScope, onApprovalRequest: (suspend (ApprovalRequestParams) -> ApprovalRespondParams)?,
    ): DesktopLauncher.ClientLease? {
        val channel: MessageChannel = try {
            when {
                socketPath != null && Files.exists(socketPath) -> DesktopTransports.connectUnixSocket(socketPath)
                endpointFile != null && Files.isRegularFile(endpointFile) -> parseEndpointFile(endpointFile)?.let { (p, t) -> LoopbackBrokerTransport.connect(p, t) } ?: return null
                else -> return null
            }
        } catch (_: Exception) { return null }
        val client = AppClient(channel, scope, onApprovalRequest = onApprovalRequest)
        return try {
            val init = client.initialize(InitializeParams("bothy-desktop-client", "1.0.0", buildCeiling(overrides, expected)))
            verifyAttestation(init, client, expected, overrides)
            DesktopLauncher.ClientLease(client, channel, "broker", init)
        } catch (mismatch: IllegalArgumentException) {
            runCatching { client.close() }; runCatching { channel.close() }; throw mismatch
        } catch (_: Exception) {
            runCatching { client.close() }; runCatching { channel.close() }; null
        }
    }

    private suspend fun verifyAttestation(init: InitializeResult, client: AppClient, expected: DesktopHostConfig, overrides: DesktopConfigOverrides) {
        val expectedWs = runCatching { expected.workspaceDir.toRealPath() }.getOrElse { expected.workspaceDir.toAbsolutePath().normalize() }.toString()
        if (init.workspaceRoot != null && init.workspaceRoot != expectedWs) throw IllegalArgumentException("Active broker workspace '${init.workspaceRoot}' differs from '$expectedWs'.")
        if (overrides.enableShellTools == false && init.shellEnabled) throw IllegalArgumentException("Active broker attested shellEnabled=true, conflicting with --no-shell.")
        if (overrides.enablePatchTool == false && init.fileEditEnabled) throw IllegalArgumentException("Active broker attested fileEditEnabled=true, conflicting with --no-patch.")
        val expectedSandbox = effectiveClientSandbox(expected.sandboxMode)
        if (sandboxStrictness(init.sandboxMode) < sandboxStrictness(expectedSandbox)) throw IllegalArgumentException("Active broker sandboxMode=${init.sandboxMode} weaker than $expectedSandbox.")
        if (!overrides.protocol.isNullOrBlank() || !overrides.model.isNullOrBlank() || !overrides.baseUrl.isNullOrBlank()) {
            val snap = client.getConfig()
            val expProto = DesktopConfigLoader.canonicalProviderKey(expected.model.protocol)
            if (snap.providerId != expProto || snap.model != expected.model.model) {
                throw IllegalArgumentException("Active broker model '${snap.providerId}/${snap.model}' conflicts with '$expProto/${expected.model.model}'.")
            }
            if (!overrides.baseUrl.isNullOrBlank()) {
                val activeEp = normalizeEndpointUrl(snap.canonicalEndpoint ?: init.canonicalEndpoint ?: snap.baseUrl)
                val expectedEp = normalizeEndpointUrl(expected.model.baseUrl.orEmpty())
                if (activeEp != expectedEp) {
                    throw IllegalArgumentException("Active broker endpoint '$activeEp' conflicts with --base-url '$expectedEp'.")
                }
            }
        }
        runCatching { client.workspaceStatus() }
    }

    private fun normalizeEndpointUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        val u = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed.lowercase()
        val scheme = u.scheme?.lowercase() ?: return trimmed.lowercase()
        val host = u.host?.lowercase() ?: return trimmed.lowercase()
        val port = when {
            u.port < 0 -> null
            scheme == "http" && u.port == 80 -> null
            scheme == "https" && u.port == 443 -> null
            else -> u.port
        }
        val path = (u.rawPath ?: "").trimEnd('/')
        return buildString { append(scheme).append("://").append(host); if (port != null) append(':').append(port); append(path) }
    }

    private fun buildCeiling(overrides: DesktopConfigOverrides, cfg: DesktopHostConfig) = ConnectionCeilingDto(
        interactive = !overrides.headless,
        maxApprovalMode = if (overrides.headless) cfg.approvalMode else ApprovalMode.APPROVE_ALL,
        allowShell = cfg.enableShellTools, allowFileEdit = cfg.enablePatchTool, minSandboxMode = effectiveClientSandbox(cfg.sandboxMode),
    )

    private fun effectiveClientSandbox(requested: ProtocolSandboxMode): ProtocolSandboxMode =
        if (requested == ProtocolSandboxMode.AUTO && !DesktopExecutionSandbox().capabilities().available) ProtocolSandboxMode.OFF else requested

    private fun sandboxStrictness(mode: ProtocolSandboxMode): Int = when (mode) {
        ProtocolSandboxMode.STRICT -> 3; ProtocolSandboxMode.AUTO -> 2; ProtocolSandboxMode.OFF -> 1
    }

    private suspend fun openEmbeddedLease(
        overrides: DesktopConfigOverrides, scope: CoroutineScope,
        onApprovalRequest: (suspend (ApprovalRequestParams) -> ApprovalRespondParams)?, envLookup: (String) -> String?, allowUnconfiguredModel: Boolean,
    ): DesktopLauncher.ClientLease {
        val host = DesktopProfileHost.openFromOverrides(overrides, envLookup = envLookup, allowUnconfiguredModel = allowUnconfiguredModel)
        val channel = host.openInProcessChannel()
        val client = AppClient(channel, scope, onApprovalRequest = onApprovalRequest)
        val init = client.initialize(InitializeParams("bothy-desktop-embedded", "1.0.0", buildCeiling(overrides, host.config)))
        return DesktopLauncher.ClientLease(client, channel, "in-process", init) { host.close() }
    }

    private fun spawnBrokerDaemon(
        overrides: DesktopConfigOverrides, workspaceDir: Path, socketPath: Path?, endpointFile: Path?,
        lockFile: Path, logFile: Path, idleTimeoutSeconds: Long, envLookup: (String) -> String?,
    ): Boolean {
        val javaBin = resolveJavaBinary() ?: return false
        val classpath = System.getProperty("java.class.path")?.takeIf { it.isNotBlank() } ?: return false
        val cmd = buildList {
            addAll(listOf(javaBin, "-cp", classpath, "cc.noharry.bothy.desktop.server.DesktopServerMainKt", "--broker", "--lock", lockFile.toAbsolutePath().toString(), "--idle-timeout-sec", idleTimeoutSeconds.toString(), "--workspace", workspaceDir.toAbsolutePath().toString()))
            socketPath?.let { addAll(listOf("--socket", it.toAbsolutePath().toString())) }
            endpointFile?.let { addAll(listOf("--endpoint-file", it.toAbsolutePath().toString())) }
            overrides.configFile?.let { addAll(listOf("--config", it.toAbsolutePath().toString())) }
            overrides.protocol?.let { addAll(listOf("--protocol", it)) }; overrides.model?.let { addAll(listOf("--model", it)) }
            overrides.reasoningEffort?.let { addAll(listOf("--reasoning", it)) }; overrides.baseUrl?.let { addAll(listOf("--base-url", it)) }
            overrides.apiKeyEnv?.let { addAll(listOf("--api-key-env", it)) }; overrides.approvalPolicy?.let { addAll(listOf("--approval", it)) }
            overrides.maxModelRounds?.let { addAll(listOf("--max-rounds", it.toString())) }; overrides.maxToolCallsPerTurn?.let { addAll(listOf("--max-tools", it.toString())) }
            overrides.maxWallClockMillis?.let { addAll(listOf("--max-wall-ms", it.toString())) }; overrides.contextWindowTokens?.let { addAll(listOf("--context-window", it.toString())) }
            if (overrides.enableShellTools == false) add("--no-shell"); if (overrides.enablePatchTool == false) add("--no-patch")
            if (overrides.planMode == true) add("--plan")
            overrides.sandboxMode?.let { addAll(listOf("--sandbox", it)) }
        }
        return runCatching {
            val pb = ProcessBuilder(cmd).directory(workspaceDir.toFile())
            listOf("HOME", "BOTHY_HOME", "BOTHY_CONFIG", "BOTHY_SANDBOX", "BOTHY_STRICT_VERIFICATION", "BOTHY_PLAN_MODE").forEach { k -> envLookup(k)?.let { pb.environment()[k] = it } }
            pb.redirectInput(ProcessBuilder.Redirect.from(File(if (isWindows()) "NUL" else "/dev/null")))
            pb.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile())).start()
            true
        }.getOrDefault(false)
    }

    private fun ensurePrivateRunDir(runDir: Path) {
        if (!isWindows()) {
            val mode = PosixFilePermissions.fromString("rwx------")
            if (!Files.exists(runDir)) Files.createDirectories(runDir, PosixFilePermissions.asFileAttribute(mode))
            runCatching { Files.setPosixFilePermissions(runDir, mode) }
        } else Files.createDirectories(runDir)
    }

    internal fun resolveSafeSocketPath(runDir: Path, slug: String): Path {
        val direct = runDir.resolve("b-$slug.sock").toAbsolutePath().normalize()
        if (direct.toString().toByteArray(StandardCharsets.UTF_8).size <= MAX_SUN_PATH_SAFE_BYTES) return direct
        val tmpDir = Path.of("/tmp", "bothy-${shortHash(System.getProperty("user.name", "user") + ":" + runDir.toAbsolutePath())}")
        if (!Files.exists(tmpDir)) Files.createDirectories(tmpDir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        return tmpDir.resolve("b-$slug.sock")
    }

    internal fun writeEndpointFile(path: Path, port: Int, token: String) {
        Files.createDirectories(path.parent)
        val tmp = path.resolveSibling(".tmp-${path.fileName}-${ProcessHandle.current().pid()}")
        Files.writeString(tmp, "port=$port\ntoken=$token\n", StandardCharsets.UTF_8)
        runCatching { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")) }
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
    }

    internal fun parseEndpointFile(path: Path): Pair<Int, String>? {
        val lines = runCatching { Files.readAllLines(path, StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val port = lines.firstOrNull { it.startsWith("port=") }?.removePrefix("port=")?.trim()?.toIntOrNull()
        val token = lines.firstOrNull { it.startsWith("token=") }?.removePrefix("token=")?.trim()?.takeIf { it.length >= 32 }
        return if (port != null && token != null) port to token else null
    }

    internal fun metaPathForLock(lockFile: Path): Path =
        lockFile.resolveSibling(lockFile.fileName.toString().removeSuffix(".lock") + ".meta")

    internal fun currentBuildFingerprint(): String {
        val md = MessageDigest.getInstance("SHA-256")
        DesktopProfileHost.provenance().forEach { (k, v) -> md.update("$k=$v\n".toByteArray(StandardCharsets.UTF_8)) }
        val codePath = runCatching { Path.of(DesktopBrokerLauncher::class.java.protectionDomain.codeSource.location.toURI()) }.getOrNull()
        if (codePath != null && Files.exists(codePath)) {
            if (Files.isRegularFile(codePath)) {
                val jars = runCatching {
                    Files.list(codePath.parent).use { st ->
                        st.filter { Files.isRegularFile(it) && it.fileName.toString().let { n -> n.startsWith("bothy-desktop-") && n.endsWith(".jar") } }
                            .sorted(Comparator.comparing { it.fileName.toString() })
                            .toList()
                    }
                }.getOrDefault(listOf(codePath))
                jars.forEach { jar ->
                    md.update(jar.fileName.toString().toByteArray(StandardCharsets.UTF_8))
                    md.update(Files.readAllBytes(jar))
                }
            } else {
                md.update(codePath.toAbsolutePath().normalize().toString().toByteArray(StandardCharsets.UTF_8))
            }
        }
        return md.digest().take(8).joinToString("") { "%02x".format(it) }
    }

    internal fun writeBrokerMeta(metaFile: Path, buildFingerprint: String = currentBuildFingerprint()) {
        Files.createDirectories(metaFile.parent)
        val pid = ProcessHandle.current().pid()
        val tmp = metaFile.resolveSibling(".tmp-${metaFile.fileName}-$pid")
        Files.writeString(tmp, "pid=$pid\nbuild=$buildFingerprint\n", StandardCharsets.UTF_8)
        runCatching { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")) }
        Files.move(tmp, metaFile, StandardCopyOption.REPLACE_EXISTING)
    }

    internal fun parseBrokerMeta(metaFile: Path): Pair<Long, String>? {
        val lines = runCatching { Files.readAllLines(metaFile, StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val pid = lines.firstOrNull { it.startsWith("pid=") }?.removePrefix("pid=")?.trim()?.toLongOrNull()
        val build = lines.firstOrNull { it.startsWith("build=") }?.removePrefix("build=")?.trim()?.takeIf { it.isNotEmpty() }
        return if (pid != null && build != null) pid to build else null
    }

    internal fun deleteOwnBrokerMeta(metaFile: Path) {
        val parsed = parseBrokerMeta(metaFile)
        if (parsed == null || parsed.first == ProcessHandle.current().pid()) {
            runCatching { Files.deleteIfExists(metaFile) }
        }
    }

    internal suspend fun evictStaleBrokerIfNeeded(
        socketPath: Path?,
        endpointFile: Path?,
        lockFile: Path,
        metaFile: Path,
        expectedBuild: String = currentBuildFingerprint(),
    ): Boolean {
        val meta = parseBrokerMeta(metaFile)
        if (meta != null && meta.second == expectedBuild) return false
        val hasEndpoint = (socketPath != null && Files.exists(socketPath)) || (endpointFile != null && Files.isRegularFile(endpointFile))
        if (meta == null && !hasEndpoint) return false
        val stalePids = if (meta != null) listOf(meta.first) else findLegacyBrokerPids(lockFile)
        stalePids.filter { it > 0L && it != ProcessHandle.current().pid() }.forEach { terminateProcess(it) }
        runCatching { Files.deleteIfExists(metaFile) }
        socketPath?.let { runCatching { Files.deleteIfExists(it) } }
        endpointFile?.let { runCatching { Files.deleteIfExists(it) } }
        return true
    }

    private fun findLegacyBrokerPids(lockFile: Path): List<Long> {
        val lockStr = lockFile.toAbsolutePath().normalize().toString()
        val selfPid = ProcessHandle.current().pid()
        return ProcessHandle.allProcesses().use { stream ->
            stream.filter { it.pid() != selfPid && it.isAlive }
                .filter { ph ->
                    val cmd = ph.info().commandLine().orElse("")
                    "--broker" in cmd && lockStr in cmd
                }
                .map { it.pid() }
                .toList()
        }
    }

    private suspend fun terminateProcess(pid: Long) {
        val handle = ProcessHandle.of(pid).orElse(null) ?: return
        if (!handle.isAlive) return
        runCatching { handle.destroy() }
        val deadline = System.currentTimeMillis() + 2_000L
        while (handle.isAlive && System.currentTimeMillis() < deadline) delay(50L)
        if (handle.isAlive) {
            runCatching { handle.destroyForcibly() }
            val forceDeadline = System.currentTimeMillis() + 1_000L
            while (handle.isAlive && System.currentTimeMillis() < forceDeadline) delay(50L)
        }
    }

    private fun resolveJavaBinary(): String? = System.getProperty("java.home")?.takeIf { it.isNotBlank() }?.let {
        Path.of(it, "bin", if (isWindows()) "java.exe" else "java").takeIf { p -> Files.isExecutable(p) }?.toAbsolutePath()?.toString()
    }

    private fun isWindows(): Boolean = System.getProperty("os.name", "").lowercase().contains("win")
    private fun shortHash(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
}
