package cc.noharry.bothy.desktop.tools.worktree

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal data class GitCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

internal object GitWorktreeProcess {
    private const val DEFAULT_TIMEOUT_SECONDS = 60L
    private val INHERITED_GIT_REPO_ENV_VARS = listOf(
        "GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR",
        "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES", "GIT_PREFIX",
    )

    fun run(
        workingDir: Path,
        vararg args: String,
        timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
    ): GitCommandResult {
        val builder = ProcessBuilder(listOf("git") + args.toList())
        builder.directory(workingDir.toFile())
        INHERITED_GIT_REPO_ENV_VARS.forEach(builder.environment()::remove)
        builder.environment()["GIT_TERMINAL_PROMPT"] = "0"
        val process = startProcess(builder, args)
        runCatching { process.outputStream.close() }
        val stdoutBuf = ByteArrayOutputStream()
        val stderrBuf = ByteArrayOutputStream()
        val outThread = drainAsync(process.inputStream, stdoutBuf, "git-stdout")
        val errThread = drainAsync(process.errorStream, stderrBuf, "git-stderr")
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
            joinQuietly(outThread, errThread)
            throw WorktreeException(
                code = WorktreeErrorCodes.GIT_COMMAND_FAILED,
                message = "git ${args.joinToString(" ")} timed out after ${timeoutSeconds}s",
            )
        }
        joinQuietly(outThread, errThread)
        return GitCommandResult(
            exitCode = process.exitValue(),
            stdout = stdoutBuf.toString(StandardCharsets.UTF_8),
            stderr = stderrBuf.toString(StandardCharsets.UTF_8),
        )
    }

    fun runRequired(workingDir: Path, vararg args: String): String {
        val result = run(workingDir, *args)
        if (result.exitCode != 0) {
            val detail = result.stderr.trim().ifBlank { result.stdout.trim() }
            throw WorktreeException(
                code = WorktreeErrorCodes.GIT_COMMAND_FAILED,
                message = "git ${args.joinToString(" ")} failed (exit=${result.exitCode}): $detail",
            )
        }
        return result.stdout
    }

    private fun startProcess(builder: ProcessBuilder, args: Array<out String>): Process =
        try {
            builder.start()
        } catch (ex: Exception) {
            throw WorktreeException(
                code = WorktreeErrorCodes.GIT_COMMAND_FAILED,
                message = "Failed to launch git ${args.joinToString(" ")}: ${ex.message}",
                cause = ex,
            )
        }

    private fun drainAsync(stream: InputStream, target: ByteArrayOutputStream, name: String): Thread =
        Thread({
            runCatching {
                stream.use { input -> input.copyTo(target) }
            }
        }, name).apply {
            isDaemon = true
            start()
        }

    private fun joinQuietly(vararg threads: Thread) {
        threads.forEach { thread ->
            runCatching { thread.join(2_000L) }
        }
    }
}
