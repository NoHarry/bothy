package cc.noharry.bothy.desktop.tools.fs

import java.io.IOException

/** Stable machine-readable error codes for desktop workspace path validation and access. */
object WorkspacePathCodes {
    const val PATH_EMPTY = "PATH_EMPTY"
    const val PATH_OUTSIDE_WORKSPACE = "PATH_OUTSIDE_WORKSPACE"
    const val PATH_TRAVERSAL = "PATH_TRAVERSAL"
    const val PATH_SYMLINK_FORBIDDEN = "PATH_SYMLINK_FORBIDDEN"
    const val PATH_RESERVED_NAME = "PATH_RESERVED_NAME"
    const val PATH_INVALID_SYNTAX = "PATH_INVALID_SYNTAX"
    const val PATH_NOT_FOUND = "PATH_NOT_FOUND"
    const val PATH_NOT_FILE = "PATH_NOT_FILE"
    const val PATH_NOT_DIRECTORY = "PATH_NOT_DIRECTORY"
    const val AMBIGUOUS_WORKSPACE_PATH = "AMBIGUOUS_WORKSPACE_PATH"
    const val PATH_CONFLICT = "PATH_CONFLICT"
    const val PATH_TOO_LARGE = "PATH_TOO_LARGE"
    const val PATH_PROTECTED = "PATH_PROTECTED"
}

/**
 * Typed workspace path validation or security boundary error.
 * Extends [IllegalArgumentException] for caller compatibility while carrying a stable [code] and optional [hint].
 */
class WorkspacePathException(
    val code: String,
    override val message: String,
    val hint: String? = null,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

/**
 * Thrown when a portable filesystem swap/restore fails mid-flight and prior disk state can no longer be guaranteed.
 */
class WorkspaceRollbackException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)
