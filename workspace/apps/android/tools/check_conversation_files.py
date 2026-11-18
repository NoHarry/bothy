#!/usr/bin/env python3
"""Bothy's plugin conversation state must use the SDK log; configuration and reviewed caches are separate."""
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
OLD_NAMES = ("turns.jsonl", '"meta.json"', ".history.json", ".thread.json", "loop-history.json",
             "usage-ledger.json", "subagents.jsonl", "a2a-delegations.json")
FILE_IO = re.compile(r"\b(?:FileInputStream|FileOutputStream|FileReader|FileWriter|PrintWriter|RandomAccessFile|FileChannel|Files|AtomicFile)\b|"
                     r"java\.nio\.file\.\*|java\.sql|android\.database|"
                     r"\b(?:readText|readBytes|readLines|writeText|appendText|writeBytes|appendBytes|inputStream|outputStream|"
                     r"bufferedReader|bufferedWriter|writeReliabilityText|saveFileAtomically|readTextOrNull|readLinesOrEmpty)\b|\.\s*(?:reader|writer)\s*\(|::\s*(?:reader|writer)\b|kotlin\.io\.(?:reader|writer)\b")
# Each exception is a reviewed file and its purpose, never an entire plugin/package.
IO_EXCEPTIONS = {
    "agent-app-plans/src/main/java/cc/noharry/agent/appserver/plans/PlanLedger.kt": "seq-tagged plan cache and legacy importer",
    "agent-app-plans/src/main/java/cc/noharry/agent/appserver/plans/PlanActions.kt": "shipped and local automation policy configuration",
    "agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/DrawnPages.kt": "atomic rebuildable page cache",
    "agent-app-memory/src/main/java/cc/noharry/agent/appserver/memory/UserMemory.kt": "person's memory book, not conversation state",
    "agent-app-images/src/main/java/cc/noharry/agent/appserver/image/ImageModelConfig.kt": "image model credentials and configuration",
    "agent-app-images/src/main/java/cc/noharry/agent/appserver/image/ImageGenerator.kt": "settings/debug test generation cache; conversation tools supply a log saver",
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aTokens.kt": "remote agent credentials",
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aServerManager.kt": "server authentication credential",
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aModuleConfig.kt": "shipped remote agent profiles",
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aJournal.kt": "read/archive the legacy delegation file only",
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aReportImages.kt": "legacy/test adapter; production supplies host-blob storage",
}
NAME_EXCEPTIONS = {"agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aDelegations.kt": "legacy importer input filename"}

# Generic cache writers may be reached only from their source-backed adapter, never a new conversation store.
CACHE_CALLERS = {
    "cacheDrawnPage": {"agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/DrawnPages.kt"},
    "restoreDrawnPage": {"agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/DrawnPages.kt", "agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/PageLog.kt"},
    "saveDrawnPage": {"agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/DrawnPages.kt", "agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/PageToolProvider.kt"},
}


def problems(path: Path, text: str) -> list[str]:
    if not is_production(path):
        return []
    key = path.relative_to(ROOT / "plugins").as_posix()
    errors = []
    in_comment = False
    for number, line in enumerate(text.splitlines(), 1):
        line = line.strip()
        if in_comment:
            if "*/" not in line:
                continue
            line = line.split("*/", 1)[1]
            in_comment = False
        if line.startswith("/*"):
            if "*/" not in line:
                in_comment = True
                continue
            line = line.split("*/", 1)[1]
        if line.startswith("//"):
            continue
        if key not in NAME_EXCEPTIONS and any(name in line for name in OLD_NAMES):
            errors.append(f"{path.relative_to(ROOT)}:{number}: legacy conversation filename outside its importer")
        if key not in IO_EXCEPTIONS and FILE_IO.search(line):
            errors.append(f"{path.relative_to(ROOT)}:{number}: conversation I/O must use PluginFacts")
        for helper, callers in CACHE_CALLERS.items():
            if re.search(rf"\b{helper}\b", line) and key not in callers:
                errors.append(f"{path.relative_to(ROOT)}:{number}: cache writer {helper} is restricted to its reviewed callers")
    return errors


def is_production(path: Path) -> bool:
    found = re.search(r"/src/([^/]+)/", path.as_posix())
    if not found:
        return False
    source = found[1]
    test_source = source == "test" or source.endswith("Test") or source.startswith("test") and source[4:5].isupper()
    return not test_source


def main() -> int:
    sources = sorted(path for path in (ROOT / "plugins").rglob("*")
                     if path.suffix in {".kt", ".java"} and is_production(path))
    errors = [error for path in sources for error in problems(path, path.read_text())]
    for error in errors:
        print(f"[FAIL] {error}")
    if not errors:
        print(f"[OK] {len(sources)} plugin sources use the log or an explicit configuration/cache/import exception.")
    return bool(errors)


if __name__ == "__main__":
    sys.exit(main())
