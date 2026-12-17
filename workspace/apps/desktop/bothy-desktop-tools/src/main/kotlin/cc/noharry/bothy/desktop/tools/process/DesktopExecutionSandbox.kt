package cc.noharry.bothy.desktop.tools.process

import cc.noharry.agent.spi.ExecutionSandbox
import cc.noharry.agent.spi.PreparedSandboxCommand
import cc.noharry.agent.spi.SandboxCapabilities
import cc.noharry.agent.spi.SandboxCommandSpec
import cc.noharry.agent.spi.SandboxMode
import cc.noharry.agent.spi.SandboxUnavailableException
import cc.noharry.bothy.desktop.process.ProcessTreeKiller
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Host OS execution sandbox for Bothy Desktop implementing the KMP [ExecutionSandbox] SPI.
 *
 * - On Linux with usable `bubblewrap` (`bwrap`), mounts the host filesystem read-only, isolates `/tmp`,
 *   binds only the workspace writable roots read-write, and optionally unshares networking.
 * - Self-probes `bwrap` once so unprivileged containers without user-namespace support report availability
 *   truthfully rather than breaking command execution.
 * - Enforces [SandboxMode.STRICT] fail-closed, [SandboxMode.AUTO] with explicit unsandboxed warning, and [SandboxMode.OFF].
 */
class DesktopExecutionSandbox(
    private val bwrapBinary: String? = findExecutableOnPath("bwrap"),
    private val probeOverride: (() -> SandboxCapabilities)? = null,
) : ExecutionSandbox {
    private val cachedCapabilities: SandboxCapabilities by lazy {
        probeOverride?.invoke() ?: probeHostCapabilities(bwrapBinary)
    }

    override fun capabilities(): SandboxCapabilities = cachedCapabilities

    override fun prepare(spec: SandboxCommandSpec, mode: SandboxMode): PreparedSandboxCommand {
        if (mode == SandboxMode.OFF) {
            return PreparedSandboxCommand(
                command = spec.command,
                workingDirectory = spec.workingDirectory,
                environment = spec.environment,
                sandboxed = false,
                backendName = "off",
            )
        }
        val caps = capabilities()
        if (!caps.available) {
            val reason = caps.reason ?: "OS sandbox backend '${caps.backendName}' is unavailable."
            if (mode == SandboxMode.STRICT) {
                throw SandboxUnavailableException("Strict OS sandbox requested but unavailable: $reason")
            }
            return PreparedSandboxCommand(
                command = spec.command,
                workingDirectory = spec.workingDirectory,
                environment = spec.environment,
                sandboxed = false,
                backendName = "unsandboxed",
                warning = "Running unsandboxed ($reason)",
            )
        }
        val bwrap = bwrapBinary ?: "bwrap"
        val args = buildList {
            add(bwrap)
            add("--die-with-parent")
            add("--ro-bind"); add("/"); add("/")
            add("--dev"); add("/dev")
            add("--proc"); add("/proc")
            add("--tmpfs"); add("/tmp")
            val roots = spec.writableRoots.ifEmpty { listOf(spec.workingDirectory) }.distinct()
            for (root in roots) {
                add("--bind"); add(root); add(root)
            }
            if (!spec.allowNetwork) add("--unshare-net")
            add("--chdir"); add(spec.workingDirectory)
            add("--")
            addAll(spec.command)
        }
        // Keep spec.environment out of bwrap argv (preventing /proc/<pid>/cmdline secret disclosure, P1);
        // ProcessTreeKiller injects it privately into bwrap via an unlinked 0600 --args FD using --clearenv/--setenv
        // so neither the host supervisor nor bwrap host environ ever sees tool/loader variables (P0).
        return PreparedSandboxCommand(
            command = args,
            workingDirectory = spec.workingDirectory,
            environment = spec.environment,
            sandboxed = true,
            backendName = caps.backendName,
        )
    }

    companion object {
        private fun findExecutableOnPath(name: String): String? {
            val pathEnv = System.getenv("PATH").orEmpty()
            for (dir in pathEnv.split(File.pathSeparatorChar)) {
                if (dir.isBlank()) continue
                val candidate = File(dir, name)
                if (candidate.isFile && candidate.canExecute()) return candidate.absolutePath
            }
            return null
        }

        private fun probeHostCapabilities(bwrapPath: String?): SandboxCapabilities {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            if ("linux" !in os) {
                return SandboxCapabilities(
                    available = false,
                    backendName = "none",
                    reason = "Native OS sandbox not yet enabled on $os (fallback to WorkspacePathGuard + env sanitization)",
                )
            }
            if (bwrapPath.isNullOrBlank()) {
                return SandboxCapabilities(
                    available = false,
                    backendName = "bwrap",
                    reason = "bubblewrap (bwrap) not found on PATH",
                )
            }
            if (!ProcessTreeKiller.hasIsolatedPython3()) {
                return SandboxCapabilities(
                    available = false,
                    backendName = "bwrap",
                    reason = "isolated python3 required for secure bwrap environment injection was not found",
                )
            }
            return try {
                val proc = ProcessBuilder(
                    bwrapPath,
                    "--die-with-parent",
                    "--ro-bind", "/", "/",
                    "--dev", "/dev",
                    "--proc", "/proc",
                    "--tmpfs", "/tmp",
                    "--",
                    "/bin/true",
                )
                    .redirectErrorStream(true)
                    .start()
                val finished = proc.waitFor(2, TimeUnit.SECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    SandboxCapabilities(false, "bwrap", reason = "bwrap self-probe timed out")
                } else if (proc.exitValue() == 0) {
                    SandboxCapabilities(
                        available = true,
                        backendName = "bwrap",
                        supportsFilesystemIsolation = true,
                        supportsNetworkIsolation = true,
                    )
                } else {
                    val out = proc.inputStream.bufferedReader().readText().trim().take(160)
                    SandboxCapabilities(false, "bwrap", reason = out.ifBlank { "bwrap exited ${proc.exitValue()} (user namespaces likely restricted)" })
                }
            } catch (e: Exception) {
                SandboxCapabilities(false, "bwrap", reason = e.message ?: "bwrap probe failed")
            }
        }
    }
}
