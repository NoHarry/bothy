package cc.noharry.bothy.desktop.tools.fs

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Platform
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * macOS POSIX descriptor-pinned atomic rename helper using `openat(O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)`
 * and `renameatx_np(RENAME_SWAP | RENAME_EXCL)` when macOS JDK lacks `SecureDirectoryStream`.
 */
internal object MacPosixFs {
    private const val AT_FDCWD = -2
    private const val MAC_DIR_FLAGS = 0x100000 or 0x100 or 0x1000000
    private const val RENAME_SWAP = 2
    private const val RENAME_EXCL = 4
    private const val F_GETPATH = 50
    private const val MAXPATHLEN = 1024

    private interface MacLibC : Library {
        fun openat(dir: Int, path: String, flags: Int, vararg mode: Any?): Int
        fun fcntl(fd: Int, cmd: Int, vararg args: Any?): Int
        fun renameatx_np(old: Int, src: String, new: Int, dst: String, flags: Int): Int
        fun close(fd: Int): Int
    }

    private val libc by lazy { Native.load("c", MacLibC::class.java) }

    fun tryAtomicMove(
        canonicalRoot: Path,
        rootFileKey: Any,
        source: Path,
        destination: Path,
        replace: Boolean,
        expectedKey: Any,
        destinationKey: Any?,
        forcePortableMode: Boolean,
        hasTestHooks: Boolean,
        verifyIdentity: (Path, Any, String) -> Unit,
    ): Boolean {
        if (!isEligible(forcePortableMode, hasTestHooks)) return false
        verifyIdentity(source, expectedKey, "Patch conflict: move source changed.")
        if (replace) verifyIdentity(destination, checkNotNull(destinationKey), "Patch conflict: replacement destination changed.")
        renameAtomic(canonicalRoot, rootFileKey, source, destination, replace)
        return true
    }

    fun isEligible(forcePortableMode: Boolean, hasTestHooks: Boolean): Boolean =
        Platform.isMac() && !forcePortableMode && !hasTestHooks

    fun renameAtomic(
        canonicalRoot: Path,
        rootFileKey: Any,
        source: Path,
        destination: Path,
        replace: Boolean,
    ) {
        withPinnedParentFd(canonicalRoot, rootFileKey, source) { oldFd ->
            withPinnedParentFd(canonicalRoot, rootFileKey, destination) { newFd ->
                val flags = if (replace) RENAME_SWAP else RENAME_EXCL
                val rc = libc.renameatx_np(oldFd, source.fileName.toString(), newFd, destination.fileName.toString(), flags)
                if (rc != 0) throw IOException("Patch rename conflict: errno ${Native.getLastError()}")
            }
        }
    }

    private fun withPinnedParentFd(canonicalRoot: Path, rootFileKey: Any, target: Path, action: (Int) -> Unit) {
        var fd = libc.openat(AT_FDCWD, canonicalRoot.toString(), MAC_DIR_FLAGS)
        try {
            val pinnedPath = fdPath(fd)
            val currentRootKey = Files.readAttributes(canonicalRoot, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
            check(fd >= 0 && pinnedPath == canonicalRoot && currentRootKey == rootFileKey) { "Cannot pin workspace root." }
            for (part in canonicalRoot.relativize(target.parent)) {
                if (part.toString().isEmpty()) continue
                val next = libc.openat(fd, part.toString(), MAC_DIR_FLAGS)
                if (next < 0) throw IOException("Cannot open parent directory.")
                libc.close(fd)
                fd = next
            }
            action(fd)
        } finally {
            if (fd >= 0) libc.close(fd)
        }
    }

    private fun fdPath(fd: Int): Path? {
        if (fd < 0) return null
        val buf = ByteArray(MAXPATHLEN)
        if (libc.fcntl(fd, F_GETPATH, buf) != 0) return null
        val end = buf.indexOf(0.toByte()).let { if (it < 0) buf.size else it }
        return Path.of(String(buf, 0, end, StandardCharsets.UTF_8))
    }
}
