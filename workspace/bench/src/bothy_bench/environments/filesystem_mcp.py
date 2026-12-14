"""Streamable HTTP MCP server implementing the @modelcontextprotocol/server-filesystem toolset for MCPMark."""

from __future__ import annotations

from datetime import datetime, timezone
import fnmatch
import json
from pathlib import Path
import shutil
import stat
from typing import Any

from bothy_bench.environments.mock_mcp import LocalMcpServer

MAX_READ_BYTES = 512 * 1024


def _resolve_sandbox_path(root: Path, raw_path: str | None) -> Path:
    root_resolved = root.resolve()
    raw = (raw_path or ".").strip()
    if raw in ("", ".", "/"):
        return root_resolved
    p = Path(raw)
    if p.is_absolute():
        candidate = p.resolve()
    else:
        candidate = (root_resolved / p).resolve()
    try:
        candidate.relative_to(root_resolved)
    except ValueError as err:
        raise ValueError(f"Access denied: path '{raw}' is outside allowed root '{root_resolved}'") from err
    return candidate


def _format_size(size: int) -> str:
    if size < 1024:
        return f"{size} B"
    if size < 1024 * 1024:
        return f"{size / 1024:.1f} KB"
    return f"{size / (1024 * 1024):.2f} MB"


def _read_text_sliced(path: Path, head: int | None = None, tail: int | None = None) -> str:
    if not path.is_file():
        raise FileNotFoundError(f"File not found: {path}")
    data = path.read_bytes()
    if len(data) > MAX_READ_BYTES and head is None and tail is None:
        text = data[:MAX_READ_BYTES].decode("utf-8", errors="replace")
        return text + f"\n... [truncated {len(data) - MAX_READ_BYTES} bytes; use head/tail]"
    text = data.decode("utf-8", errors="replace")
    if head is not None and tail is not None:
        raise ValueError("Cannot specify both head and tail simultaneously")
    if head is not None:
        lines = text.splitlines()
        return "\n".join(lines[: max(0, int(head))])
    if tail is not None:
        lines = text.splitlines()
        n = max(0, int(tail))
        return "\n".join(lines[-n:] if n else [])
    return text


def make_filesystem_mcp_server(root_dir: str | Path, *, server_name: str = "filesystem") -> LocalMcpServer:
    """Create a sandboxed Streamable HTTP MCP server compatible with @modelcontextprotocol/server-filesystem."""
    root = Path(root_dir).resolve()

    tools: list[dict[str, Any]] = [
        {
            "name": "read_text_file",
            "description": "Read the complete contents of a text file (or first/last N lines with head/tail). Relative paths resolve under the allowed workspace root.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "path": {"type": "string"},
                    "head": {"type": "integer", "description": "If provided, return only the first N lines."},
                    "tail": {"type": "integer", "description": "If provided, return only the last N lines."},
                },
                "required": ["path"],
            },
            "annotations": {"readOnlyHint": True},
        },
        {
            "name": "read_file",
            "description": "Read the complete contents of a file (alias of read_text_file).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "path": {"type": "string"},
                    "head": {"type": "integer"},
                    "tail": {"type": "integer"},
                },
                "required": ["path"],
            },
            "annotations": {"readOnlyHint": True},
        },
        {
            "name": "read_multiple_files",
            "description": "Read the contents of multiple files simultaneously.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "paths": {"type": "array", "items": {"type": "string"}},
                },
                "required": ["paths"],
            },
            "annotations": {"readOnlyHint": True},
        },
        {
            "name": "write_file",
            "description": "Create a new file or completely overwrite an existing file with new content. Creates parent directories if needed.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "path": {"type": "string"},
                    "content": {"type": "string"},
                },
                "required": ["path", "content"],
            },
        },
        {
            "name": "edit_file",
            "description": "Make exact line-based edits to a text file by replacing oldText with newText.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "path": {"type": "string"},
                    "edits": {
                        "type": "array",
                        "items": {
                            "type": "object",
                            "properties": {
                                "oldText": {"type": "string"},
                                "newText": {"type": "string"},
                            },
                            "required": ["oldText", "newText"],
                        },
                    },
                    "dryRun": {"type": "boolean"},
                },
                "required": ["path", "edits"],
            },
        },
        {
            "name": "create_directory",
            "description": "Create a new directory or ensure a directory exists (creates parent directories as needed).",
            "inputSchema": {
                "type": "object",
                "properties": {"path": {"type": "string"}},
                "required": ["path"],
            },
        },
        {
            "name": "list_directory",
            "description": "List all files and directories directly inside a path with [FILE] / [DIR] prefixes.",
            "inputSchema": {
                "type": "object",
                "properties": {"path": {"type": "string"}},
                "required": ["path"],
            },
            "annotations": {"readOnlyHint": True},
        },
        {
            "name": "list_directory_with_sizes",
            "description": "List files and directories with sizes and optional sorting ('name' or 'size').",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "path": {"type": "string"},
                    "sortBy": {"type": "string", "enum": ["name", "size"]},
                },
                "required": ["path"],
            },
            "annotations": {"readOnlyHint": True},
        },
        {
            "name": "directory_tree",
            "description": "Get a recursive JSON tree view of files and directories under a path.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "path": {"type": "string"},
                    "excludePatterns": {"type": "array", "items": {"type": "string"}},
                },
                "required": ["path"],
            },
            "annotations": {"readOnlyHint": True},
        },
        {
            "name": "move_file",
            "description": "Move or rename a file or directory.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "source": {"type": "string"},
                    "destination": {"type": "string"},
                },
                "required": ["source", "destination"],
            },
        },
        {
            "name": "search_files",
            "description": "Recursively search for files and directories matching a glob or substring pattern.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "path": {"type": "string"},
                    "pattern": {"type": "string"},
                    "excludePatterns": {"type": "array", "items": {"type": "string"}},
                },
                "required": ["path", "pattern"],
            },
            "annotations": {"readOnlyHint": True},
        },
        {
            "name": "get_file_info",
            "description": "Retrieve metadata (size, created, modified, accessed, isDirectory, isFile, permissions) for a file or directory.",
            "inputSchema": {
                "type": "object",
                "properties": {"path": {"type": "string"}},
                "required": ["path"],
            },
            "annotations": {"readOnlyHint": True},
        },
        {
            "name": "list_allowed_directories",
            "description": "Return the list of directories this filesystem server is allowed to access.",
            "inputSchema": {"type": "object", "properties": {}},
            "annotations": {"readOnlyHint": True},
        },
    ]

    def read_text_file(_st: dict[str, Any], args: dict[str, Any]) -> str:
        p = _resolve_sandbox_path(root, args.get("path"))
        return _read_text_sliced(p, head=args.get("head"), tail=args.get("tail"))

    def read_multiple_files(_st: dict[str, Any], args: dict[str, Any]) -> str:
        blocks: list[str] = []
        for raw in args.get("paths") or []:
            try:
                p = _resolve_sandbox_path(root, str(raw))
                blocks.append(f"{raw}:\n{_read_text_sliced(p)}\n")
            except Exception as err:
                blocks.append(f"{raw}: Error - {err}\n")
        return "\n---\n".join(blocks)

    def write_file(_st: dict[str, Any], args: dict[str, Any]) -> str:
        p = _resolve_sandbox_path(root, args.get("path"))
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(str(args.get("content", "")), encoding="utf-8")
        return f"Successfully wrote to {p}"

    def edit_file(_st: dict[str, Any], args: dict[str, Any]) -> str:
        p = _resolve_sandbox_path(root, args.get("path"))
        content = p.read_text(encoding="utf-8")
        updated = content
        for edit in args.get("edits") or []:
            old_t = str(edit["oldText"])
            new_t = str(edit["newText"])
            if old_t not in updated:
                raise ValueError(f"Could not find exact match for edit target in {p}")
            updated = updated.replace(old_t, new_t, 1)
        if not args.get("dryRun"):
            p.write_text(updated, encoding="utf-8")
        return f"Successfully edited {p}"

    def create_directory(_st: dict[str, Any], args: dict[str, Any]) -> str:
        p = _resolve_sandbox_path(root, args.get("path"))
        p.mkdir(parents=True, exist_ok=True)
        return f"Successfully created directory {p}"

    def list_directory(_st: dict[str, Any], args: dict[str, Any]) -> str:
        p = _resolve_sandbox_path(root, args.get("path"))
        if not p.is_dir():
            raise NotADirectoryError(f"Not a directory: {p}")
        entries = sorted(p.iterdir(), key=lambda item: item.name)
        lines = [f"[{'DIR' if item.is_dir() else 'FILE'}] {item.name}" for item in entries]
        return "\n".join(lines) if lines else "(empty directory)"

    def list_directory_with_sizes(_st: dict[str, Any], args: dict[str, Any]) -> str:
        p = _resolve_sandbox_path(root, args.get("path"))
        if not p.is_dir():
            raise NotADirectoryError(f"Not a directory: {p}")
        sort_by = str(args.get("sortBy") or "name")
        entries = list(p.iterdir())
        if sort_by == "size":
            entries.sort(key=lambda item: (0 if item.is_dir() else item.stat().st_size), reverse=True)
        else:
            entries.sort(key=lambda item: item.name)
        lines: list[str] = []
        total_size = 0
        file_count = 0
        dir_count = 0
        for item in entries:
            if item.is_dir():
                dir_count += 1
                lines.append(f"[DIR]  {item.name}")
            else:
                file_count += 1
                sz = item.stat().st_size
                total_size += sz
                lines.append(f"[FILE] {item.name:<40} {_format_size(sz)} ({sz} bytes)")
        lines.append("")
        lines.append(f"Total: {file_count} files, {dir_count} directories, {_format_size(total_size)}")
        return "\n".join(lines)

    def directory_tree(_st: dict[str, Any], args: dict[str, Any]) -> str:
        p = _resolve_sandbox_path(root, args.get("path"))
        excludes = list(args.get("excludePatterns") or [])
        count = 0
        max_nodes = 1200

        def build(cur: Path) -> list[dict[str, Any]]:
            nonlocal count
            out: list[dict[str, Any]] = []
            for entry in sorted(cur.iterdir(), key=lambda item: item.name):
                if any(fnmatch.fnmatch(entry.name, pat) for pat in excludes):
                    continue
                count += 1
                if count > max_nodes:
                    out.append({"name": "...truncated...", "type": "truncated"})
                    break
                if entry.is_dir():
                    out.append({"name": entry.name, "type": "directory", "children": build(entry)})
                else:
                    out.append({"name": entry.name, "type": "file"})
            return out

        return json.dumps(build(p), ensure_ascii=False, indent=2)

    def move_file(_st: dict[str, Any], args: dict[str, Any]) -> str:
        src = _resolve_sandbox_path(root, args.get("source"))
        dst = _resolve_sandbox_path(root, args.get("destination"))
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(src), str(dst))
        return f"Successfully moved {src} to {dst}"

    def search_files(_st: dict[str, Any], args: dict[str, Any]) -> str:
        base = _resolve_sandbox_path(root, args.get("path"))
        pat = str(args.get("pattern") or "*")
        excludes = list(args.get("excludePatterns") or [])
        matches: list[str] = []
        pat_lower = pat.lower()
        for item in sorted(base.rglob("*")):
            rel = str(item.relative_to(root))
            if any(fnmatch.fnmatch(item.name, ex) or fnmatch.fnmatch(rel, ex) for ex in excludes):
                continue
            if fnmatch.fnmatch(item.name.lower(), pat_lower) or fnmatch.fnmatch(rel.lower(), pat_lower) or pat_lower in item.name.lower():
                matches.append(str(item))
                if len(matches) >= 500:
                    matches.append("... [truncated at 500 matches]")
                    break
        return "\n".join(matches) if matches else "No matches found"

    def get_file_info(_st: dict[str, Any], args: dict[str, Any]) -> str:
        p = _resolve_sandbox_path(root, args.get("path"))
        st = p.stat()

        def fmt_ts(ts: float) -> str:
            return datetime.fromtimestamp(ts, tz=timezone.utc).isoformat()

        birthtime = getattr(st, "st_birthtime", st.st_ctime)
        info = {
            "path": str(p),
            "size": st.st_size,
            "created": fmt_ts(birthtime),
            "modified": fmt_ts(st.st_mtime),
            "accessed": fmt_ts(st.st_atime),
            "isDirectory": stat.S_ISDIR(st.st_mode),
            "isFile": stat.S_ISREG(st.st_mode),
            "permissions": oct(st.st_mode & 0o777),
        }
        return "\n".join(f"{k}: {v}" for k, v in info.items())

    def list_allowed_directories(_st: dict[str, Any], _args: dict[str, Any]) -> str:
        return f"Allowed directories:\n{root}"

    return LocalMcpServer(
        server_name=server_name,
        tools=tools,
        handlers={
            "read_text_file": read_text_file,
            "read_file": read_text_file,
            "read_multiple_files": read_multiple_files,
            "write_file": write_file,
            "edit_file": edit_file,
            "create_directory": create_directory,
            "list_directory": list_directory,
            "list_directory_with_sizes": list_directory_with_sizes,
            "directory_tree": directory_tree,
            "move_file": move_file,
            "search_files": search_files,
            "get_file_info": get_file_info,
            "list_allowed_directories": list_allowed_directories,
        },
        initial_state={"root_dir": str(root)},
    )
