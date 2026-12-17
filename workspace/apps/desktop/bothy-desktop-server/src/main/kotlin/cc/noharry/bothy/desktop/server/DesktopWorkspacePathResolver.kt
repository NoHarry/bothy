@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.kit.workspace.WorkspacePathOperation
import cc.noharry.agent.kit.workspace.WorkspacePathResolution
import cc.noharry.agent.kit.workspace.WorkspacePathResolver
import cc.noharry.bothy.desktop.tools.fs.DesktopProjectVfsSource
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathCodes
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathException
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard

/**
 * Unified desktop path resolver for native workspace inspection tools (`list_dir`, `read_file`, `grep`).
 * Maps omitted directory/search paths to `/workspace`, preserves runtime virtual mounts (`/`, `/AGENTS.md`,
 * `/mcp`, `/context`, `/agents`), and delegates all project paths (relative, `./...`, `/workspace/...`, and
 * contained real host absolute paths) to [WorkspacePathGuard].
 */
class DesktopWorkspacePathResolver(
    private val pathGuard: WorkspacePathGuard,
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

        val virtualPassthrough = resolveVirtualRuntimePath(rawPath)
        if (virtualPassthrough != null) return virtualPassthrough

        val allowRoot = operation == WorkspacePathOperation.LIST || operation == WorkspacePathOperation.SEARCH
        return try {
            val vfsPath = pathGuard.toVirtualWorkspacePath(rawPath, allowRoot = allowRoot)
            WorkspacePathResolution.Resolved(vfsPath)
        } catch (e: WorkspacePathException) {
            WorkspacePathResolution.Rejected(code = e.code, message = e.message, hint = e.hint)
        }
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
