package cc.noharry.bothy.desktop.process

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.ref.Cleaner
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Atomic Windows Job-bound [Process] launcher using `CreateProcessW(..., CREATE_SUSPENDED)` ->
 * `AssignProcessToJobObject` -> `IsProcessInJob` -> `ResumeThread` so ZERO user-mode instructions
 * execute in the child before Job Object containment (with `JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE`) is verified.
 */
internal object WindowsJobProcessLauncher {
    private const val HANDLE_FLAG_INHERIT = 0x00000001
    private const val STARTF_USESTDHANDLES = 0x00000100
    private const val CREATE_SUSPENDED = 0x00000004
    private const val CREATE_UNICODE_ENVIRONMENT = 0x00000400
    private const val JOB_OBJECT_EXTENDED_LIMIT_INFORMATION = 9
    private const val JOB_OBJECT_BASIC_PROCESS_ID_LIST = 3
    private const val JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x00002000
    private const val WAIT_OBJECT_0 = 0
    private const val WAIT_TIMEOUT = 0x00000102
    private const val INFINITE = -1
    private const val STILL_ACTIVE = 259
    private const val ERROR_BROKEN_PIPE = 109
    private const val ERROR_NO_DATA = 232

    private val cleaner: Cleaner = Cleaner.create()

    @Structure.FieldOrder("nLength", "lpSecurityDescriptor", "bInheritHandle")
    class SecurityAttributes : Structure() {
        @JvmField var nLength: Int = 0
        @JvmField var lpSecurityDescriptor: Pointer? = null
        @JvmField var bInheritHandle: Boolean = false
    }

    @Structure.FieldOrder(
        "cb",
        "lpReserved",
        "lpDesktop",
        "lpTitle",
        "dwX",
        "dwY",
        "dwXSize",
        "dwYSize",
        "dwXCountChars",
        "dwYCountChars",
        "dwFillAttribute",
        "dwFlags",
        "wShowWindow",
        "cbReserved2",
        "lpReserved2",
        "hStdInput",
        "hStdOutput",
        "hStdError",
    )
    class StartupInfoW : Structure() {
        @JvmField var cb: Int = 0
        @JvmField var lpReserved: Pointer? = null
        @JvmField var lpDesktop: Pointer? = null
        @JvmField var lpTitle: Pointer? = null
        @JvmField var dwX: Int = 0
        @JvmField var dwY: Int = 0
        @JvmField var dwXSize: Int = 0
        @JvmField var dwYSize: Int = 0
        @JvmField var dwXCountChars: Int = 0
        @JvmField var dwYCountChars: Int = 0
        @JvmField var dwFillAttribute: Int = 0
        @JvmField var dwFlags: Int = 0
        @JvmField var wShowWindow: Short = 0
        @JvmField var cbReserved2: Short = 0
        @JvmField var lpReserved2: Pointer? = null
        @JvmField var hStdInput: Pointer? = null
        @JvmField var hStdOutput: Pointer? = null
        @JvmField var hStdError: Pointer? = null
    }

    @Structure.FieldOrder("hProcess", "hThread", "dwProcessId", "dwThreadId")
    class ProcessInformation : Structure() {
        @JvmField var hProcess: Pointer? = null
        @JvmField var hThread: Pointer? = null
        @JvmField var dwProcessId: Int = 0
        @JvmField var dwThreadId: Int = 0
    }

    internal interface Kernel32Win : Library {
        fun CreateJobObjectW(lpJobAttributes: Pointer?, lpName: Pointer?): Pointer?
        fun SetInformationJobObject(
            hJob: Pointer,
            jobObjectInformationClass: Int,
            lpJobObjectInformation: Pointer,
            cbJobObjectInformationLength: Int,
        ): Boolean
        fun QueryInformationJobObject(
            hJob: Pointer,
            jobObjectInformationClass: Int,
            lpJobObjectInformation: Pointer,
            cbJobObjectInformationLength: Int,
            lpReturnLength: IntByReference?,
        ): Boolean
        fun AssignProcessToJobObject(hJob: Pointer, hProcess: Pointer): Boolean
        fun IsProcessInJob(hProcess: Pointer, hJob: Pointer, result: IntByReference): Boolean
        fun TerminateJobObject(hJob: Pointer, uExitCode: Int): Boolean
        fun CreatePipe(
            hReadPipe: PointerByReference,
            hWritePipe: PointerByReference,
            lpPipeAttributes: SecurityAttributes,
            nSize: Int,
        ): Boolean
        fun SetHandleInformation(hObject: Pointer, dwMask: Int, dwFlags: Int): Boolean
        fun CreateProcessW(
            lpApplicationName: WString?,
            lpCommandLine: CharArray,
            lpProcessAttributes: Pointer?,
            lpThreadAttributes: Pointer?,
            bInheritHandles: Boolean,
            dwCreationFlags: Int,
            lpEnvironment: Pointer?,
            lpCurrentDirectory: WString?,
            lpStartupInfo: StartupInfoW,
            lpProcessInformation: ProcessInformation,
        ): Boolean
        fun ResumeThread(hThread: Pointer): Int
        fun TerminateProcess(hProcess: Pointer, uExitCode: Int): Boolean
        fun WaitForSingleObject(hHandle: Pointer, dwMilliseconds: Int): Int
        fun GetExitCodeProcess(hProcess: Pointer, lpExitCode: IntByReference): Boolean
        fun ReadFile(
            hFile: Pointer,
            lpBuffer: ByteArray,
            nNumberOfBytesToRead: Int,
            lpNumberOfBytesRead: IntByReference,
            lpOverlapped: Pointer?,
        ): Boolean
        fun WriteFile(
            hFile: Pointer,
            lpBuffer: ByteArray,
            nNumberOfBytesToWrite: Int,
            lpNumberOfBytesWritten: IntByReference,
            lpOverlapped: Pointer?,
        ): Boolean
        fun CloseHandle(hObject: Pointer): Boolean
    }

    private val kernel32: Kernel32Win by lazy { Native.load("kernel32", Kernel32Win::class.java) }

    fun createConfiguredJobStrict(): Pointer {
        val job = kernel32.CreateJobObjectW(null, null)
            ?: throw IOException("Windows CreateJobObjectW failed (lastError=${Native.getLastError()}).")
        try {
            val infoSize = if (Native.POINTER_SIZE == 8) 144 else 112
            val mem = Memory(infoSize.toLong())
            mem.clear()
            mem.setInt(16L, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE)
            if (!kernel32.SetInformationJobObject(job, JOB_OBJECT_EXTENDED_LIMIT_INFORMATION, mem, infoSize)) {
                throw IOException("Windows SetInformationJobObject(KILL_ON_JOB_CLOSE) failed (lastError=${Native.getLastError()}).")
            }
            return job
        } catch (t: Throwable) {
            runCatching { kernel32.CloseHandle(job) }
            throw t
        }
    }

    fun isJobAlive(job: Pointer): Boolean = try {
        val buf = Memory(512L)
        buf.clear()
        val retLen = IntByReference()
        val ok = kernel32.QueryInformationJobObject(job, JOB_OBJECT_BASIC_PROCESS_ID_LIST, buf, 512, retLen)
        if (!ok) true else buf.getInt(0L) > 0
    } catch (_: Throwable) {
        true
    }

    fun terminateJob(job: Pointer) {
        runCatching { kernel32.TerminateJobObject(job, 1) }
    }

    fun closeHandle(handle: Pointer) {
        runCatching { kernel32.CloseHandle(handle) }
    }

    /**
     * Atomically creates a suspended Win32 child process, assigns and verifies Job Object membership,
     * registers `(pid, job)` via [onJobAssigned], and only then resumes the primary thread.
     */
    fun startAtomic(
        builder: ProcessBuilder,
        onJobAssigned: (Long, Pointer) -> Unit,
        onJobRevoked: (Long) -> Unit,
    ): Process {
        val cmd = builder.command().toList()
        require(cmd.isNotEmpty()) { "Command must not be empty." }
        val job = createConfiguredJobStrict()
        val sa = SecurityAttributes().apply {
            nLength = size()
            bInheritHandle = true
        }
        var stdinRead: Pointer? = null
        var stdinWrite: Pointer? = null
        var stdoutRead: Pointer? = null
        var stdoutWrite: Pointer? = null
        var stderrRead: Pointer? = null
        var stderrWrite: Pointer? = null
        var hProcess: Pointer? = null
        var hThread: Pointer? = null
        var assignedPid: Long? = null

        fun createPipePair(parentIsRead: Boolean): Pair<Pointer, Pointer> {
            val r = PointerByReference()
            val w = PointerByReference()
            if (!kernel32.CreatePipe(r, w, sa, 0)) {
                throw IOException("Windows CreatePipe failed (lastError=${Native.getLastError()}).")
            }
            val readEnd = checkNotNull(r.value)
            val writeEnd = checkNotNull(w.value)
            val parentEnd = if (parentIsRead) readEnd else writeEnd
            if (!kernel32.SetHandleInformation(parentEnd, HANDLE_FLAG_INHERIT, 0)) {
                closeHandle(readEnd)
                closeHandle(writeEnd)
                throw IOException("Windows SetHandleInformation failed (lastError=${Native.getLastError()}).")
            }
            return readEnd to writeEnd
        }

        try {
            val (inR, inW) = createPipePair(parentIsRead = false)
            stdinRead = inR
            stdinWrite = inW
            val (outR, outW) = createPipePair(parentIsRead = true)
            stdoutRead = outR
            stdoutWrite = outW
            val mergeStderr = builder.redirectErrorStream()
            if (!mergeStderr) {
                val (errR, errW) = createPipePair(parentIsRead = true)
                stderrRead = errR
                stderrWrite = errW
            }

            val si = StartupInfoW().apply {
                cb = size()
                dwFlags = STARTF_USESTDHANDLES
                hStdInput = stdinRead
                hStdOutput = stdoutWrite
                hStdError = if (mergeStderr) stdoutWrite else stderrWrite
            }
            val pi = ProcessInformation()
            val cmdLine = (quoteWindowsCommandLine(cmd) + "\u0000").toCharArray()
            val envBlock = buildUnicodeEnvironmentBlock(builder.environment())
            val cwd = builder.directory()?.toPath()?.toAbsolutePath()?.toString()?.let(::WString)

            val created = kernel32.CreateProcessW(
                null,
                cmdLine,
                null,
                null,
                true,
                CREATE_SUSPENDED or CREATE_UNICODE_ENVIRONMENT,
                envBlock,
                cwd,
                si,
                pi,
            )
            if (!created) {
                throw IOException("Windows CreateProcessW(CREATE_SUSPENDED) failed (lastError=${Native.getLastError()}).")
            }
            hProcess = checkNotNull(pi.hProcess)
            hThread = checkNotNull(pi.hThread)
            val pid = pi.dwProcessId.toLong() and 0xFFFFFFFFL

            // Close child pipe ends in parent immediately so EOF propagates cleanly on child exit.
            closeHandle(stdinRead).also { stdinRead = null }
            closeHandle(stdoutWrite).also { stdoutWrite = null }
            stderrWrite?.let { closeHandle(it); stderrWrite = null }

            // Assign & verify Job Object BEFORE a single child instruction executes!
            if (!kernel32.AssignProcessToJobObject(job, hProcess)) {
                throw IOException("Windows AssignProcessToJobObject($pid) failed (lastError=${Native.getLastError()}).")
            }
            val inJob = IntByReference(0)
            if (!kernel32.IsProcessInJob(hProcess, job, inJob) || inJob.value == 0) {
                throw IOException("Windows IsProcessInJob($pid) verification failed (lastError=${Native.getLastError()}).")
            }
            onJobAssigned(pid, job)
            assignedPid = pid

            if (kernel32.ResumeThread(hThread) == -1) {
                throw IOException("Windows ResumeThread($pid) failed (lastError=${Native.getLastError()}).")
            }
            closeHandle(hThread).also { hThread = null }

            val procHandle = hProcess
            hProcess = null
            val pIn = checkNotNull(stdinWrite).also { stdinWrite = null }
            val pOut = checkNotNull(stdoutRead).also { stdoutRead = null }
            val pErr = stderrRead.also { stderrRead = null }
            return WindowsJobProcess(
                processId = pid,
                hProcess = procHandle,
                jobHandle = job,
                stdinWriteHandle = pIn,
                stdoutReadHandle = pOut,
                stderrReadHandle = pErr,
            )
        } catch (t: Throwable) {
            hProcess?.let { runCatching { kernel32.TerminateProcess(it, 1) } }
            terminateJob(job)
            assignedPid?.let(onJobRevoked)
            closeHandle(job)
            hThread?.let(::closeHandle)
            hProcess?.let(::closeHandle)
            stdinRead?.let(::closeHandle)
            stdinWrite?.let(::closeHandle)
            stdoutRead?.let(::closeHandle)
            stdoutWrite?.let(::closeHandle)
            stderrRead?.let(::closeHandle)
            stderrWrite?.let(::closeHandle)
            throw t
        }
    }

    internal fun quoteWindowsCommandLine(args: List<String>): String =
        args.joinToString(" ") { arg ->
            if (arg.isNotEmpty() && arg.none { it == ' ' || it == '\t' || it == '"' }) {
                arg
            } else {
                buildString {
                    append('"')
                    var backslashes = 0
                    for (ch in arg) {
                        when (ch) {
                            '\\' -> backslashes++
                            '"' -> {
                                repeat(backslashes * 2 + 1) { append('\\') }
                                append('"')
                                backslashes = 0
                            }
                            else -> {
                                repeat(backslashes) { append('\\') }
                                backslashes = 0
                                append(ch)
                            }
                        }
                    }
                    repeat(backslashes * 2) { append('\\') }
                    append('"')
                }
            }
        }

    internal fun buildUnicodeEnvironmentBlock(env: Map<String, String>): Memory {
        val sorted = env.entries.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.key })
        val sb = StringBuilder()
        for ((k, v) in sorted) {
            sb.append(k).append('=').append(v).append('\u0000')
        }
        sb.append('\u0000')
        val bytes = sb.toString().toByteArray(StandardCharsets.UTF_16LE)
        val mem = Memory(bytes.size.toLong())
        mem.write(0L, bytes, 0, bytes.size)
        return mem
    }

    private class HandleHolder(
        @Volatile var handle: Pointer?,
    ) : Runnable {
        private val closed = AtomicBoolean(false)
        override fun run() {
            if (closed.compareAndSet(false, true)) {
                handle?.let(::closeHandle)
                handle = null
            }
        }
    }

    private class WinPipeInputStream(handle: Pointer) : InputStream() {
        private val holder = HandleHolder(handle)
        private val cleanable = cleaner.register(this, holder)
        private val single = ByteArray(1)

        override fun read(): Int {
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val h = holder.handle ?: return -1
            val buf = if (off == 0) b else ByteArray(len)
            val readRef = IntByReference(0)
            val ok = kernel32.ReadFile(h, buf, len, readRef, null)
            if (!ok) {
                val err = Native.getLastError()
                if (err == ERROR_BROKEN_PIPE || err == ERROR_NO_DATA) return -1
                throw IOException("Windows ReadFile failed (lastError=$err).")
            }
            val n = readRef.value
            if (n <= 0) return -1
            if (off != 0) System.arraycopy(buf, 0, b, off, n)
            return n
        }

        override fun close() {
            cleanable.clean()
        }
    }

    private class WinPipeOutputStream(handle: Pointer) : OutputStream() {
        private val holder = HandleHolder(handle)
        private val cleanable = cleaner.register(this, holder)
        private val single = ByteArray(1)

        override fun write(b: Int) {
            single[0] = b.toByte()
            write(single, 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len == 0) return
            val h = holder.handle ?: throw IOException("Stream closed.")
            var remaining = len
            var offset = off
            while (remaining > 0) {
                val chunk = if (offset == 0 && remaining == b.size) b else b.copyOfRange(offset, offset + remaining)
                val writtenRef = IntByReference(0)
                if (!kernel32.WriteFile(h, chunk, chunk.size, writtenRef, null)) {
                    throw IOException("Windows WriteFile failed (lastError=${Native.getLastError()}).")
                }
                val n = writtenRef.value
                if (n <= 0) throw IOException("Windows WriteFile wrote 0 bytes.")
                offset += n
                remaining -= n
            }
        }

        override fun close() {
            cleanable.clean()
        }
    }

    private class WindowsJobProcess(
        private val processId: Long,
        hProcess: Pointer,
        private val jobHandle: Pointer,
        stdinWriteHandle: Pointer,
        stdoutReadHandle: Pointer,
        stderrReadHandle: Pointer?,
    ) : Process() {
        private val procHolder = HandleHolder(hProcess)
        private val cleanable = cleaner.register(this, procHolder)
        private val stdinStream = WinPipeOutputStream(stdinWriteHandle)
        private val stdoutStream = WinPipeInputStream(stdoutReadHandle)
        private val stderrStream: InputStream = stderrReadHandle?.let(::WinPipeInputStream) ?: InputStream.nullInputStream()
        private val cachedExit = AtomicInteger(Int.MIN_VALUE)

        override fun pid(): Long = processId
        override fun getOutputStream(): OutputStream = stdinStream
        override fun getInputStream(): InputStream = stdoutStream
        override fun getErrorStream(): InputStream = stderrStream

        override fun isAlive(): Boolean {
            if (cachedExit.get() != Int.MIN_VALUE) return false
            val h = procHolder.handle ?: return false
            val rc = kernel32.WaitForSingleObject(h, 0)
            if (rc == WAIT_OBJECT_0) {
                refreshExitCode(h)
                return false
            }
            return rc == WAIT_TIMEOUT
        }

        override fun waitFor(): Int {
            val cached = cachedExit.get()
            if (cached != Int.MIN_VALUE) return cached
            val h = procHolder.handle ?: return cachedExit.get().takeIf { it != Int.MIN_VALUE } ?: 0
            while (true) {
                if (Thread.interrupted()) throw InterruptedException("Interrupted waiting for Windows process $processId.")
                val rc = kernel32.WaitForSingleObject(h, 50)
                if (rc == WAIT_OBJECT_0) {
                    return refreshExitCode(h)
                }
                if (rc != WAIT_TIMEOUT) {
                    return refreshExitCode(h)
                }
            }
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (cachedExit.get() != Int.MIN_VALUE) return true
            val h = procHolder.handle ?: return true
            val deadlineNanos = System.nanoTime() + unit.toNanos(timeout.coerceAtLeast(0L))
            while (true) {
                if (Thread.interrupted()) throw InterruptedException("Interrupted waiting for Windows process $processId.")
                val remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).coerceIn(0L, 50L).toInt()
                val rc = kernel32.WaitForSingleObject(h, remMs)
                if (rc == WAIT_OBJECT_0) {
                    refreshExitCode(h)
                    return true
                }
                if (rc != WAIT_TIMEOUT) {
                    refreshExitCode(h)
                    return true
                }
                if (System.nanoTime() >= deadlineNanos) return false
            }
        }

        override fun exitValue(): Int {
            val cached = cachedExit.get()
            if (cached != Int.MIN_VALUE) return cached
            val h = procHolder.handle ?: throw IllegalThreadStateException("Process $processId has not exited.")
            if (kernel32.WaitForSingleObject(h, 0) != WAIT_OBJECT_0) {
                throw IllegalThreadStateException("Process $processId has not exited.")
            }
            return refreshExitCode(h)
        }

        override fun destroy() {
            terminateJob(jobHandle)
            procHolder.handle?.let { runCatching { kernel32.TerminateProcess(it, 1) } }
        }

        override fun destroyForcibly(): Process {
            destroy()
            return this
        }

        private fun refreshExitCode(h: Pointer): Int {
            val codeRef = IntByReference(0)
            val code = if (kernel32.GetExitCodeProcess(h, codeRef) && codeRef.value != STILL_ACTIVE) {
                codeRef.value
            } else {
                1
            }
            cachedExit.compareAndSet(Int.MIN_VALUE, code)
            cleanable.clean()
            return cachedExit.get()
        }
    }
}
