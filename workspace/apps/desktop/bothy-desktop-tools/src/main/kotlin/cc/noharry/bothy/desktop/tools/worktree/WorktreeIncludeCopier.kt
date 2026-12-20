package cc.noharry.bothy.desktop.tools.worktree

import java.nio.charset.StandardCharsets
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

internal object WorktreeIncludeCopier {
    private const val INCLUDE_FILE_NAME = ".worktreeinclude"
    private val WINDOWS_DRIVE_REGEX = Regex("^[A-Za-z]:.*")
    private val GLOB_CHARS = charArrayOf('*', '?', '[', '{')
    private val SECRET_EXTENSIONS = setOf("key", "pem", "p12", "pfx", "jks", "keystore", "kdbx")
    private val SECRET_EXACT_NAMES = setOf(".env", ".npmrc", ".netrc", ".pypirc", ".dockercfg")
    private val SECRET_PREFIXES = listOf(".env.", "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa")

    fun copyAllowed(primaryRoot: Path, checkoutRoot: Path): WorktreeIncludeReport {
        val canonicalPrimary = primaryRoot.toRealPath()
        val canonicalCheckout = checkoutRoot.toRealPath()
        val includeFile = canonicalPrimary.resolve(INCLUDE_FILE_NAME)
        if (!Files.isRegularFile(includeFile, LinkOption.NOFOLLOW_LINKS)) {
            return WorktreeIncludeReport()
        }
        val patterns = parsePatterns(includeFile)
        if (patterns.isEmpty()) return WorktreeIncludeReport()
        val copied = linkedSetOf<String>()
        val skipped = mutableListOf<SkippedIncludeEntry>()
        patterns.forEach { pattern ->
            processPattern(pattern, canonicalPrimary, canonicalCheckout, copied, skipped)
        }
        return WorktreeIncludeReport(copied = copied.toList(), skipped = skipped.toList())
    }

    private fun parsePatterns(includeFile: Path): List<String> =
        Files.readAllLines(includeFile, StandardCharsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }

    private fun processPattern(
        pattern: String,
        primaryRoot: Path,
        checkoutRoot: Path,
        copied: MutableSet<String>,
        skipped: MutableList<SkippedIncludeEntry>,
    ) {
        val normalized = pattern.replace('\\', '/').trimEnd('/')
        val validationError = validatePattern(normalized)
        if (validationError != null) {
            skipped += SkippedIncludeEntry(pattern, validationError)
            return
        }
        if (normalized.indexOfAny(GLOB_CHARS) >= 0) {
            copyGlobMatches(pattern, normalized, primaryRoot, checkoutRoot, copied, skipped)
        } else {
            copyExactEntry(pattern, normalized, primaryRoot, checkoutRoot, copied, skipped)
        }
    }

    private fun validatePattern(normalized: String): String? {
        if (normalized.isBlank()) return "blank_pattern"
        if (normalized.startsWith("/") || WINDOWS_DRIVE_REGEX.matches(normalized)) {
            return "absolute_path_rejected"
        }
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." || it == "." }) return "path_traversal_rejected"
        if (segments.any { it == ".git" }) return "git_metadata_rejected"
        return null
    }

    private fun copyExactEntry(
        rawPattern: String,
        relPosix: String,
        primaryRoot: Path,
        checkoutRoot: Path,
        copied: MutableSet<String>,
        skipped: MutableList<SkippedIncludeEntry>,
    ) {
        val candidate = primaryRoot.resolve(relPosix).normalize()
        if (!candidate.startsWith(primaryRoot)) {
            skipped += SkippedIncludeEntry(rawPattern, "path_traversal_rejected")
            return
        }
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) return
        if (hasEscapingSymlink(primaryRoot, candidate)) {
            skipped += SkippedIncludeEntry(relPosix, "escaping_symlink_rejected")
            return
        }
        if (Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
            walkDirectory(candidate, primaryRoot, checkoutRoot, copied, skipped)
        } else {
            copySingleFile(candidate, relPosix, primaryRoot, checkoutRoot, copied, skipped)
        }
    }

    private fun copyGlobMatches(
        rawPattern: String,
        globPattern: String,
        primaryRoot: Path,
        checkoutRoot: Path,
        copied: MutableSet<String>,
        skipped: MutableList<SkippedIncludeEntry>,
    ) {
        val matcher = runCatching { FileSystems.getDefault().getPathMatcher("glob:$globPattern") }
            .getOrElse {
                skipped += SkippedIncludeEntry(rawPattern, "invalid_glob_pattern")
                return
            }
        Files.walkFileTree(primaryRoot, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir == primaryRoot) return FileVisitResult.CONTINUE
                val rel = toPosixRelative(primaryRoot, dir)
                if (rel == ".git" || rel.startsWith(".git/")) return FileVisitResult.SKIP_SUBTREE
                if (Files.isSymbolicLink(dir) && hasEscapingSymlink(primaryRoot, dir)) {
                    skipped += SkippedIncludeEntry(rel, "escaping_symlink_rejected")
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val relPath = primaryRoot.relativize(file)
                val relPosix = toPosixRelative(primaryRoot, file)
                if (matcher.matches(relPath) || matcher.matches(Path.of(relPosix))) {
                    copySingleFile(file, relPosix, primaryRoot, checkoutRoot, copied, skipped)
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun walkDirectory(
        dirRoot: Path,
        primaryRoot: Path,
        checkoutRoot: Path,
        copied: MutableSet<String>,
        skipped: MutableList<SkippedIncludeEntry>,
    ) {
        Files.walkFileTree(dirRoot, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val rel = toPosixRelative(primaryRoot, dir)
                if (rel == ".git" || rel.startsWith(".git/")) return FileVisitResult.SKIP_SUBTREE
                if (hasEscapingSymlink(primaryRoot, dir)) {
                    skipped += SkippedIncludeEntry(rel, "escaping_symlink_rejected")
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val relPosix = toPosixRelative(primaryRoot, file)
                copySingleFile(file, relPosix, primaryRoot, checkoutRoot, copied, skipped)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun copySingleFile(
        source: Path,
        relPosix: String,
        primaryRoot: Path,
        checkoutRoot: Path,
        copied: MutableSet<String>,
        skipped: MutableList<SkippedIncludeEntry>,
    ) {
        if (hasEscapingSymlink(primaryRoot, source)) {
            skipped += SkippedIncludeEntry(relPosix, "escaping_symlink_rejected")
            return
        }
        val realSource = runCatching { source.toRealPath() }.getOrElse {
            skipped += SkippedIncludeEntry(relPosix, "unreadable_or_broken_link")
            return
        }
        if (!realSource.startsWith(primaryRoot) || !Files.isRegularFile(realSource)) {
            skipped += SkippedIncludeEntry(relPosix, "escaping_symlink_rejected")
            return
        }
        val realRelPosix = toPosixRelative(primaryRoot, realSource)
        if (isSecretPath(relPosix) || isSecretPath(realRelPosix)) {
            skipped += SkippedIncludeEntry(relPosix, "secret_file_rejected")
            return
        }
        val destination = checkoutRoot.resolve(relPosix).normalize()
        if (!destination.startsWith(checkoutRoot) || relPosix == ".git" || relPosix.startsWith(".git/")) {
            skipped += SkippedIncludeEntry(relPosix, "invalid_destination_rejected")
            return
        }
        if (hasEscapingSymlink(checkoutRoot, destination) || Files.isSymbolicLink(destination)) {
            skipped += SkippedIncludeEntry(relPosix, "escaping_symlink_rejected")
            return
        }
        Files.createDirectories(destination.parent)
        val realParent = runCatching { destination.parent.toRealPath() }.getOrNull()
        if (realParent == null || !realParent.startsWith(checkoutRoot)) {
            skipped += SkippedIncludeEntry(relPosix, "escaping_symlink_rejected")
            return
        }
        Files.copy(realSource, destination, StandardCopyOption.REPLACE_EXISTING)
        copied += relPosix
    }

    private fun hasEscapingSymlink(primaryRoot: Path, candidate: Path): Boolean {
        var cursor = primaryRoot
        val relative = primaryRoot.relativize(candidate)
        for (i in 0 until relative.nameCount) {
            cursor = cursor.resolve(relative.getName(i))
            if (Files.isSymbolicLink(cursor)) {
                val resolved = runCatching { cursor.toRealPath() }.getOrNull() ?: return true
                if (!resolved.startsWith(primaryRoot)) return true
            }
        }
        return false
    }

    internal fun isSecretPath(relPosix: String): Boolean {
        val lower = relPosix.lowercase(Locale.ROOT)
        val segments = lower.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".git" }) return true
        val fileName = segments.lastOrNull() ?: return false
        if (fileName in SECRET_EXACT_NAMES) return true
        if (fileName.endsWith(".env")) return true
        if (SECRET_PREFIXES.any { fileName.startsWith(it) }) return true
        val ext = fileName.substringAfterLast('.', missingDelimiterValue = "")
        if (ext in SECRET_EXTENSIONS) return true
        if (lower.contains("credentials") || lower.contains("secret")) return true
        return false
    }

    private fun toPosixRelative(root: Path, path: Path): String =
        root.relativize(path).toString().replace('\\', '/')
}
