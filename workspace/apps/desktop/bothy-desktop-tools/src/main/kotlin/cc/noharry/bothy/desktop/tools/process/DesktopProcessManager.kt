package cc.noharry.bothy.desktop.tools.process

import cc.noharry.agent.spi.ExecutionSandbox
import cc.noharry.agent.spi.PreparedSandboxCommand
import cc.noharry.agent.spi.SandboxCommandSpec
import cc.noharry.agent.spi.SandboxMode
import cc.noharry.agent.spi.SandboxUnavailableException
import cc.noharry.bothy.desktop.process.ProcessTreeKiller
import cc.noharry.bothy.desktop.tools.fs.QuickFileStat
import cc.noharry.bothy.desktop.tools.fs.WorkspaceCheckpointManager
import cc.noharry.bothy.desktop.tools.fs.WorkspaceMutationDiff
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Stable machine-readable error codes for desktop process tools. */
object ProcessErrorCodes {
    const val INVALID_ARGUMENT = "INVALID_ARGUMENT"
    const val INVALID_CURSOR = "INVALID_CURSOR"
    const val UNKNOWN_SESSION = "UNKNOWN_SESSION"
    const val SESSION_OWNERSHIP_DENIED = "SESSION_OWNERSHIP_DENIED"
    const val SESSION_LIMIT_REACHED = "SESSION_LIMIT_REACHED"
    const val MANAGER_CLOSED = "MANAGER_CLOSED"
    const val STDIN_NOT_DELIVERED = "STDIN_NOT_DELIVERED"
    const val STDIN_UNCERTAIN = "STDIN_UNCERTAIN"
    const val TERMINATION_UNVERIFIED = "TERMINATION_UNVERIFIED"
    const val PROCESS_SPAWN_FAILED = "PROCESS_SPAWN_FAILED"
    const val PROCESS_OBSERVATION_FAILED = "PROCESS_OBSERVATION_FAILED"
    const val PROCESS_ERROR = "PROCESS_ERROR"
    const val SANDBOX_UNAVAILABLE = "SANDBOX_UNAVAILABLE"
}

/** Typed domain validation error for process tools (extends [IllegalArgumentException] for compatibility). */
class ProcessValidationException(
    val code: String,
    override val message: String,
    val hint: String? = null,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

/** Thrown when launching or initializing a child process fails; [processStarted] distinguishes pre- vs post-launch. */
class ProcessSpawnException(
    message: String,
    val processStarted: Boolean = false,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Thrown when reading process output fails AFTER a mutation (stdin delivery or kill) has already occurred. */
class ProcessObservationException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Opaque dual-stream character offset cursor (`"<stdoutOffset>:<stderrOffset>"`). */
data class OutputCursor(val stdoutOffset: Long, val stderrOffset: Long) {
    fun format(): String = "$stdoutOffset:$stderrOffset"

    companion object {
        val ZERO = OutputCursor(0L, 0L)
        private val PATTERN = Regex("""^(\d+):(\d+)$""")

        fun parse(raw: String?): OutputCursor {
            if (raw.isNullOrBlank()) return ZERO
            val match = PATTERN.matchEntire(raw.trim())
                ?: throw ProcessValidationException(
                    code = ProcessErrorCodes.INVALID_CURSOR,
                    message = "Invalid cursor '$raw'. Expected '<stdoutOffset>:<stderrOffset>'.",
                    hint = "Pass 'next_cursor' returned by a previous call, or omit 'cursor' to read from the beginning.",
                )
            val out = match.groupValues[1].toLongOrNull()
            val err = match.groupValues[2].toLongOrNull()
            if (out == null || err == null) {
                throw ProcessValidationException(
                    code = ProcessErrorCodes.INVALID_CURSOR,
                    message = "Cursor '$raw' overflows 64-bit offsets.",
                )
            }
            return OutputCursor(out, err)
        }
    }
}

data class DesktopProcessPolicy(
    val workspaceRoot: Path,
    /** Combined character page budget across stdout + stderr per response (kept safely below SDK 32 KiB offload limit). */
    val maxOutputChars: Int = 16_000,
    val defaultYieldMillis: Long = 120_000L,
    val maxYieldMillis: Long = 300_000L,
    val defaultTimeoutMillis: Long = 300_000L,
    val maxTimeoutMillis: Long = 3_600_000L,
    val maxConcurrentSessions: Int = 16,
    val maxRetainedExitedSessions: Int = 64,
    val allowedParentEnvKeys: Set<String> = emptySet(),
    val baseExtraEnv: Map<String, String> = emptyMap(),
    val sandboxMode: SandboxMode = SandboxMode.AUTO,
    val sandboxAllowNetwork: Boolean = true,
    val useLinuxSubreaper: Boolean = true,
    val preserveDetachedDaemons: Boolean = false,
    val quickIndexExcludedRoots: Set<Path> = emptySet(),
    val trackWorkspaceMutationsWithoutCheckpoints: Boolean = false,
) {
    override fun toString(): String = "DesktopProcessPolicy([REDACTED])"

    init {
        require(maxOutputChars >= 64) { "maxOutputChars must be at least 64." }
    }
}

enum class StdinDelivery { DELIVERED, NOT_STARTED, UNCERTAIN_AFTER_START }

/** Waiting behavior for [DesktopProcessManager.poll]. */
enum class ProcessWaitMode {
    /** Wait until process exit, [waitMillis], or process deadline; ignores intermittent quiet gaps and page boundaries. */
    UNTIL_EXIT,

    /** Return promptly once output arrives and goes quiet for 500ms or fills a page (for interactive prompts/daemons). */
    UNTIL_OUTPUT,
}

data class ProcessSnapshot(
    val sessionId: String,
    val command: String,
    val cwd: String,
    val status: String,
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
    val nextCursor: String,
    val hasMore: Boolean,
    val stdoutLost: Long,
    val stderrLost: Long,
    val outputComplete: Boolean,
    val truncated: Boolean,
    val elapsedMs: Long,
    val terminationVerified: Boolean = true,
    val stdinDelivery: StdinDelivery? = null,
    val stdoutTotalBytes: Long = 0L,
    val stderrTotalBytes: Long = 0L,
    val stdoutTail: String? = null,
    val stderrTail: String? = null,
    val sandboxed: Boolean = false,
    val sandboxBackend: String = "off",
    val sandboxWarning: String? = null,
    val workspaceMutated: Boolean? = null,
    val sourceMutated: Boolean? = null,
    val exitStatusReliable: Boolean = true,
    val workspaceMutationTracked: Boolean = false,
    val mutatedFiles: List<String> = emptyList(),
    val activeBackgroundSessions: List<ProcessSummary> = emptyList(),
)

data class ProcessSummary(
    val sessionId: String,
    val command: String,
    val cwd: String,
    val status: String,
    val exitCode: Int?,
    val elapsedMs: Long,
    val ownerSessionId: String = "",
)

/**
 * Session-isolated desktop process manager with atomic capacity/shutdown gating, bounded non-blocking stdin writer,
 * stateful UTF-8 retained output buffers with non-destructive cursor pagination, monotonic timeout watchdogs,
 * and verified descendant-tree termination.
 */
class DesktopProcessManager(
    private val policy: DesktopProcessPolicy,
    private val pathGuard: WorkspacePathGuard = WorkspacePathGuard(policy.workspaceRoot),
    private val idPrefix: String = "proc",
    private val sandbox: ExecutionSandbox = DesktopExecutionSandbox(),
    private val checkpointManager: WorkspaceCheckpointManager? = null,
    private val bothyHome: Path = checkpointManager?.bothyHome ?: WorkspaceCheckpointManager.defaultBothyHome(),
) : AutoCloseable {
    private val lifecycleLock = Any()
    private val idCounter = AtomicInteger(0)
    private val sessions = ConcurrentHashMap<String, ManagedSession>()
    private val deletedOwners = mutableSetOf<String>()
    private var closed = false
    private val shutdown: AutoCloseable = ProcessTreeKiller.onShutdown { close() }

    fun openConversation(ownerSessionId: String) = synchronized(lifecycleLock) {
        check(!closed) { "Process manager is closed." }
        deletedOwners.remove(ownerSessionId)
    }

    /** True while any managed background shell process in this workspace is still running. */
    fun hasRunningProcesses(): Boolean = sessions.values.any { it.active() }

    suspend fun execCommand(
        ownerSessionId: String,
        command: String,
        cwd: String? = null,
        yieldMillis: Long? = null,
        timeoutMillis: Long? = null,
        extraEnv: Map<String, String> = emptyMap(),
    ): ProcessSnapshot {
        if (command.isBlank()) {
            throw ProcessValidationException(
                code = ProcessErrorCodes.INVALID_ARGUMENT,
                message = "Command must not be blank.",
            )
        }
        val workDir = pathGuard.resolveExistingDirectory(cwd)
        checkpointManager?.recordShellActivity(ownerSessionId)
        val effTimeout = (timeoutMillis ?: policy.defaultTimeoutMillis).coerceIn(100L, policy.maxTimeoutMillis)
        val effYield = (yieldMillis ?: policy.defaultYieldMillis).coerceIn(50L, minOf(policy.maxYieldMillis, effTimeout))
        val session = reserveAndSpawn(ownerSessionId, command, workDir, effTimeout, extraEnv)
        try {
            return awaitYieldOrTimeout(session, effYield, OutputCursor.ZERO)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) { terminateSession(session, "cancelled") }
            throw cancelled
        }
    }

    suspend fun writeStdin(
        ownerSessionId: String,
        sessionId: String,
        input: String,
        appendNewline: Boolean = false,
        closeStdin: Boolean = false,
        yieldMillis: Long? = null,
        cursor: String? = null,
    ): ProcessSnapshot {
        val session = requireOwnedSession(ownerSessionId, sessionId)
        // Validate cursor syntax, bounds, and surrogate boundaries BEFORE mutating process stdin.
        val readFrom = OutputCursor.parse(cursor)
        session.validateCursor(readFrom)
        if (!session.process.isAlive) {
            return snapshotAt(session, readFrom).copy(stdinDelivery = StdinDelivery.NOT_STARTED)
        }
        val effYield = (yieldMillis ?: 2_000L).coerceIn(50L, policy.maxYieldMillis)
        checkpointManager?.recordShellActivity(ownerSessionId)
        val payload = (if (appendNewline) "$input\n" else input).toByteArray(StandardCharsets.UTF_8)
        val delivery = session.enqueueStdin(payload, closeStdin, effYield)
        val snapshot = try {
            if (delivery == StdinDelivery.DELIVERED) {
                awaitYieldOrTimeout(session, effYield, readFrom)
            } else {
                snapshotAt(session, readFrom)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (obsErr: Exception) {
            throw ProcessObservationException(
                "Stdin delivery ($delivery) completed, but reading process output failed: ${obsErr.message}",
                obsErr,
            )
        }
        return snapshot.copy(stdinDelivery = delivery)
    }

    /** Pure read-only cursor-based process observation; never mutates output buffers or kills processes. */
    suspend fun poll(
        ownerSessionId: String,
        sessionId: String,
        waitMillis: Long? = null,
        cursor: String? = null,
        waitMode: ProcessWaitMode = ProcessWaitMode.UNTIL_EXIT,
    ): ProcessSnapshot {
        val session = requireOwnedSession(ownerSessionId, sessionId)
        val parsedCursor = OutputCursor.parse(cursor)
        session.validateCursor(parsedCursor)
        val effWait = (waitMillis ?: 30_000L).coerceIn(0L, policy.maxYieldMillis)
        if (effWait > 0L) {
            waitBrieflyReadOnly(session, effWait, parsedCursor, hasExplicitCursor = !cursor.isNullOrBlank(), waitMode = waitMode)
        } else if (!session.process.isAlive) {
            session.awaitReadersBriefly()
        }
        return snapshotAt(session, parsedCursor)
    }

    suspend fun kill(
        ownerSessionId: String,
        sessionId: String,
        cursor: String? = null,
    ): ProcessSnapshot = killResolved(requireOwnedSession(ownerSessionId, sessionId), cursor)

    /** Lists managed processes across all conversations (or one [ownerSessionId]) for `/tasks` UI & host RPCs. */
    fun listAllSessions(
        ownerSessionId: String? = null,
        includeExited: Boolean = true,
    ): List<ProcessSummary> = sessions.values
        .asSequence()
        .filter { ownerSessionId == null || it.ownerSessionId == ownerSessionId }
        .filter { includeExited || it.active() }
        .sortedBy { it.sequence }
        .map { s ->
            ProcessSummary(
                sessionId = s.id, command = s.command, cwd = s.cwdDisplay,
                status = s.currentStatus(), exitCode = s.exitCodeOrNull(),
                elapsedMs = s.elapsedMs(), ownerSessionId = s.ownerSessionId,
            )
        }
        .toList()

    /** Terminates [processId] (optionally scoped to [ownerSessionId]) for `/tasks kill` host RPCs. */
    suspend fun killAny(
        processId: String,
        ownerSessionId: String? = null,
        cursor: String? = null,
    ): ProcessSnapshot {
        val session = if (ownerSessionId != null) {
            requireOwnedSession(ownerSessionId, processId)
        } else {
            sessions[processId] ?: throw ProcessValidationException(
                code = ProcessErrorCodes.UNKNOWN_SESSION,
                message = "Unknown process session: '$processId'.",
                hint = "Call list_processes to inspect active and recently exited sessions.",
            )
        }
        return killResolved(session, cursor)
    }

    fun listSessions(ownerSessionId: String): List<ProcessSummary> =
        listAllSessions(ownerSessionId = ownerSessionId, includeExited = true)

    private suspend fun killResolved(session: ManagedSession, cursor: String?): ProcessSnapshot {
        val parsedCursor = OutputCursor.parse(cursor)
        session.validateCursor(parsedCursor)
        val alreadyExited = session.terminalReason.get() == "exited" && session.terminationVerified
        if (!alreadyExited) {
            withContext(Dispatchers.IO) {
                terminateSession(session, if (session.process.isAlive) "killed" else "exited")
            }
        }
        return try {
            snapshotAt(session, parsedCursor)
        } catch (obsErr: Exception) {
            throw ProcessObservationException(
                "Process termination ran, but reading process output failed: ${obsErr.message}",
                obsErr,
            )
        }
    }

    fun killSessionsFor(ownerSessionId: String) = synchronized(lifecycleLock) {
        deletedOwners.add(ownerSessionId)
        val owned = sessions.values.filter { it.ownerSessionId == ownerSessionId }
        owned.forEach { session ->
            terminateSession(session, "killed")
            if (!session.active()) sessions.remove(session.id)
        }
    }

    override fun close() = synchronized(lifecycleLock) {
        if (closed) return@synchronized
        closed = true
        sessions.values.forEach { terminateSession(it, "killed") }
        sessions.clear()
        shutdown.close()
    }

    private fun reserveAndSpawn(
        ownerSessionId: String,
        command: String,
        workDir: Path,
        timeoutMillis: Long,
        extraEnv: Map<String, String>,
    ): ManagedSession = synchronized(lifecycleLock) {
        if (closed || ownerSessionId in deletedOwners) {
            throw ProcessValidationException(
                code = ProcessErrorCodes.MANAGER_CLOSED,
                message = "Process manager or conversation is closed.",
            )
        }
        if (sessions.values.count { it.active() } >= policy.maxConcurrentSessions) {
            throw ProcessValidationException(
                code = ProcessErrorCodes.SESSION_LIMIT_REACHED,
                message = "Maximum concurrent process sessions (${policy.maxConcurrentSessions}) reached.",
                hint = "Kill or wait for an existing background process session via list_processes/kill_process.",
            )
        }
        var spawned: Process? = null
        var writerHold: AutoCloseable? = null
        val leaseTag = "proc-${java.util.UUID.randomUUID()}"
        try {
            checkpointManager?.recordShellActivity(ownerSessionId)
            val preWorkspace = checkpointManager?.let { mgr -> runCatching { mgr.captureQuickIndex() }.getOrNull() }
                ?: if (policy.trackWorkspaceMutationsWithoutCheckpoints) {
                    runCatching { HeadlessQuickIndex.capture(pathGuard, policy.quickIndexExcludedRoots) }.getOrNull()
                } else null
            val (pb, preparedSandbox) = prepareProcessLaunch(
                command = command,
                workDir = workDir,
                extraEnv = extraEnv,
            )
            writerHold = WorkspaceCheckpointManager.acquireProcessWriterHold(pathGuard.canonicalRoot, bothyHome)
            val spawnResult = ProcessTreeKiller.startManaged(
                builder = pb,
                holdFile = null,
                leaseTag = leaseTag,
                useSubreaper = policy.useLinuxSubreaper && !policy.preserveDetachedDaemons,
                bwrapSandbox = preparedSandbox.sandboxed && preparedSandbox.backendName == "bwrap",
            )
            val proc = spawnResult.process
            val kernelContained = spawnResult.kernelContained
            spawned = proc
            val startInstantMs = runCatching { proc.toHandle().info().startInstant().map { it.toEpochMilli() }.orElse(-1L) }.getOrDefault(-1L)
            val seq = idCounter.incrementAndGet()
            val nowNanos = System.nanoTime()
            val deadlineNanos = nowNanos + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            val retainedPerStream = maxOf(policy.maxOutputChars * 4, 131_072)
            val session = ManagedSession(
                sequence = seq,
                id = "$idPrefix-$seq",
                ownerSessionId = ownerSessionId,
                command = command,
                cwdDisplay = pathGuard.relativeDisplay(workDir),
                process = spawned,
                startedAtNanos = nowNanos,
                deadlineAtNanos = deadlineNanos,
                maxRetainedPerStream = retainedPerStream,
                sandboxed = preparedSandbox.sandboxed,
                sandboxBackend = preparedSandbox.backendName,
                sandboxWarning = preparedSandbox.warning,
                preWorkspaceIndex = preWorkspace?.first,
                preWorkspaceComplete = preWorkspace?.second ?: true,
                leaseTag = leaseTag,
                kernelContained = kernelContained,
                processStartInstantMillis = startInstantMs,
                writerHold = writerHold,
            )
            writerHold = null
            session.startWatchers { reason -> terminateSession(session, reason) }
            pruneOldExitedSessionsLocked()
            sessions[session.id] = session
            session
        } catch (regErr: cc.noharry.bothy.desktop.process.PostSpawnRegistrationException) {
            runCatching { writerHold?.close() }
            throw ProcessSpawnException(
                message = "Failed to register spawned process: ${regErr.message ?: regErr::class.simpleName}",
                processStarted = true,
                cause = regErr,
            )
        } catch (err: Throwable) {
            spawned?.let { runCatching { ProcessTreeKiller.killTree(it, holdFile = null, leaseTag = leaseTag) } }
            runCatching { writerHold?.close() }
            if (err is SandboxUnavailableException) {
                throw ProcessValidationException(
                    code = ProcessErrorCodes.SANDBOX_UNAVAILABLE,
                    message = err.message,
                    hint = "Install bubblewrap (bwrap) or switch sandbox mode from 'strict' to 'auto'/'off'.",
                    cause = err,
                )
            }
            if (err is ProcessValidationException || err is ProcessSpawnException) throw err
            throw ProcessSpawnException(
                message = "Failed to spawn process: ${err.message ?: err::class.simpleName}",
                processStarted = spawned != null,
                cause = err,
            )
        }
    }

    private fun prepareProcessLaunch(
        command: String,
        workDir: Path,
        extraEnv: Map<String, String>,
    ): Pair<ProcessBuilder, PreparedSandboxCommand> {
        if (command.indexOf('\u0000') >= 0) {
            throw ProcessValidationException(
                code = ProcessErrorCodes.INVALID_ARGUMENT,
                message = "Command must not contain NUL characters.",
            )
        }
        val env = ProcessEnvironmentSanitizer.buildEnvironment(
            allowedParentKeys = policy.allowedParentEnvKeys,
            extraEnv = policy.baseExtraEnv + extraEnv,
        )
        for ((k, v) in env) {
            if (k.indexOf('\u0000') >= 0 || v.indexOf('\u0000') >= 0) {
                throw ProcessValidationException(
                    code = ProcessErrorCodes.INVALID_ARGUMENT,
                    message = "Environment variable '$k' contains invalid NUL character.",
                )
            }
        }
        val prepared = sandbox.prepare(
            spec = SandboxCommandSpec(
                command = shellCommand(command),
                workingDirectory = workDir.toAbsolutePath().toString(),
                writableRoots = listOf(pathGuard.canonicalRoot.toString()),
                environment = env,
                allowNetwork = policy.sandboxAllowNetwork,
            ),
            mode = policy.sandboxMode,
        )
        if (prepared.command.isEmpty() || prepared.command.any { it.indexOf('\u0000') >= 0 } ||
            prepared.workingDirectory.indexOf('\u0000') >= 0
        ) {
            throw ProcessValidationException(
                code = ProcessErrorCodes.INVALID_ARGUMENT,
                message = "Prepared command or working directory contains invalid NUL character.",
            )
        }
        if (prepared.sandboxed && prepared.backendName == "bwrap" && !ProcessTreeKiller.hasIsolatedPython3()) {
            throw SandboxUnavailableException(
                "Strict/bwrap sandbox requires isolated python3 (-I -S) for secure environment injection.",
            )
        }
        val pb = ProcessBuilder(prepared.command)
        pb.directory(Path.of(prepared.workingDirectory).toFile())
        pb.environment().clear()
        pb.environment().putAll(prepared.environment)
        return pb to prepared
    }

    private suspend fun awaitYieldOrTimeout(
        session: ManagedSession,
        yieldMillis: Long,
        readCursor: OutputCursor,
    ): ProcessSnapshot {
        val yieldEndNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(yieldMillis)
        while (session.process.isAlive) {
            val now = System.nanoTime()
            if (now >= session.deadlineAtNanos) {
                withContext(Dispatchers.IO) { terminateSession(session, "timed_out") }
                return snapshotAt(session, readCursor)
            }
            if (now >= yieldEndNanos) break
            val remainingNanos = minOf(yieldEndNanos - now, session.deadlineAtNanos - now)
            val sleepMs = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceIn(10L, 40L)
            delay(sleepMs)
        }
        if (!session.process.isAlive) {
            withContext(Dispatchers.IO) { terminateSession(session, "exited") }
        }
        return snapshotAt(session, readCursor)
    }

    /** Pure read-only wait: waits for process exit/deadline (`UNTIL_EXIT`) or idle output (`UNTIL_OUTPUT`) without killing anything. */
    private suspend fun waitBrieflyReadOnly(
        session: ManagedSession,
        waitMillis: Long,
        cursor: OutputCursor,
        hasExplicitCursor: Boolean,
        waitMode: ProcessWaitMode,
    ) {
        val waitEndNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis)
        val untilNanos = minOf(waitEndNanos, session.deadlineAtNanos)
        if (waitMode == ProcessWaitMode.UNTIL_EXIT) {
            while (session.process.isAlive && System.nanoTime() < untilNanos) {
                delay(40L)
            }
        } else {
            val unreadOut = (session.stdout.producedEnd() - cursor.stdoutOffset).coerceAtLeast(0L)
            val unreadErr = (session.stderr.producedEnd() - cursor.stderrOffset).coerceAtLeast(0L)
            val unreadTotal = unreadOut + unreadErr
            val hasUnreadNow = hasExplicitCursor && unreadTotal > 0L
            val pageFull = hasExplicitCursor && unreadTotal >= policy.maxOutputChars.toLong()
            if (!pageFull) {
                var lastTotal = session.stdout.totalBytes() + session.stderr.totalBytes()
                var lastChangeNanos = if (hasUnreadNow) System.nanoTime() else 0L
                val quietThresholdNanos = TimeUnit.MILLISECONDS.toNanos(500L)
                while (session.process.isAlive && System.nanoTime() < untilNanos) {
                    val curTotal = session.stdout.totalBytes() + session.stderr.totalBytes()
                    val now = System.nanoTime()
                    if (curTotal > lastTotal) {
                        lastTotal = curTotal
                        lastChangeNanos = now
                    } else if (lastChangeNanos > 0L && now - lastChangeNanos >= quietThresholdNanos) {
                        // Output arrived (before or during this poll) and went quiet (e.g., interactive prompt); return promptly.
                        break
                    }
                    val liveUnread = (session.stdout.producedEnd() - cursor.stdoutOffset).coerceAtLeast(0L) +
                        (session.stderr.producedEnd() - cursor.stderrOffset).coerceAtLeast(0L)
                    if (hasExplicitCursor && liveUnread >= policy.maxOutputChars.toLong()) break
                    delay(40L)
                }
            }
        }
        if (!session.process.isAlive) {
            // Allow watchdog & stream drainers a short window to finish cleanly without invoking terminateSession here.
            val settleUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250L)
            while ((session.terminalReason.get() == null || !session.stdout.isFinished() || !session.stderr.isFinished()) &&
                System.nanoTime() < settleUntil
            ) {
                delay(15L)
            }
        }
    }

    private fun terminateSession(session: ManagedSession, reason: String) = synchronized(session) {
        val currentReason = session.terminalReason.get()
        if (session.cleanupCompleted.get() && (session.terminationVerified || !session.kernelContained)) {
            return@synchronized
        }
        // When detached daemons are preserved (e.g. non-checkpoint headless runs), a command that exited naturally
        // must NOT reap detached background services (nginx, postgres, nohup ...) via killTree/leaseTag.
        if (policy.preserveDetachedDaemons && reason == "exited" && !session.process.isAlive) {
            session.terminationVerified = false
            session.cleanupCompleted.set(true)
            session.releaseWriterHold()
            if (currentReason == null || currentReason == "termination_unverified") {
                session.terminalReason.set(reason)
            }
            session.cancelPendingStdin()
            session.finishedAtNanos.compareAndSet(0L, System.nanoTime())
            session.awaitReadersBriefly()
            return@synchronized
        }
        val rawVerified = ProcessTreeKiller.killTree(
            session.process,
            holdFile = session.holdFile,
            leaseTag = session.leaseTag,
            expectedStartInstantMillis = session.processStartInstantMillis,
        )
        // Without OS kernel subtree containment (e.g. macOS or Linux without subreaper), termination of detached
        // descendants cannot be certified unless detached-daemon preservation mode intentionally disabled subreaper.
        val verified = rawVerified && (session.kernelContained || policy.preserveDetachedDaemons)
        session.terminationVerified = verified
        if (verified || (rawVerified && !session.kernelContained)) {
            session.cleanupCompleted.set(true)
            session.releaseWriterHold()
            if (currentReason == null || currentReason == "termination_unverified") {
                session.terminalReason.set(reason)
            }
        } else {
            session.terminalReason.compareAndSet(null, "termination_unverified")
        }
        session.cancelPendingStdin()
        session.finishedAtNanos.compareAndSet(0L, System.nanoTime())
        session.awaitReadersBriefly()
    }

    private data class OutputBudgetSlice(
        val outWin: OutputWindow,
        val errWin: OutputWindow,
        val stdoutTail: String?,
        val stderrTail: String?,
    )

    private data class SnapshotMutationInfo(
        val workspaceMutated: Boolean?,
        val sourceMutated: Boolean?,
        val mutatedFiles: List<String>,
    )

    /** Pure non-destructive observation at [cursor] enforcing a combined JSON-encoded page budget across stdout, stderr, and tail previews. */
    private fun snapshotAt(session: ManagedSession, cursor: OutputCursor): ProcessSnapshot {
        val slice = readBudgetedOutputs(session, cursor)
        val status = session.currentStatus()
        val exitCode = if (status == "running") null else session.exitCodeOrNull()
        val hasMore = slice.outWin.hasMore || slice.errWin.hasMore
        val lostAny = slice.outWin.lostChars > 0L || slice.errWin.lostChars > 0L
        val mutation = computeSnapshotMutation(session, status)
        val exitStatusReliable = !(status == "exited" && exitCode == 0 && HeadlessQuickIndex.hasTopLevelPipe(session.command))
        return ProcessSnapshot(
            sessionId = session.id,
            command = session.command,
            cwd = session.cwdDisplay,
            status = status,
            exitCode = exitCode,
            stdout = slice.outWin.text,
            stderr = slice.errWin.text,
            nextCursor = OutputCursor(slice.outWin.nextOffset, slice.errWin.nextOffset).format(),
            hasMore = hasMore,
            stdoutLost = slice.outWin.lostChars,
            stderrLost = slice.errWin.lostChars,
            outputComplete = slice.outWin.complete && slice.errWin.complete,
            truncated = hasMore || lostAny,
            elapsedMs = session.elapsedMs(),
            terminationVerified = status != "running" && session.terminationVerified,
            stdoutTotalBytes = session.stdout.totalBytes(),
            stderrTotalBytes = session.stderr.totalBytes(),
            stdoutTail = slice.stdoutTail,
            stderrTail = slice.stderrTail,
            sandboxed = session.sandboxed,
            sandboxBackend = session.sandboxBackend,
            sandboxWarning = session.sandboxWarning,
            workspaceMutated = mutation.workspaceMutated,
            sourceMutated = mutation.sourceMutated,
            exitStatusReliable = exitStatusReliable,
            workspaceMutationTracked = checkpointManager != null || session.hasWorkspaceTracking(),
            mutatedFiles = mutation.mutatedFiles,
            activeBackgroundSessions = listOtherActiveSessions(session),
        )
    }

    private fun readBudgetedOutputs(session: ManagedSession, cursor: OutputCursor): OutputBudgetSlice {
        val totalEncodedBudget = policy.maxOutputChars
        val reserveForTails = minOf(TAIL_PREVIEW_STDOUT_CHARS + TAIL_PREVIEW_STDERR_CHARS, totalEncodedBudget / 4)
        val mainBudget = maxOf(totalEncodedBudget - reserveForTails, 32)
        val outFirstBudget = maxOf(mainBudget - maxOf(mainBudget / 3, 16), 16)
        val outInitial = session.stdout.readFrom(cursor.stdoutOffset, outFirstBudget, maxEncodedChars = outFirstBudget)
        val errBudget = maxOf(mainBudget - outInitial.encodedLength, 16)
        val errWin = session.stderr.readFrom(cursor.stderrOffset, errBudget, maxEncodedChars = errBudget)
        val outFinalBudget = maxOf(mainBudget - errWin.encodedLength, 16)
        val outWin = if (outInitial.hasMore && outFinalBudget > outFirstBudget) {
            session.stdout.readFrom(cursor.stdoutOffset, outFinalBudget, maxEncodedChars = outFinalBudget)
        } else {
            outInitial
        }
        val remainingTailBudget = (totalEncodedBudget - outWin.encodedLength - errWin.encodedLength).coerceAtLeast(0)
        val outTailBudget = if (outWin.hasMore && remainingTailBudget >= 64) {
            minOf(TAIL_PREVIEW_STDOUT_CHARS, if (errWin.hasMore) (remainingTailBudget * 2) / 3 else remainingTailBudget)
        } else 0
        val errTailBudget = if (errWin.hasMore && remainingTailBudget - outTailBudget >= 64) {
            minOf(TAIL_PREVIEW_STDERR_CHARS, remainingTailBudget - outTailBudget)
        } else 0
        val stdoutTail = if (outTailBudget > 0) session.stdout.readTail(outTailBudget, maxEncodedChars = outTailBudget).takeIf { it.isNotEmpty() } else null
        val stderrTail = if (errTailBudget > 0) session.stderr.readTail(errTailBudget, maxEncodedChars = errTailBudget).takeIf { it.isNotEmpty() } else null
        return OutputBudgetSlice(outWin, errWin, stdoutTail, stderrTail)
    }

    private fun computeSnapshotMutation(session: ManagedSession, status: String): SnapshotMutationInfo {
        val resolvedTerminal = status != "running" && status != "termination_unverified"
        val diff = if (resolvedTerminal) {
            session.computeFinalWorkspaceDiff(checkpointManager, pathGuard, policy.quickIndexExcludedRoots)
        } else {
            null
        }
        val observedMutated = when {
            !resolvedTerminal || diff == null -> null
            diff.mutated -> true
            diff.complete -> false
            else -> null
        }
        val nonEphemeral = diff?.allPaths?.filter { !HeadlessQuickIndex.isEphemeralPath(it) }.orEmpty()
        val sourceMutated = when {
            !resolvedTerminal || diff == null -> null
            diff.mutated -> nonEphemeral.isNotEmpty()
            diff.complete -> false
            else -> null
        }
        val reported = if (nonEphemeral.isNotEmpty()) nonEphemeral.take(20) else diff?.allPaths?.take(20).orEmpty()
        return SnapshotMutationInfo(observedMutated, sourceMutated, reported)
    }

    private fun listOtherActiveSessions(session: ManagedSession): List<ProcessSummary> =
        sessions.values
            .filter { it.ownerSessionId == session.ownerSessionId && it.id != session.id && it.active() }
            .sortedBy { it.sequence }
            .map { s ->
                ProcessSummary(
                    sessionId = s.id,
                    ownerSessionId = s.ownerSessionId,
                    command = s.command,
                    cwd = s.cwdDisplay,
                    status = s.currentStatus(),
                    exitCode = s.exitCodeOrNull(),
                    elapsedMs = s.elapsedMs(),
                )
            }

    private fun pruneOldExitedSessionsLocked() {
        val exited = sessions.values.filter { !it.active() }.sortedBy { it.sequence }
        val overflow = exited.size - policy.maxRetainedExitedSessions
        if (overflow > 0) exited.take(overflow).forEach { sessions.remove(it.id) }
    }

    private fun requireOwnedSession(ownerSessionId: String, sessionId: String): ManagedSession {
        val session = sessions[sessionId]
            ?: throw ProcessValidationException(
                code = ProcessErrorCodes.UNKNOWN_SESSION,
                message = "Unknown process session: '$sessionId'.",
                hint = "Call list_processes to inspect active and recently exited sessions.",
            )
        if (session.ownerSessionId != ownerSessionId) {
            throw ProcessValidationException(
                code = ProcessErrorCodes.SESSION_OWNERSHIP_DENIED,
                message = "Process session '$sessionId' belongs to a different conversation.",
            )
        }
        return session
    }

    private fun shellCommand(command: String): List<String> {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        return if ("win" in os) listOf("cmd.exe", "/c", command) else listOf(preferredUnixShell, "-c", command)
    }

    private data class StdinWriteOp(
        val bytes: ByteArray,
        val closeAfter: Boolean,
        val deadline: Long,
        val done: CompletableDeferred<StdinDelivery> = CompletableDeferred(),
        val state: AtomicReference<WriteState> = AtomicReference(WriteState.QUEUED),
    )

    private enum class WriteState { QUEUED, WRITING, CANCELLED }

    private class ManagedSession(
        val sequence: Int,
        val id: String,
        val ownerSessionId: String,
        val command: String,
        val cwdDisplay: String,
        val process: Process,
        val startedAtNanos: Long,
        val deadlineAtNanos: Long,
        maxRetainedPerStream: Int,
        val sandboxed: Boolean = false,
        val sandboxBackend: String = "off",
        val sandboxWarning: String? = null,
        private val preWorkspaceIndex: Map<String, QuickFileStat>? = null,
        private val preWorkspaceComplete: Boolean = true,
        val holdFile: Path? = null,
        val leaseTag: String? = null,
        val kernelContained: Boolean = true,
        val processStartInstantMillis: Long = -1L,
        private val writerHold: AutoCloseable? = null,
    ) {
        val cleanupCompleted = AtomicBoolean(false)
        private val writerHoldReleased = AtomicBoolean(false)
        fun releaseWriterHold() {
            if (writerHoldReleased.compareAndSet(false, true)) runCatching { writerHold?.close() }
        }
        fun active() = terminalReason.get() == null ||
            (!terminationVerified && !cleanupCompleted.get() && ProcessTreeKiller.isAlive(process, holdFile, leaseTag, processStartInstantMillis))

        private val cachedWorkspaceDiff = AtomicReference<WorkspaceMutationDiff?>(null)

        fun hasWorkspaceTracking(): Boolean = preWorkspaceIndex != null

        fun computeFinalWorkspaceDiff(
            manager: WorkspaceCheckpointManager?,
            pathGuard: WorkspacePathGuard,
            excludedRoots: Set<Path>,
        ): WorkspaceMutationDiff? {
            val pre = preWorkspaceIndex ?: return null
            cachedWorkspaceDiff.get()?.let { return it }
            val diff = if (manager != null) {
                runCatching { manager.diffQuickIndex(pre, preWorkspaceComplete) }.getOrNull()
            } else {
                runCatching { HeadlessQuickIndex.diff(pre, preWorkspaceComplete, pathGuard, excludedRoots) }.getOrNull()
            } ?: return null
            cachedWorkspaceDiff.compareAndSet(null, diff)
            return cachedWorkspaceDiff.get()
        }

        val stdout = BoundedOutputBuffer(maxRetainedPerStream)
        val stderr = BoundedOutputBuffer(maxRetainedPerStream)
        val finishedAtNanos = AtomicLong(0L)
        @Volatile var terminationVerified = false
        val terminalReason = AtomicReference<String?>(null)
        private val stdinQueue = LinkedBlockingQueue<StdinWriteOp>(16)
        private val stdinClosed = AtomicBoolean(false)
        private lateinit var outThread: Thread
        private lateinit var errThread: Thread
        private lateinit var stdinThread: Thread

        fun validateCursor(cursor: OutputCursor) {
            stdout.validateOffset(cursor.stdoutOffset)
            stderr.validateOffset(cursor.stderrOffset)
        }

        fun startWatchers(onExit: (String) -> Unit) {
            outThread = spawnDrain("$id-stdout", process.inputStream, stdout)
            errThread = spawnDrain("$id-stderr", process.errorStream, stderr)
            stdinThread = spawnStdinWriter()
            thread(isDaemon = true, name = "$id-watchdog") {
                var exited = false
                while (true) {
                    val remainingNanos = deadlineAtNanos - System.nanoTime()
                    if (remainingNanos <= 0L) break
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
                    exited = runCatching { process.waitFor(remainingMs, TimeUnit.MILLISECONDS) }.getOrDefault(true)
                    if (exited || !process.isAlive) break
                }
                onExit(if (!exited && process.isAlive) "timed_out" else "exited")
            }
        }

        suspend fun enqueueStdin(bytes: ByteArray, closeAfter: Boolean, timeoutMillis: Long): StdinDelivery {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            val op = StdinWriteOp(bytes, closeAfter, deadline)
            if (stdinClosed.get() || !stdinQueue.offer(op)) return StdinDelivery.NOT_STARTED
            try {
                withTimeoutOrNull(timeoutMillis) { op.done.await() }?.let { return it }
            } finally {
                if (op.state.compareAndSet(WriteState.QUEUED, WriteState.CANCELLED)) stdinQueue.remove(op)
            }
            return if (op.state.get() == WriteState.WRITING) StdinDelivery.UNCERTAIN_AFTER_START
            else StdinDelivery.NOT_STARTED
        }

        fun cancelPendingStdin() {
            stdinClosed.set(true)
            while (true) {
                val op = stdinQueue.poll() ?: break
                op.done.complete(StdinDelivery.NOT_STARTED)
            }
            if (::stdinThread.isInitialized) stdinThread.interrupt()
            thread(isDaemon = true, name = "$id-close") { runCatching { process.outputStream.close() } }
        }

        fun awaitReadersBriefly() {
            if (::outThread.isInitialized) runCatching { outThread.join(250L) }
            if (::errThread.isInitialized) runCatching { errThread.join(250L) }
        }

        fun currentStatus(): String = terminalReason.get() ?: "running"

        fun exitCodeOrNull(): Int? = if (process.isAlive) null else runCatching { process.exitValue() }.getOrNull()

        fun elapsedMs(): Long {
            val end = finishedAtNanos.get().takeIf { it > 0L } ?: System.nanoTime()
            return TimeUnit.NANOSECONDS.toMillis((end - startedAtNanos).coerceAtLeast(0L))
        }

        private fun spawnStdinWriter(): Thread = thread(isDaemon = true, name = "$id-stdin") {
            val out = process.outputStream
            try {
                while (!stdinClosed.get() && process.isAlive) {
                    val op = stdinQueue.poll(100L, TimeUnit.MILLISECONDS) ?: continue
                    if (System.nanoTime() >= op.deadline ||
                        !op.state.compareAndSet(WriteState.QUEUED, WriteState.WRITING)
                    ) {
                        op.done.complete(StdinDelivery.NOT_STARTED)
                        continue
                    }
                    try {
                        if (op.bytes.isNotEmpty()) {
                            out.write(op.bytes)
                            out.flush()
                        }
                        if (op.closeAfter) {
                            stdinClosed.set(true)
                            out.close()
                        }
                    } catch (failure: Exception) {
                        op.done.complete(StdinDelivery.UNCERTAIN_AFTER_START)
                        throw failure
                    }
                    op.done.complete(StdinDelivery.DELIVERED)
                }
            } catch (_: Exception) {
                // Process exited, pipe broke, or stdin writer interrupted during cancellation.
            } finally {
                stdinClosed.set(true)
                while (true) {
                    val op = stdinQueue.poll() ?: break
                    op.done.complete(StdinDelivery.NOT_STARTED)
                }
            }
        }

        private fun spawnDrain(name: String, stream: InputStream, target: BoundedOutputBuffer): Thread =
            thread(isDaemon = true, name = name) {
                val buf = ByteArray(4096)
                try {
                    while (true) {
                        val n = stream.read(buf)
                        if (n < 0) break
                        target.append(buf, n)
                    }
                } catch (_: IOException) {
                    // Stream closed during process termination.
                } finally {
                    target.finish()
                }
            }
    }

    companion object {
        private const val TAIL_PREVIEW_STDOUT_CHARS = 3_000
        private const val TAIL_PREVIEW_STDERR_CHARS = 1_500
        internal val preferredUnixShell: String by lazy {
            listOf("/bin/bash", "/usr/bin/bash", "/usr/local/bin/bash")
                .firstOrNull { Files.isExecutable(Path.of(it)) }
                ?: "/bin/sh"
        }
    }
}
