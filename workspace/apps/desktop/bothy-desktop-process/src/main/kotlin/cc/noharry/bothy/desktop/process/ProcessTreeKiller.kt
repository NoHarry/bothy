package cc.noharry.bothy.desktop.process

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Platform
import com.sun.jna.Pointer
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Thrown when OS-level post-spawn registration (PGID registry or Windows Job Object assignment) fails
 * AFTER the child process already started. Carries [process] and [terminationVerified] so callers never
 * misclassify a started child as `NOT_COMMITTED` or prematurely drop ownership of an unverified survivor.
 */
class PostSpawnRegistrationException(
    message: String,
    val process: Process,
    val terminationVerified: Boolean,
    cause: Throwable,
) : RuntimeException(message, cause)

/** Result of starting a managed child process together with whether OS kernel subtree containment is enforced. */
data class ManagedSpawnResult(
    val process: Process,
    val kernelContained: Boolean,
)

/** Only processes started here may be signalled by negative pid. */
object ProcessTreeKiller {
    private interface Signals : Library {
        fun kill(pid: Int, signal: Int): Int
        fun geteuid(): Int
        fun open(path: String, flags: Int): Int
        fun close(fd: Int): Int
        fun flock(fd: Int, operation: Int): Int
    }

    /**
     * Linux-only fixed-arity `syscall(2)` bindings (no JNA variadic `vararg args: Any?` dispatch).
     */
    private interface LinuxSyscalls : Library {
        fun syscall(number: NativeLong, pid: Int, flags: Int): NativeLong
        fun syscall(number: NativeLong, fd: Int, signal: Int, info: Pointer?, flags: Int): NativeLong
    }

    private const val SYS_PIDFD_SEND_SIGNAL = 424L
    private const val SYS_PIDFD_OPEN = 434L
    private const val ERRNO_ENOSYS = 38

    private val libc by lazy { Native.load("c", Signals::class.java) }
    private val linuxSyscalls by lazy { Native.load("c", LinuxSyscalls::class.java) }
    private val windowsJobs = ConcurrentHashMap<Long, Pointer>()

    /**
     * Linux `PR_SET_CHILD_SUBREAPER` supervisor:
     * - Enters its own session (`setsid`) so it survives JVM SIGKILL and its PGID == supervisor PID.
     * - Acquires a PRIVATE `O_CLOEXEC` `flock(2)` on `hold_path` that children/grandchildren CANNOT close or unlock.
     * - Calls `prctl(PR_SET_CHILD_SUBREAPER, 1)` so EVERY detached descendant (`setsid` + `env -i` + closed FDs) is
     *   reparented to this supervisor by the Linux kernel.
     * - Redirects its own FDs 0/1/2 to `/dev/null` after `fork()` so child pipe EOF propagates cleanly.
     * - On `SIGTERM`/`SIGINT`, recursively walks `/proc/<pid>/task/<tid>/children` and terminates ALL descendants
     *   (`SIGTERM` -> `SIGKILL` after 150ms) before waiting until `ECHILD`.
     * - Falls back cleanly to inheritable `flock` + `execvp` if `prctl(36)` is blocked by a strict seccomp filter.
     */
    private val linuxSubreaperScript: String = """
        import ctypes, fcntl, os, signal, sys, tempfile, time
        hold_path = sys.argv[1]
        env_path = sys.argv[2]
        bwrap_mode = sys.argv[3] == "1"
        cmd = sys.argv[4:]
        safe_host_env = {
            "PATH": "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "LANG": "C.UTF-8",
            "LC_ALL": "C.UTF-8",
        }
        child_env = {}
        if env_path:
            try:
                with open(env_path, "rb") as ef:
                    raw = ef.read()
            finally:
                try:
                    os.unlink(env_path)
                except OSError:
                    pass
            for entry in raw.split(b"\x00"):
                if b"=" in entry:
                    k, v = entry.split(b"=", 1)
                    child_env[k.decode("utf-8", "surrogateescape")] = v.decode("utf-8", "surrogateescape")
        os.setsid()
        lock_fd = None
        if hold_path:
            lock_fd = os.open(hold_path, os.O_RDWR | os.O_CLOEXEC)
            fcntl.flock(lock_fd, fcntl.LOCK_EX)
        libc = ctypes.CDLL(None, use_errno=True)
        libc.prctl.argtypes = [ctypes.c_int, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong]
        libc.prctl.restype = ctypes.c_int
        if libc.prctl(36, 1, 0, 0, 0) != 0:
            os._exit(125)
        SYS_PIDFD_SEND_SIGNAL = 424
        SYS_PIDFD_OPEN = 434
        self_test_fd = libc.syscall(ctypes.c_long(SYS_PIDFD_OPEN), ctypes.c_int(os.getpid()), ctypes.c_uint(0))
        if self_test_fd < 0:
            os._exit(125)
        pidfd_sig_ok = libc.syscall(ctypes.c_long(SYS_PIDFD_SEND_SIGNAL), ctypes.c_int(self_test_fd), ctypes.c_int(0), ctypes.c_void_p(0), ctypes.c_uint(0)) == 0
        try:
            os.close(self_test_fd)
        except OSError:
            pass
        if not pidfd_sig_ok:
            os._exit(125)
        def read_ppid(pid):
            try:
                with open(f"/proc/{pid}/stat", "r") as f:
                    raw = f.read()
                rp = raw.rfind(")")
                if rp < 0:
                    return None
                return int(raw[rp + 2:].split()[1])
            except Exception:
                return None
        def pidfd_alive(fd):
            ctypes.set_errno(0)
            rc = libc.syscall(ctypes.c_long(SYS_PIDFD_SEND_SIGNAL), ctypes.c_int(fd), ctypes.c_int(0), ctypes.c_void_p(0), ctypes.c_uint(0))
            if rc == 0:
                return True
            if ctypes.get_errno() not in (0, 3): # ESRCH means exited; EPERM/EACCES means live but denied
                unrecoverable_eperm[0] = True
            return False
        def signal_verified_descendants(root_pid, sig):
            # Pin BOTH parent AND child with pidfd_open, verify read_ppid(cp) == p AND verify BOTH parent pidfd
            # and child pidfd are STILL alive AFTER the ppid check (zero PID-reuse window at any tree depth, P1).
            ctypes.set_errno(0)
            root_fd = libc.syscall(ctypes.c_long(SYS_PIDFD_OPEN), ctypes.c_int(root_pid), ctypes.c_uint(0))
            if root_fd < 0:
                if ctypes.get_errno() not in (0, 3):
                    unrecoverable_eperm[0] = True
                return
            seen = {root_pid}
            stack = [(root_pid, root_fd)]
            pinned = []
            try:
                while stack:
                    p, p_fd = stack.pop()
                    if not pidfd_alive(p_fd):
                        continue
                    tdir = f"/proc/{p}/task"
                    try:
                        tids = os.listdir(tdir)
                    except OSError:
                        continue
                    for tid in tids:
                        try:
                            with open(f"{tdir}/{tid}/children", "r") as f:
                                toks = f.read().split()
                        except OSError:
                            continue
                        for tok in toks:
                            cp = int(tok)
                            if cp in seen:
                                continue
                            seen.add(cp)
                            ctypes.set_errno(0)
                            cp_fd = libc.syscall(ctypes.c_long(SYS_PIDFD_OPEN), ctypes.c_int(cp), ctypes.c_uint(0))
                            if cp_fd >= 0:
                                if read_ppid(cp) == p and pidfd_alive(p_fd) and pidfd_alive(cp_fd):
                                    pinned.append(cp_fd)
                                    stack.append((cp, cp_fd))
                                else:
                                    try:
                                        os.close(cp_fd)
                                    except OSError:
                                        pass
                            elif ctypes.get_errno() not in (0, 3):
                                unrecoverable_eperm[0] = True
                for fd in reversed(pinned):
                    ctypes.set_errno(0)
                    rc = libc.syscall(ctypes.c_long(SYS_PIDFD_SEND_SIGNAL), ctypes.c_int(fd), ctypes.c_int(sig), ctypes.c_void_p(0), ctypes.c_uint(0))
                    if rc != 0:
                        err = ctypes.get_errno()
                        if err not in (0, 3): # ESRCH is expected when descendant already exited
                            unrecoverable_eperm[0] = True
            finally:
                for fd in pinned:
                    try:
                        os.close(fd)
                    except OSError:
                        pass
                try:
                    os.close(root_fd)
                except OSError:
                    pass
        unrecoverable_eperm = [False]
        terminated = [False]
        def on_term(signum, frame):
            terminated[0] = True
            signal_verified_descendants(os.getpid(), signal.SIGTERM)
        signal.signal(signal.SIGTERM, on_term)
        signal.signal(signal.SIGINT, on_term)
        child_pid = os.fork()
        if child_pid == 0:
            if lock_fd is not None:
                os.close(lock_fd)
            signal.signal(signal.SIGTERM, signal.SIG_DFL)
            signal.signal(signal.SIGINT, signal.SIG_DFL)
            try:
                if bwrap_mode and env_path:
                    # Pass --clearenv/--setenv privately via an immediately-unlinked 0600 FD using bwrap --args <fd>:
                    # zero secrets in /proc/<pid>/cmdline AND zero LD_PRELOAD/tool vars in host bwrap environ (P0/P1).
                    args_fd, args_tmp = tempfile.mkstemp(prefix="bothy-bwrap-args-")
                    try:
                        os.unlink(args_tmp)
                    except OSError:
                        pass
                    buf = bytearray(b"--clearenv\x00")
                    for k, v in child_env.items():
                        if k and "=" not in k and "\x00" not in k and "\x00" not in v:
                            buf.extend(b"--setenv\x00")
                            buf.extend(k.encode("utf-8", "surrogateescape"))
                            buf.append(0)
                            buf.extend(v.encode("utf-8", "surrogateescape"))
                            buf.append(0)
                    os.write(args_fd, bytes(buf))
                    os.lseek(args_fd, 0, os.SEEK_SET)
                    os.set_inheritable(args_fd, True)
                    sep_idx = cmd.index("--") if "--" in cmd else len(cmd)
                    exec_cmd = cmd[:sep_idx] + ["--args", str(args_fd)] + cmd[sep_idx:]
                    bwrap_host_env = dict(safe_host_env)
                    if "BOTHY_LEASE_TAG" in child_env:
                        bwrap_host_env["BOTHY_LEASE_TAG"] = child_env["BOTHY_LEASE_TAG"]
                    os.execvpe(exec_cmd[0], exec_cmd, bwrap_host_env)
                elif env_path:
                    os.execvpe(cmd[0], cmd, child_env)
                else:
                    os.execvp(cmd[0], cmd)
            except OSError:
                os._exit(127)
        dn = os.open(os.devnull, os.O_RDWR)
        os.dup2(dn, 0)
        os.dup2(dn, 1)
        os.dup2(dn, 2)
        if dn > 2:
            os.close(dn)
        exit_code = 0
        kill_deadline = None
        while True:
            if terminated[0]:
                if unrecoverable_eperm[0]:
                    # Actual SIGTERM/SIGKILL delivery returned EPERM/non-ESRCH: stop spinning and wait passively
                    # (while keeping lock_fd held so the lease never falsely clears for a live unkillable worker, P1).
                    pass
                else:
                    now = time.monotonic()
                    if kill_deadline is None:
                        kill_deadline = now + 0.15
                    sig = signal.SIGKILL if now >= kill_deadline else signal.SIGTERM
                    signal_verified_descendants(os.getpid(), sig)
                    if now >= kill_deadline:
                        kill_deadline = now + 0.05
            try:
                pid, status = os.waitpid(-1, os.WNOHANG if (terminated[0] and not unrecoverable_eperm[0]) else 0)
                if pid == 0:
                    time.sleep(0.02)
                    continue
                if pid == child_pid:
                    exit_code = os.WEXITSTATUS(status) if os.WIFEXITED(status) else (128 + os.WTERMSIG(status) if os.WIFSIGNALED(status) else 1)
                    if not terminated[0]:
                        terminated[0] = True
                        signal_verified_descendants(os.getpid(), signal.SIGTERM)
            except InterruptedError:
                continue
            except ChildProcessError:
                break
        os._exit(exit_code)
    """.trimIndent()

    private val flockNoForkBin: String? by lazy {
        if (Platform.isWindows()) return@lazy null
        val candidate = listOf("/usr/bin/flock", "/bin/flock").firstOrNull { Files.isExecutable(Path.of(it)) }
            ?: return@lazy null
        val supported = runCatching {
            val p = ProcessBuilder(candidate, "--help").redirectErrorStream(true).start()
            val out = p.inputStream.readBytes().toString(StandardCharsets.UTF_8)
            p.waitFor(2, TimeUnit.SECONDS)
            "--no-fork" in out
        }.getOrDefault(false)
        if (supported) candidate else null
    }

    private val python3Bin: String? by lazy {
        if (Platform.isWindows()) return@lazy null
        listOf("/usr/bin/python3", "/usr/local/bin/python3", "/bin/python3")
            .firstOrNull { candidate ->
                Files.isExecutable(Path.of(candidate)) && runCatching {
                    val p = ProcessBuilder(candidate, "-I", "-S", "-c", "import sys; sys.exit(0 if '' not in sys.path else 1)")
                        .redirectErrorStream(true).start()
                    p.waitFor(2, TimeUnit.SECONDS) && p.exitValue() == 0
                }.getOrDefault(false)
            }
    }

    internal val linuxSubreaperSupported: Boolean by lazy {
        if (!Platform.isLinux()) return@lazy false
        val py = python3Bin ?: return@lazy false
        runCatching {
            // Require ALL THREE kernel primitives including REAL non-zero signal delivery (SIGKILL) to a forked child
            // via pidfd_send_signal(424), so seccomp/LSM policies allowing signal 0 but denying SIGTERM/SIGKILL fail
            // containment discovery honestly upfront (P1).
            val probe = """
                import ctypes, os, signal, sys, time
                libc = ctypes.CDLL(None, use_errno=True)
                libc.prctl.argtypes = [ctypes.c_int, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong]
                libc.prctl.restype = ctypes.c_int
                if libc.prctl(36, 1, 0, 0, 0) != 0:
                    sys.exit(1)
                cpid = os.fork()
                if cpid == 0:
                    time.sleep(5)
                    os._exit(0)
                fd = libc.syscall(ctypes.c_long(434), ctypes.c_int(cpid), ctypes.c_uint(0))
                if fd < 0:
                    try: os.kill(cpid, signal.SIGKILL)
                    except OSError: pass
                    os.waitpid(cpid, 0)
                    sys.exit(2)
                rc = libc.syscall(ctypes.c_long(424), ctypes.c_int(fd), ctypes.c_int(signal.SIGKILL), ctypes.c_void_p(0), ctypes.c_uint(0))
                os.close(fd)
                _, st = os.waitpid(cpid, 0)
                sys.exit(0 if (rc == 0 and os.WIFSIGNALED(st)) else 3)
            """.trimIndent()
            val p = ProcessBuilder(py, "-I", "-S", "-c", probe).redirectErrorStream(true).start()
            p.waitFor(2, TimeUnit.SECONDS) && p.exitValue() == 0
        }.getOrDefault(false)
    }

    private val prefix by lazy {
        when {
            Platform.isWindows() -> emptyList()
            Files.isExecutable(Path.of("/usr/bin/setsid")) -> listOf("/usr/bin/setsid", "--")
            Files.isExecutable(Path.of("/bin/setsid")) -> listOf("/bin/setsid", "--")
            else -> listOf("/usr/bin/python3", "-I", "-S", "-c", "import os,sys; os.setsid(); os.execvp(sys.argv[1],sys.argv[1:])")
        }
    }

    private var shuttingDown = false

    @Synchronized fun start(builder: ProcessBuilder): Process = startWithLeaseHold(builder, holdFile = null, leaseTag = null)

    @Synchronized fun startWithLeaseHold(
        builder: ProcessBuilder,
        holdFile: Path?,
        leaseTag: String?,
    ): Process = startManaged(builder, holdFile, leaseTag, useSubreaper = true).process

    /**
     * Starts a process with fail-closed OS-level tree ownership and reports whether OS kernel subtree containment
     * ([ManagedSpawnResult.kernelContained]) is genuinely guaranteed (atomic Windows Job Object or Linux
     * `PR_SET_CHILD_SUBREAPER` in isolated Python `-I -S` mode). Platforms/fallbacks without kernel subtree
     * containment return `kernelContained = false` so callers never falsely certify `terminationVerified = true`.
     */
    /** Pure pre-spawn check of whether isolated `python3` (`-I -S`) is available for safe bwrap environment injection. */
    fun hasIsolatedPython3(): Boolean = python3Bin != null

    /** Pure pre-spawn check of whether OS kernel subtree containment will be enforced for [useSubreaper]. */
    fun willBeKernelContained(useSubreaper: Boolean = true): Boolean =
        Platform.isWindows() || (Platform.isLinux() && useSubreaper && linuxSubreaperSupported && python3Bin != null)

    @Synchronized fun startManaged(
        builder: ProcessBuilder,
        holdFile: Path?,
        leaseTag: String?,
        useSubreaper: Boolean = true,
        bwrapSandbox: Boolean = false,
    ): ManagedSpawnResult {
        check(!shuttingDown) { "JVM is stopping." }
        builder.environment().remove(REGISTRY)
        if (!leaseTag.isNullOrBlank()) {
            builder.environment()[LEASE_TAG_ENV] = leaseTag
        }
        if (Platform.isWindows()) {
            // Atomic Win32 launch: CREATE_SUSPENDED -> AssignProcessToJobObject -> IsProcessInJob -> ResumeThread.
            // Zero child instructions execute before verified Job Object containment (P0).
            val proc = WindowsJobProcessLauncher.startAtomic(
                builder = builder,
                onJobAssigned = { pid, job -> windowsJobs[pid] = job },
                onJobRevoked = { pid -> windowsJobs.remove(pid) },
            )
            return ManagedSpawnResult(proc, kernelContained = true)
        }
        val baseCmd = builder.command().toList()
        val pyBin = python3Bin
        if (bwrapSandbox && pyBin == null) {
            throw java.io.IOException(
                "Bubblewrap sandbox requires isolated python3 (-I -S) for secure environment injection; refusing unsandboxed fallback.",
            )
        }
        val useLinuxSubreaperNow = Platform.isLinux() && useSubreaper && linuxSubreaperSupported && pyBin != null
        var envFile: Path? = null
        val wrapped = if (useLinuxSubreaperNow) {
            // Strictly isolate the unsandboxed Python supervisor's OWN process environment from all tool-supplied
            // variables (LD_PRELOAD, LD_LIBRARY_PATH, GCONV_PATH, etc.) by passing child_env via a private 0600 file (P0).
            val childEnv = LinkedHashMap(builder.environment())
            builder.environment().clear()
            builder.environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            builder.environment()["LANG"] = "C.UTF-8"
            builder.environment()["LC_ALL"] = "C.UTF-8"
            envFile = writePrivateEnvFile(childEnv)
            listOf(
                checkNotNull(pyBin),
                "-I",
                "-S",
                "-c",
                linuxSubreaperScript,
                holdFile?.toAbsolutePath()?.toString().orEmpty(),
                envFile.toAbsolutePath().toString(),
                if (bwrapSandbox) "1" else "0",
            ) + baseCmd
        } else if (bwrapSandbox && pyBin != null) {
            // Even when Linux subreaper is disabled, keep bwrap/supervisor host env clean and secrets out of argv via --args <fd> (P0/P1).
            val childEnv = LinkedHashMap(builder.environment())
            builder.environment().clear()
            builder.environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            builder.environment()["LANG"] = "C.UTF-8"
            builder.environment()["LC_ALL"] = "C.UTF-8"
            envFile = writePrivateEnvFile(childEnv)
            val bwrapFallbackScript = """
                import fcntl, os, sys, tempfile
                hold_path, env_path, cmd = sys.argv[1], sys.argv[2], sys.argv[3:]
                if hold_path:
                    fd = os.open(hold_path, os.O_RDWR)
                    fcntl.flock(fd, fcntl.LOCK_EX)
                    os.set_inheritable(fd, True)
                os.setsid()
                child_env = {}
                try:
                    with open(env_path, "rb") as ef:
                        raw = ef.read()
                finally:
                    try: os.unlink(env_path)
                    except OSError: pass
                for entry in raw.split(b"\x00"):
                    if b"=" in entry:
                        k, v = entry.split(b"=", 1)
                        child_env[k.decode("utf-8", "surrogateescape")] = v.decode("utf-8", "surrogateescape")
                args_fd, args_tmp = tempfile.mkstemp(prefix="bothy-bwrap-args-")
                try: os.unlink(args_tmp)
                except OSError: pass
                buf = bytearray(b"--clearenv\x00")
                for k, v in child_env.items():
                    if k and "=" not in k and "\x00" not in k and "\x00" not in v:
                        buf.extend(b"--setenv\x00" + k.encode("utf-8", "surrogateescape") + b"\x00" + v.encode("utf-8", "surrogateescape") + b"\x00")
                os.write(args_fd, bytes(buf))
                os.lseek(args_fd, 0, os.SEEK_SET)
                os.set_inheritable(args_fd, True)
                sep_idx = cmd.index("--") if "--" in cmd else len(cmd)
                exec_cmd = cmd[:sep_idx] + ["--args", str(args_fd)] + cmd[sep_idx:]
                host_env = {"PATH": "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", "LANG": "C.UTF-8", "LC_ALL": "C.UTF-8"}
                if "BOTHY_LEASE_TAG" in child_env:
                    host_env["BOTHY_LEASE_TAG"] = child_env["BOTHY_LEASE_TAG"]
                os.execvpe(exec_cmd[0], exec_cmd, host_env)
            """.trimIndent()
            listOf(pyBin, "-I", "-S", "-c", bwrapFallbackScript, holdFile?.toAbsolutePath()?.toString().orEmpty(), envFile.toAbsolutePath().toString()) + baseCmd
        } else if (holdFile != null && flockNoForkBin != null) {
            listOf(checkNotNull(flockNoForkBin), "-x", "-F", holdFile.toAbsolutePath().toString()) + prefix + baseCmd
        } else if (holdFile != null && pyBin != null) {
            listOf(
                pyBin,
                "-I",
                "-S",
                "-c",
                "import fcntl,os,sys; fd=os.open(sys.argv[1],os.O_RDWR); fcntl.flock(fd,fcntl.LOCK_EX); os.set_inheritable(fd,True); os.setsid(); os.execvp(sys.argv[2],sys.argv[2:])",
                holdFile.toAbsolutePath().toString(),
            ) + baseCmd
        } else {
            prefix + baseCmd
        }
        builder.command(wrapped)
        val child = try {
            builder.start()
        } catch (t: Throwable) {
            envFile?.let { runCatching { Files.deleteIfExists(it) } }
            throw t
        }
        try {
            register(child.pid())
            return ManagedSpawnResult(child, kernelContained = useLinuxSubreaperNow)
        } catch (failure: Throwable) {
            // Never let a cleanup exception obscure PostSpawnRegistrationException and falsely report NOT_COMMITTED (P1).
            val verifiedDead = runCatching {
                killTree(child, holdFile = holdFile, leaseTag = leaseTag)
            }.getOrDefault(false) && useLinuxSubreaperNow
            throw PostSpawnRegistrationException(
                message = "Post-spawn process registration failed: ${failure.message ?: failure::class.simpleName}",
                process = child,
                terminationVerified = verifiedDead,
                cause = failure,
            )
        }
    }

    private fun writePrivateEnvFile(env: Map<String, String>): Path {
        val dir = Path.of(System.getProperty("java.io.tmpdir", "/tmp"))
        val file = Files.createTempFile(dir, "bothy-env-", ".bin")
        try {
            runCatching {
                Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
            }
            val out = java.io.ByteArrayOutputStream()
            for ((k, v) in env) {
                if (k.isBlank() || '=' in k || '\u0000' in k || '\u0000' in v) continue
                out.write(k.toByteArray(StandardCharsets.UTF_8))
                out.write('='.code)
                out.write(v.toByteArray(StandardCharsets.UTF_8))
                out.write(0)
            }
            Files.write(file, out.toByteArray())
            return file
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(file) }
            throw t
        }
    }

    private const val REGISTRY = "BOTHY_CHILD_PGIDS_FILE"
    const val LEASE_TAG_ENV = "BOTHY_LEASE_TAG"

    // Each append is one O_APPEND write. A negative entry retires a verified-dead group.
    @Synchronized private fun register(pgid: Long) {
        if (Platform.isWindows()) return
        val file = System.getenv(REGISTRY)?.let(Path::of) ?: return
        val uid = libc.geteuid()
        for (path in listOf(file, file.parent)) {
            val attrs = Files.readAttributes(path, "unix:uid,mode", NOFOLLOW_LINKS)
            check(attrs["uid"] == uid && (attrs["mode"] as Int and 63) == 0) { "Unsafe PGID registry." }
        }
        check(Files.isRegularFile(file, NOFOLLOW_LINKS))
        FileChannel.open(file, APPEND, NOFOLLOW_LINKS).use {
            val record = ByteBuffer.wrap("$pgid\n".toByteArray())
            it.write(record)
            check(!record.hasRemaining()) { "Incomplete PGID registry entry." }
        }
    }

    fun onShutdown(stop: () -> Unit): AutoCloseable {
        val hook = Thread({
            // Wait for any admitted spawn to publish its group before shutdown can complete.
            synchronized(this) { shuttingDown = true }
            stop()
        }, "bothy-child-shutdown")
        val runtime = Runtime.getRuntime()
        runtime.addShutdownHook(hook)
        return AutoCloseable {
            try {
                runtime.removeShutdownHook(hook)
            } catch (_: IllegalStateException) {
                // Shutdown is already in progress.
            }
        }
    }

    fun isAlive(
        process: Process,
        holdFile: Path? = null,
        leaseTag: String? = null,
        expectedStartInstantMillis: Long = -1L,
    ): Boolean {
        if (process.isAlive) return true
        val pid = process.pid()
        val recycled = isPidRecycled(pid, expectedStartInstantMillis)
        val groupOrJobAlive = if (Platform.isWindows()) {
            isWindowsJobAlive(pid) || (!recycled && ProcessHandle.of(pid).map { h ->
                h.isAlive || h.descendants().use { s -> s.anyMatch { it.isAlive } }
            }.orElse(false))
        } else {
            !recycled && signalGroupPid(pid, 0)
        }
        if (groupOrJobAlive) return true
        if (holdFile != null && isFlockHeld(holdFile)) return true
        if (!leaseTag.isNullOrBlank() && isLinuxEnvTagAlive(leaseTag)) return true
        return false
    }

    /**
     * Strict PID-recycling check once [process] is no longer alive:
     * - If `ProcessHandle.of(pid)` is ABSENT (no process currently holds [pid]), returns `false` (no unrelated process
     *   exists at [pid]; only orphaned PGID members can remain).
     * - If `ProcessHandle.of(pid)` IS PRESENT, requires an exact start-instant match (`<= 50ms`) against a valid
     *   [expectedStartInstantMillis] > 0; missing start instants or mismatches fail safe (`true`, recycled) so
     *   signals NEVER target an unrelated reused PID (P0).
     */
    private fun isPidRecycled(pid: Long, expectedStartInstantMillis: Long): Boolean {
        if (pid <= 0L) return true
        val handleOpt = ProcessHandle.of(pid)
        if (!handleOpt.isPresent) return false
        if (expectedStartInstantMillis <= 0L) return true
        val actualStart = handleOpt.get().info().startInstant().map { it.toEpochMilli() }.orElse(-1L)
        return actualStart <= 0L || kotlin.math.abs(actualStart - expectedStartInstantMillis) > 50L
    }

    /** True if any process in the OS process group [pgid] (created via setsid) is still alive. */
    fun isProcessGroupAlive(pgid: Long): Boolean {
        if (pgid <= 0L) return false
        if (Platform.isWindows()) {
            if (isWindowsJobAlive(pgid)) return true
            return ProcessHandle.of(pgid).map { h ->
                h.isAlive || h.descendants().use { s -> s.anyMatch { it.isAlive } }
            }.orElse(false)
        }
        return libc.kill(-Math.toIntExact(pgid), 0) == 0 || Native.getLastError() != 3 // ESRCH
    }

    /**
     * Probes whether any process (including `setsid()`-detached grandchildren after parent JVM/shell exit)
     * still holds an inherited kernel `flock(2)` on [holdFile]. Fails closed (`true`) on indeterminate errors.
     */
    fun isFlockHeld(holdFile: Path): Boolean {
        if (Platform.isWindows()) return false
        val attrs = try {
            Files.readAttributes(holdFile, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return false
        } catch (_: Exception) {
            return true
        }
        if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.isOther) return true
        val oRdWr = 2
        val oNoFollow = when {
            Platform.isMac() -> 0x0100
            Platform.isARM() -> 0x8000
            else -> 0x20000
        }
        val oCloExec = if (Platform.isMac()) 0x1000000 else 0x80000
        // O_RDWR | O_NOFOLLOW | O_CLOEXEC (no O_TRUNC, zero writes): Linux NFS requires write access for exclusive flock(2).
        val fd = libc.open(holdFile.toAbsolutePath().toString(), oRdWr or oNoFollow or oCloExec)
        if (fd < 0) {
            val err = Native.getLastError()
            return err != 2 // ENOENT -> absent; any other error fails closed as held
        }
        return try {
            val rc = libc.flock(fd, 2 or 4) // LOCK_EX | LOCK_NB
            if (rc == 0) {
                libc.flock(fd, 8) // LOCK_UN
                false
            } else {
                true
            }
        } finally {
            libc.close(fd)
        }
    }

    /**
     * On Linux, scans same-user `/proc/<pid>/environ` for `BOTHY_LEASE_TAG=<leaseTag>` to detect detached
     * descendants that escaped PGID AND closed inherited file descriptors.
     */
    fun isLinuxEnvTagAlive(leaseTag: String): Boolean = findLinuxEnvTagPids(leaseTag) != emptyList<Long>()

    private fun findLinuxEnvTagPids(leaseTag: String): List<Long> {
        if (!Platform.isLinux() || leaseTag.isBlank()) return emptyList()
        val procRoot = Path.of("/proc")
        if (!Files.isDirectory(procRoot)) return emptyList()
        val selfPid = ProcessHandle.current().pid().toString()
        val needle = "$LEASE_TAG_ENV=$leaseTag".toByteArray(StandardCharsets.UTF_8)
        val matched = mutableListOf<Long>()
        return try {
            Files.newDirectoryStream(procRoot).use { stream ->
                for (entry in stream) {
                    val name = entry.fileName?.toString() ?: continue
                    if (name == selfPid || !name.all { it in '0'..'9' }) continue
                    val envFile = entry.resolve("environ")
                    val bytes = runCatching { Files.readAllBytes(envFile) }.getOrNull() ?: continue
                    if (containsEnvEntry(bytes, needle)) {
                        name.toLongOrNull()?.let { matched += it }
                    }
                }
            }
            matched
        } catch (_: Exception) {
            listOf(-1L) // fail closed if /proc scan itself failed unexpectedly
        }
    }

    private fun containsEnvEntry(environBytes: ByteArray, needle: ByteArray): Boolean {
        var start = 0
        while (start < environBytes.size) {
            var end = start
            while (end < environBytes.size && environBytes[end] != 0.toByte()) end++
            if (end - start == needle.size) {
                var match = true
                for (i in needle.indices) {
                    if (environBytes[start + i] != needle[i]) {
                        match = false
                        break
                    }
                }
                if (match) return true
            }
            start = end + 1
        }
        return false
    }

    private fun isWindowsJobAlive(pid: Long): Boolean {
        if (!Platform.isWindows()) return false
        val job = windowsJobs[pid] ?: return false
        return WindowsJobProcessLauncher.isJobAlive(job)
    }

    private fun closeWindowsJobIfDead(pid: Long) {
        if (!Platform.isWindows()) return
        val job = windowsJobs.remove(pid) ?: return
        WindowsJobProcessLauncher.closeHandle(job)
    }

    private fun taskkill(pid: Long) {
        runCatching {
            val taskkill = Path.of(System.getenv("SystemRoot"), "System32", "taskkill.exe")
            val proc = ProcessBuilder(taskkill.toString(), "/PID", pid.toString(), "/T", "/F")
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            if (!proc.waitFor(2, TimeUnit.SECONDS)) proc.destroyForcibly()
        }
    }

    fun killTree(
        process: Process,
        graceMillis: Long = 400,
        holdFile: Path? = null,
        leaseTag: String? = null,
        expectedStartInstantMillis: Long = -1L,
    ): Boolean {
        val stopped = terminate(process, graceMillis, holdFile, leaseTag, expectedStartInstantMillis)
        if (stopped) {
            if (Platform.isWindows()) closeWindowsJobIfDead(process.pid())
            else runCatching { register(-process.pid()) }
        }
        return stopped
    }

    private fun terminate(
        process: Process,
        graceMillis: Long,
        holdFile: Path?,
        leaseTag: String?,
        expectedStartInstantMillis: Long = -1L,
    ): Boolean {
        val rootPid = process.pid()
        val effectiveExpectedStartMs = if (expectedStartInstantMillis > 0L) {
            expectedStartInstantMillis
        } else if (process.isAlive) {
            runCatching { process.toHandle().info().startInstant().map { it.toEpochMilli() }.orElse(-1L) }.getOrDefault(-1L)
        } else {
            -1L
        }
        fun isRecycledNow(): Boolean = !process.isAlive && isPidRecycled(rootPid, effectiveExpectedStartMs)
        fun liveRootHandle(): ProcessHandle? = if (isRecycledNow()) null else ProcessHandle.of(rootPid).orElse(null)
        fun liveDescendants(handle: ProcessHandle?): List<ProcessHandle> =
            handle?.let { runCatching { it.descendants().use { s -> s.toList() } }.getOrDefault(emptyList()) }
                ?: emptyList()
        val pinnedRootPidfd = if (Platform.isLinux() && rootPid > 0L) {
            openVerifiedPidfd(rootPid) { process.isAlive || !isPidRecycled(rootPid, effectiveExpectedStartMs) }
        } else -1
        try {
            if (Platform.isWindows()) {
                windowsJobs[rootPid]?.let(WindowsJobProcessLauncher::terminateJob)
                if (process.isAlive) taskkill(rootPid)
            }
            fun gone(): Boolean {
                if (process.isAlive) return false
                if (!isRecycledNow()) {
                    val handle = liveRootHandle()
                    if (handle?.isAlive == true || liveDescendants(handle).any { it.isAlive }) return false
                    if (!Platform.isWindows() && !isRecycledNow() && signalGroupPid(rootPid, 0)) return false
                }
                if (Platform.isWindows() && isWindowsJobAlive(rootPid)) return false
                if (holdFile != null && isFlockHeld(holdFile)) return false
                if (!leaseTag.isNullOrBlank() && isLinuxEnvTagAlive(leaseTag)) return false
                return true
            }
            if (gone()) return true
            // Signal the subreaper/session group (and any tagged Linux descendants) with SIGTERM first,
            // dynamically re-verifying PID identity and pinning kernel pidfds on Linux so a recycled PID
            // is NEVER targeted (P0/P1).
            if (pinnedRootPidfd >= 0) {
                sendPidfdSignal(pinnedRootPidfd, 15)
            }
            if (!isRecycledNow()) {
                val handle = liveRootHandle()
                val descendants = liveDescendants(handle)
                if (!isRecycledNow()) {
                    val pgidSafe = process.isAlive || !ProcessHandle.of(rootPid).isPresent
                    if ((!pgidSafe || !signalGroupPid(rootPid, 15)) && process.isAlive) process.destroy()
                    descendants.forEach { if (it.isAlive) it.destroy() }
                }
            }
            signalTaggedLinuxProcesses(leaseTag, 15)
            if (waitUntil(graceMillis, ::gone)) return true
            // Re-check PID identity AFTER graceMillis before sending SIGKILL or traversing /proc/<rootPid> (P0/P1).
            if (!isRecycledNow()) {
                val handle = liveRootHandle()
                val descendants = liveDescendants(handle)
                if (!isRecycledNow()) {
                    signalLinuxProcSubtree(rootPid, effectiveExpectedStartMs, process, 9)
                    if (pinnedRootPidfd >= 0) {
                        sendPidfdSignal(pinnedRootPidfd, 9)
                    }
                    val pgidSafe = process.isAlive || !ProcessHandle.of(rootPid).isPresent
                    if (pgidSafe) signalGroupPid(rootPid, 9)
                    descendants.forEach { if (it.isAlive) it.destroyForcibly() }
                    if (process.isAlive) process.destroyForcibly()
                }
            }
            signalTaggedLinuxProcesses(leaseTag, 9)
            if (Platform.isWindows()) {
                windowsJobs[rootPid]?.let(WindowsJobProcessLauncher::terminateJob)
            }
            return waitUntil(500, ::gone)
        } finally {
            if (pinnedRootPidfd >= 0) runCatching { libc.close(pinnedRootPidfd) }
        }
    }

    internal fun openVerifiedPidfd(pid: Long, verifyAfterOpen: () -> Boolean): Int {
        if (!Platform.isLinux() || pid <= 0L) return -1
        val pidInt = runCatching { Math.toIntExact(pid) }.getOrNull() ?: return -1
        val rawFd = runCatching {
            linuxSyscalls.syscall(NativeLong(SYS_PIDFD_OPEN), pidInt, 0).toLong()
        }.getOrDefault(-1L)
        if (rawFd < 0L || rawFd > Int.MAX_VALUE.toLong()) return -1
        val fd = rawFd.toInt()
        if (!runCatching { verifyAfterOpen() }.getOrDefault(false)) {
            runCatching { libc.close(fd) }
            return -2 // verified mismatch after pinning pidfd -> refuse signaling!
        }
        return fd
    }

    internal fun sendPidfdSignal(pidfd: Int, signal: Int): Boolean {
        if (!Platform.isLinux() || pidfd < 0) return false
        return runCatching {
            linuxSyscalls.syscall(NativeLong(SYS_PIDFD_SEND_SIGNAL), pidfd, signal, Pointer.NULL, 0).toLong() == 0L
        }.getOrDefault(false)
    }

    internal fun closeFd(fd: Int) {
        if (!Platform.isWindows() && fd >= 0) runCatching { libc.close(fd) }
    }

    private fun readLinuxProcPpid(pid: Long): Long? {
        val raw = runCatching { Files.readString(Path.of("/proc/$pid/stat"), StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val rparen = raw.lastIndexOf(')')
        if (rparen < 0 || rparen + 2 >= raw.length) return null
        val fields = raw.substring(rparen + 2).trim().split(Regex("\\s+"))
        return fields.getOrNull(1)?.toLongOrNull()
    }

    private fun procHasEnvTag(pid: Long, needle: ByteArray): Boolean {
        val bytes = runCatching { Files.readAllBytes(Path.of("/proc/$pid/environ")) }.getOrNull() ?: return false
        return containsEnvEntry(bytes, needle)
    }

    /**
     * Identity-verified Linux `/proc` subtree termination using kernel `pidfd_open` + post-open `ppid` verification +
     * `pidfd_send_signal` (falling back to start-time-verified `ProcessHandle` on kernels without pidfd) so recycled
     * descendant PIDs can NEVER receive termination signals (P1).
     */
    private fun signalLinuxProcSubtree(rootPid: Long, rootStartMs: Long, rootProcess: Process, signal: Int) {
        if (!Platform.isLinux() || rootPid <= 0L) return
        val rootFd = openVerifiedPidfd(rootPid) { rootProcess.isAlive || !isPidRecycled(rootPid, rootStartMs) }
        if (rootFd == -2) return // root PID already recycled
        val usePidfd = rootFd >= 0
        if (!usePidfd && Native.getLastError() != ERRNO_ENOSYS) {
            // pidfd IS supported on this kernel, so rootFd == -1 means rootPid already exited/ESRCH or was denied;
            // NEVER fall back to unpinned numeric /proc traversal when pidfd is available (P1).
            return
        }
        val rootFallbackHandle = if (!usePidfd) {
            if (!rootProcess.isAlive && isPidRecycled(rootPid, rootStartMs)) return
            ProcessHandle.of(rootPid).orElse(null) ?: return
        } else null
        val pinnedDescendants = ArrayList<Pair<Long, Int>>()
        val fallbackHandles = ArrayList<ProcessHandle>()
        try {
            val seen = LinkedHashSet<Long>()
            val pidfdStack = ArrayDeque<Pair<Long, Int>>()
            val handleStack = ArrayDeque<ProcessHandle>()
            if (usePidfd) pidfdStack.addLast(rootPid to rootFd) else handleStack.addLast(checkNotNull(rootFallbackHandle))
            while (if (usePidfd) pidfdStack.isNotEmpty() else handleStack.isNotEmpty()) {
                val p: Long
                val pFd: Int
                val pHandle: ProcessHandle?
                if (usePidfd) {
                    val pair = pidfdStack.removeLast()
                    p = pair.first
                    pFd = pair.second
                    pHandle = null
                    if (!sendPidfdSignal(pFd, 0)) continue
                } else {
                    pHandle = handleStack.removeLast()
                    p = pHandle.pid()
                    pFd = -1
                    if (!pHandle.isAlive) continue
                }
                val taskDir = Path.of("/proc/$p/task")
                if (!Files.isDirectory(taskDir)) continue
                runCatching {
                    Files.newDirectoryStream(taskDir).use { stream ->
                        for (tid in stream) {
                            val childrenFile = tid.resolve("children")
                            val text = runCatching { Files.readString(childrenFile) }.getOrNull() ?: continue
                            for (tok in text.trim().split(Regex("\\s+"))) {
                                val cp = tok.toLongOrNull() ?: continue
                                if (cp == rootPid || !seen.add(cp)) continue
                                if (usePidfd) {
                                    val cpFd = openVerifiedPidfd(cp) {
                                        readLinuxProcPpid(cp) == p && sendPidfdSignal(pFd, 0)
                                    }
                                    if (cpFd >= 0 && sendPidfdSignal(cpFd, 0)) {
                                        pinnedDescendants += cp to cpFd
                                        pidfdStack.addLast(cp to cpFd)
                                    } else if (cpFd >= 0) {
                                        runCatching { libc.close(cpFd) }
                                    }
                                } else {
                                    // ENOSYS (< Linux 5.3): validate parent identity via ProcessHandle equality (pid + startTime) AND liveness (P1).
                                    val handle = ProcessHandle.of(cp).orElse(null) ?: continue
                                    val parentOpt = handle.parent()
                                    if (parentOpt.isPresent && parentOpt.get() == pHandle && pHandle.isAlive && handle.isAlive) {
                                        fallbackHandles += handle
                                        handleStack.addLast(handle)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            for ((_, fd) in pinnedDescendants.asReversed()) {
                sendPidfdSignal(fd, signal)
            }
            for (h in fallbackHandles.asReversed()) {
                if (h.isAlive) {
                    if (signal == 9) h.destroyForcibly() else h.destroy()
                }
            }
        } finally {
            for ((_, fd) in pinnedDescendants) {
                runCatching { libc.close(fd) }
            }
            if (rootFd >= 0) runCatching { libc.close(rootFd) }
        }
    }

    /**
     * Identity-verified termination of Linux processes tagged with `BOTHY_LEASE_TAG`: opens a kernel `pidfd`,
     * re-verifies `/proc/<pid>/environ` AFTER pinning the `pidfd`, and signals exclusively via `pidfd_send_signal`
     * (never bare numeric `kill(pid)` or `kill(-pid)`, preventing recycled-PID signaling, P1).
     */
    private fun signalTaggedLinuxProcesses(leaseTag: String?, signal: Int) {
        if (!Platform.isLinux() || leaseTag.isNullOrBlank()) return
        val needle = "$LEASE_TAG_ENV=$leaseTag".toByteArray(StandardCharsets.UTF_8)
        for (pid in findLinuxEnvTagPids(leaseTag)) {
            if (pid <= 0L) continue
            val fd = openVerifiedPidfd(pid) { procHasEnvTag(pid, needle) }
            if (fd >= 0) {
                try {
                    sendPidfdSignal(fd, signal)
                } finally {
                    runCatching { libc.close(fd) }
                }
            } else if (fd == -1 && Native.getLastError() == ERRNO_ENOSYS) {
                val handle = ProcessHandle.of(pid).orElse(null) ?: continue
                if (procHasEnvTag(pid, needle) && handle.isAlive) {
                    if (signal == 9) handle.destroyForcibly() else handle.destroy()
                }
            }
        }
    }

    private fun signalGroupPid(pid: Long, signal: Int): Boolean {
        if (Platform.isWindows() || pid <= 0L) return false
        return libc.kill(-Math.toIntExact(pid), signal) == 0 || Native.getLastError() != 3 // ESRCH
    }

    private fun waitUntil(millis: Long, condition: () -> Boolean): Boolean {
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        while (!condition() && System.nanoTime() < until) {
            try {
                Thread.sleep(10)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return condition()
    }
}
