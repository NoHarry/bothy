@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.workspace

import cc.noharry.agent.kit.workspace.WorkspacePathOperation
import cc.noharry.agent.kit.workspace.WorkspacePathResolution
import cc.noharry.agent.kit.workspace.WorkspacePathResolver
import cc.noharry.bothy.desktop.tools.fs.DesktopExternalReadOnlyVfsSource
import cc.noharry.bothy.desktop.tools.fs.DesktopProjectVfsSource
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathCodes
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathException
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.file.Path

/**
 * Unified desktop path resolver for native workspace inspection tools (`list_dir`, `read_file`, `grep`).
 * Maps omitted directory/search paths to `/workspace`, preserves runtime virtual mounts (`/`, `/AGENTS.md`,
 * `/mcp`, `/context`, `/agents`), and delegates all project paths to [WorkspacePathGuard].
 * When [allowExternalReadOnly] is true, read-only operations on normalized absolute POSIX paths outside the
 * workspace (excluding protected storage roots) route to `/host/...`.
 */
class DesktopWorkspacePathResolver(
    private val pathGuard: WorkspacePathGuard,
    private val allowExternalReadOnly: Boolean = false,
    private val extraExternalProtectedRoots: Set<Path> = emptySet(),
) : WorkspacePathResolver {

    override fun resolve(rawPath: String?, operation: WorkspacePathOperation): WorkspacePathResolution {
        if (rawPath == null || rawPath.isBlank()) {
            return when (operation) {
                WorkspacePathOperation.LIST,
                WorkspacePathOperation.SEARCH,
                -> WorkspacePathResolution.Resolved(DesktopProjectVfsSource.WORKSPACE_MOUNT_PATH)
                WorkspacePathOperation.READ,
                WorkspacePathOperation.WRITE,
                -> WorkspacePathResolution.Rejected(
                    code = WorkspacePathCodes.PATH_EMPTY,
                    message = "Missing required 'path' parameter.",
                    hint = "Provide a file path relative to the workspace root or under '/workspace/'.",
                )
            }
        }

        resolveVirtualRuntimePath(rawPath)?.let { return it }

        val allowRoot = operation == WorkspacePathOperation.LIST || operation == WorkspacePathOperation.SEARCH
        return try {
            WorkspacePathResolution.Resolved(pathGuard.toVirtualWorkspacePath(rawPath, allowRoot = allowRoot))
        } catch (e: WorkspacePathException) {
            if (allowExternalReadOnly &&
                operation != WorkspacePathOperation.WRITE &&
                e.code == WorkspacePathCodes.PATH_OUTSIDE_WORKSPACE
            ) {
                resolveExternalHostReadOnlyPath(rawPath)?.let { return it }
            }
            WorkspacePathResolution.Rejected(code = e.code, message = e.message, hint = e.hint)
        }
    }

    private fun resolveExternalHostReadOnlyPath(rawPath: String): WorkspacePathResolution? {
        if (!rawPath.startsWith("/") || rawPath.startsWith("//") || '\\' in rawPath || ':' in rawPath || rawPath.any { it.isISOControl() }) {
            return null
        }
        val segments = rawPath.removePrefix("/").split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." || it == "." }) return null
        val normalizedPosix = if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
        val hostPath = runCatching { Path.of(normalizedPosix).toAbsolutePath().normalize() }.getOrNull() ?: return null
        val isExtraProtected = extraExternalProtectedRoots.any { root ->
            val r = runCatching { root.toRealPath().normalize() }.getOrElse { root.toAbsolutePath().normalize() }
            val real = runCatching { hostPath.toRealPath().normalize() }.getOrElse { hostPath }
            hostPath == r || hostPath.startsWith(r) || real == r || real.startsWith(r)
        }
        if (pathGuard.isExternalProtectedPath(hostPath) || isExtraProtected) {
            return WorkspacePathResolution.Rejected(
                code = WorkspacePathCodes.PATH_PROTECTED,
                message = "Access to protected runtime storage path '$rawPath' is forbidden.",
            )
        }
        val suffix = if (normalizedPosix == "/") "" else normalizedPosix
        return WorkspacePathResolution.Resolved("${DesktopExternalReadOnlyVfsSource.HOST_MOUNT_PATH}$suffix")
    }

    private fun resolveVirtualRuntimePath(rawPath: String): WorkspacePathResolution? {
        if (rawPath == "/") return WorkspacePathResolution.Resolved("/")
        if (rawPath == "/AGENTS.md") return WorkspacePathResolution.Resolved("/AGENTS.md")
        val isVirtualPrefix = rawPath == "/mcp" || rawPath.startsWith("/mcp/") ||
            rawPath == "/context" || rawPath.startsWith("/context/") ||
            rawPath == "/.agents" || rawPath.startsWith("/.agents/") ||
            rawPath == "/agents" || rawPath.startsWith("/agents/")
        if (!isVirtualPrefix) return null
        if ('\\' in rawPath || ':' in rawPath || rawPath.any { it.isISOControl() }) {
            return WorkspacePathResolution.Rejected(
                code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                message = "Virtual runtime path '$rawPath' contains disallowed characters.",
            )
        }
        val segments = rawPath.removePrefix("/").split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." || it == "." }) {
            return WorkspacePathResolution.Rejected(
                code = WorkspacePathCodes.PATH_TRAVERSAL,
                message = "Parent or dot traversal is not allowed in virtual runtime path '$rawPath'.",
            )
        }
        return WorkspacePathResolution.Resolved("/" + segments.joinToString("/"))
    }
}
