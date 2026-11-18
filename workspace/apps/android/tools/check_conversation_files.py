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
                     r"bufferedReader|bufferedWriter|writeReliabilityText|saveFileAtomically|readTextOrNull|readLinesOrEmpty|"
                     r"SharedPreferences|getSharedPreferences|openFileInput|openFileOutput|copyTo|renameTo)\b|\.\s*(?:reader|writer)\s*\(|::\s*(?:reader|writer)\b|kotlin\.io\.(?:reader|writer)\b")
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
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aClientConsole.kt": "external-agent voice configuration",
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aJournal.kt": "read/archive the legacy delegation file only",
}
# Exceptions name permitted operations; adding an unrelated database/file API to a reviewed file still fails.
IO_OPERATIONS = {
    "PlanLedger.kt": {"readText", "readBytes", "saveFileAtomically", "renameTo"},
    "PlanActions.kt": {"readText", "bufferedReader"},
    "DrawnPages.kt": {"readText", "writeReliabilityText", "saveFileAtomically", "renameTo", "FileOutputStream"},
    "UserMemory.kt": {"readText", "writeReliabilityText", "saveFileAtomically", "FileChannel", "Files", "getSharedPreferences"},
    "ImageModelConfig.kt": {"readText", "writeText", "getSharedPreferences"},
    "ImageGenerator.kt": {"writeBytes"},
    "A2aTokens.kt": {"readText", "writeText"},
    "A2aServerManager.kt": {"readText", "writeText", "AtomicFile"},
    "A2aModuleConfig.kt": {"readText", "bufferedReader", "getSharedPreferences", "SharedPreferences"},
    "A2aClientConsole.kt": {"getSharedPreferences"},
    "A2aJournal.kt": {"readBytes", "renameTo"},
}

HOST_IO = {
    "bothy-app/src/main/java/cc/noharry/bothy/app/": {
        "console/AppLanguage.kt": ("language configuration", {"getSharedPreferences"}),
        "console/ConsoleAppearance.kt": ("appearance configuration", {"getSharedPreferences"}),
        "console/DisplaySettings.kt": ("display configuration", {"getSharedPreferences"}),
        "console/FrontEnd.kt": ("layout configuration", {"getSharedPreferences"}),
        "overlay/OverlaySpot.kt": ("overlay position configuration", {"getSharedPreferences"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/": {
        "TextBroadcastReceiver.kt": ("debug input image attachment, not a conversation store", {"readBytes"}),
        "mcp/Connectors.kt": ("connector configuration", {"getSharedPreferences"}),
        "server/OnboardingRoutes.kt": ("onboarding configuration", {"SharedPreferences", "getSharedPreferences"}),
        "server/StoredNames.kt": ("legacy-name migration and retired credential cleanup", {"SharedPreferences", "getSharedPreferences", "renameTo"}),
        "tools/PlaygroundTool.kt": ("playground configuration", {"getSharedPreferences"}),
        "voice/JevConfig.kt": ("judge configuration and credentials", {"getSharedPreferences", "readText", "writeText"}),
        "voice/ScreenLanguage.kt": ("language configuration", {"getSharedPreferences"}),
        "voice/VoiceConfig.kt": ("recognizer configuration and credentials", {"getSharedPreferences", "SharedPreferences", "readText", "writeText"}),
        "voice/VoiceHistory.kt": ("history preference and change listener only", {"getSharedPreferences", "SharedPreferences"}),
        "voice/WakeAck.kt": ("shipped and generated wake acknowledgement audio cache", {"readBytes", "writeBytes", "renameTo"}),
        "voice/WakeWord.kt": ("wake configuration", {"getSharedPreferences"}),
        "voice/realtime/DoubaoRealtime.kt": ("realtime configuration", {"getSharedPreferences"}),
        "voice/tts/DoubaoTts.kt": ("speech credentials", {"readText", "writeText"}),
        "voice/tts/SystemTts.kt": ("temporary synthesized speech cache", {"readBytes"}),
        "voice/tts/TtsAnnouncer.kt": ("temporary speech playback cache", {"writeBytes"}),
        "voice/tts/TtsConfig.kt": ("speech configuration and credentials", {"getSharedPreferences", "readText", "writeText"}),
    },
}
for prefix, files in HOST_IO.items():
    for name, (purpose, operations) in files.items():
        IO_EXCEPTIONS[prefix + name] = purpose
        IO_OPERATIONS[prefix + name] = operations

NAME_EXCEPTIONS = {
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aDelegations.kt": "legacy importer input filename",
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aJournal.kt": "legacy importer and owned archive cleanup",
}

# Generic cache writers may be reached only from their source-backed adapter, never a new conversation store.
CACHE_CALLERS = {
    "cacheDrawnPage": {"agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/DrawnPages.kt"},
    "restoreDrawnPage": {"agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/DrawnPages.kt", "agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/PageLog.kt"},
    "saveDrawnPage": {"agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/DrawnPages.kt", "agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/PageToolProvider.kt"},
}


def problems(path: Path, text: str) -> list[str]:
    if not is_production(path):
        return []
    relative = path.relative_to(ROOT).as_posix()
    key = relative.removeprefix("plugins/")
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
        matches = FILE_IO.findall(line)
        allowed = IO_OPERATIONS.get(key, IO_OPERATIONS.get(path.name, set())) if key in IO_EXCEPTIONS else set()
        if any(match not in allowed for match in matches):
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
    sources = sorted(path for directory in ("plugins", "bothy-server", "bothy-app")
                     for path in (ROOT / directory).rglob("*")
                     if path.suffix in {".kt", ".java"} and is_production(path))
    errors = [error for path in sources for error in problems(path, path.read_text())]
    for error in errors:
        print(f"[FAIL] {error}")
    if not errors:
        print(f"[OK] {len(sources)} production sources use the log or an explicit configuration/cache/import exception.")
    return bool(errors)


if __name__ == "__main__":
    sys.exit(main())
