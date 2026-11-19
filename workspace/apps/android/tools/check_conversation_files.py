#!/usr/bin/env python3
"""Bothy's conversation state must live in the SDK log; configuration, credentials, and reviewed caches are function-scoped."""
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
SCAN_DIRS = ("plugins", "bothy-server", "bothy-app", "bothy-voice", "bothy-llm", "bothy-playground")

OLD_NAMES = (
    "turns.jsonl", '"meta.json"', ".history.json", ".thread.json", "loop-history.json",
    "usage-ledger.json", "subagents.jsonl", "a2a-delegations.json",
)

FILE_IO = re.compile(
    r"\b(?:FileInputStream|FileOutputStream|FileReader|FileWriter|PrintWriter|RandomAccessFile|FileChannel|Files|AtomicFile|"
    r"EncryptedSharedPreferences|getDefaultSharedPreferences|PreferenceManager|DataStore|preferencesDataStore|dataStoreFile|RoomDatabase)\b|"
    r"\bRoom\s*\.\s*(?:databaseBuilder|inMemoryDatabaseBuilder)\b|"
    r"java\.nio\.file\.\*|java\.sql|android\.database|androidx\.room|androidx\.datastore|"
    r"okio\.(?:FileSystem|Okio)\b|FileSystem\.SYSTEM\b|\bOkio\s*\.\s*(?:sink|source|appendingSink)\b|"
    r"\.\s*(?:sink|source|appendingSink)\s*\(|"
    r"\b(?:readText|readBytes|readLines|writeText|appendText|writeBytes|appendBytes|inputStream|outputStream|"
    r"bufferedReader|bufferedWriter|printWriter|writeReliabilityText|saveFileAtomically|readTextOrNull|readLinesOrEmpty|"
    r"SharedPreferences|getSharedPreferences|openFileInput|openFileOutput|openOutputStream|copyTo|copyRecursively|renameTo|synthesizeToFile)\b|"
    r"\.\s*(?:reader|writer|printWriter)\s*\(|::\s*(?:reader|writer|printWriter)\b|kotlin\.io\.(?:reader|writer|printWriter)\b|"
    r"\.\s*edit\s*\(\s*\)\s*(?:\.\s*put\w+|\s*\{)|\.\s*edit\s*\{[^}]*\bput\w+"
)

FUNC_RE = re.compile(
    r"^\s*(?:(?:public|private|internal|protected|override|inline|suspend|operator|infix|tailrec|open|final|actual|expect|synchronized)\s+)*"
    r"fun\s+(?:<[^>]+>\s*)?(?:[\w.<>?]+\.)?(\w+)\s*\("
)
PROP_RE = re.compile(
    r"^\s*(?:(?:public|private|internal|protected|override|const|lateinit|open|final)\s+)*"
    r"(?:val|var)\s+(?:[\w.<>?]+\.)?(\w+)\b"
)

# Function-scoped exemptions only (never whole-file). Every entry states (reason, permitted operations).
# Structure: { relative_file_key: { function_name: (reason, set_of_ops) } }
# "<import>" permits only explicit import lines of reviewed APIs; "<top>" is only for top-level declarations if needed.
FUNCTION_EXCEPTIONS: dict[str, dict[str, tuple[str, set[str]]]] = {
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aClientConsole.kt": {
        "isEnabled": ("read external-agent client-mode toggle preference", {"getSharedPreferences"}),
        "isSpeakingExternal": ("read external-agent speech toggle preference", {"getSharedPreferences"}),
        "setEnabled": ("persist external-agent client-mode toggle preference", {"getSharedPreferences", ".edit().putBoolean"}),
        "setSpeakExternal": ("persist external-agent speech toggle preference", {"getSharedPreferences", ".edit().putBoolean"}),
    },
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aModuleConfig.kt": {
        "<import>": ("SharedPreferences import for remote agent profiles", {"SharedPreferences"}),
        "load": ("load shipped and user remote agent profiles", {"bufferedReader", "getSharedPreferences", "readText"}),
        "hasEnabledProfiles": ("check enabled remote agent profiles preference", {"getSharedPreferences"}),
        "setEnabledProfiles": ("save enabled remote agent profile ids", {"getSharedPreferences"}),
        "saveUserProfile": ("save user-configured remote agent profile", {"getSharedPreferences"}),
        "deleteUserProfile": ("delete user-configured remote agent profile", {"getSharedPreferences"}),
        "migrateLegacySelection": ("migrate legacy remote agent selection preference", {"SharedPreferences"}),
        "readUserProfiles": ("read user-configured remote agent profiles from preferences", {"SharedPreferences"}),
        "writeUserProfiles": ("write user-configured remote agent profiles to preferences", {"SharedPreferences", ".edit().putString"}),
    },
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aServerManager.kt": {
        "serverToken": ("read/create local A2A server auth token under no_backup", {"AtomicFile", "readText"}),
    },
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aTokens.kt": {
        "read": ("read remote agent auth token credential", {"readText"}),
        "save": ("persist remote agent auth token credential", {"writeText"}),
    },
    "agent-app-images/src/main/java/cc/noharry/agent/appserver/image/ImageGenerator.kt": {
        "saveGeneratedImage": ("write settings/debug test image preview cache", {"writeBytes"}),
    },
    "agent-app-images/src/main/java/cc/noharry/agent/appserver/image/ImageModelConfig.kt": {
        "loadImageModelConfig": ("load image model settings from preferences", {"getSharedPreferences"}),
        "loadImageModelKey": ("read image model API key credential", {"readText"}),
        "saveImageModelConfig": ("save image model settings and API key credential", {"getSharedPreferences", "writeText"}),
        "seedEmbeddedImageModel": ("seed build-provided image model config once", {"getSharedPreferences", ".edit().putBoolean"}),
    },
    "agent-app-memory/src/main/java/cc/noharry/agent/appserver/memory/UserMemory.kt": {
        "<import>": ("atomic writer import for user memory book", {"saveFileAtomically"}),
        "load": ("read user memory book (not conversation state)", {"readText"}),
        "save": ("atomically save user memory book (not conversation state)", {"saveFileAtomically"}),
        "userMemoryEnabled": ("read user memory feature toggle preference", {"getSharedPreferences"}),
        "setUserMemoryEnabled": ("persist user memory feature toggle preference", {"getSharedPreferences", ".edit().putBoolean"}),
    },
    "agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/DrawnPages.kt": {
        "cacheDrawnPage": ("atomically write rebuildable HTML page cache", {"FileOutputStream", "renameTo"}),
        "readDrawnPage": ("read rebuildable HTML page cache", {"readText"}),
    },
    "agent-app-plans/src/main/java/cc/noharry/agent/appserver/plans/PlanActions.kt": {
        "load": ("read shipped and local automation policy asset/config", {"bufferedReader", "readText"}),
    },
    "agent-app-plans/src/main/java/cc/noharry/agent/appserver/plans/PlanLedger.kt": {
        "<import>": ("atomic writer import for seq-tagged plan cache", {"saveFileAtomically"}),
        "cache": ("write rebuildable seq-tagged plan cache from host log", {"saveFileAtomically"}),
    },
    "bothy-app/src/main/java/cc/noharry/bothy/app/console/AppLanguage.kt": {
        "prefs": ("open app language preferences", {"getSharedPreferences"}),
        "set": ("persist selected app language", {".edit().putString"}),
    },
    "bothy-app/src/main/java/cc/noharry/bothy/app/console/ConsoleAppearance.kt": {
        "prefs": ("open console appearance preferences", {"getSharedPreferences"}),
        "load": ("read/migrate console appearance theme preference", {"getSharedPreferences", ".edit().putString"}),
        "set": ("persist console appearance theme preference", {".edit().putString"}),
    },
    "bothy-app/src/main/java/cc/noharry/bothy/app/console/DisplaySettings.kt": {
        "prefs": ("open display settings preferences", {"getSharedPreferences"}),
        "setShowThinking": ("persist show-thinking toggle preference", {".edit().putBoolean"}),
    },
    "bothy-app/src/main/java/cc/noharry/bothy/app/console/FrontEnd.kt": {
        "prefs": ("open frontend layout preferences", {"getSharedPreferences"}),
        "set": ("persist frontend layout preference", {".edit().putString"}),
    },
    "bothy-app/src/main/java/cc/noharry/bothy/app/overlay/OverlaySpot.kt": {
        "bubbleSpot": ("read overlay bubble position preference", {"getSharedPreferences"}),
        "saveBubbleSpot": ("persist overlay bubble position preference", {"getSharedPreferences", ".edit().putInt"}),
    },
    "bothy-llm/src/main/kotlin/cc/noharry/bothy/llm/LlamaServer.kt": {
        "pumpLines": ("read local llama-server child process stdout/stderr stream", {"bufferedReader"}),
        "readOutput": ("attach to local llama-server child process output stream", {"inputStream"}),
    },
    "bothy-llm/src/main/kotlin/cc/noharry/bothy/llm/ModelDownloader.kt": {
        "<import>": ("FileOutputStream import for GGUF model download", {"FileOutputStream"}),
        "download": ("atomically commit downloaded GGUF model weight and sha256 stamp", {"renameTo", "writeText"}),
        "fetchFrom": ("stream downloaded GGUF model weight bytes to partial file", {"FileOutputStream", "inputStream"}),
        "isReady": ("check GGUF model sha256 stamp file", {"readTextOrNull"}),
        "readTextOrNull": ("read GGUF model sha256 stamp file", {"readText", "readTextOrNull"}),
        "sha256": ("compute sha256 hash of downloaded GGUF model weight file", {"inputStream"}),
    },
    "bothy-playground/src/main/java/cc/noharry/bothy/playground/PlaygroundLanguage.kt": {
        "prefs": ("open playground language preferences", {"getSharedPreferences"}),
        "set": ("persist playground language preference", {".edit().putString"}),
    },
    "bothy-playground/src/main/java/cc/noharry/bothy/playground/headunit/HeadUnitMode.kt": {
        "load": ("load playground head-unit mode preference", {"getSharedPreferences"}),
        "set": ("persist playground head-unit mode preference", {"getSharedPreferences"}),
    },
    "bothy-playground/src/main/java/cc/noharry/bothy/playground/headunit/KeylessWeather.kt": {
        "fetch": ("read HTTP response body stream from weather API", {"bufferedReader", "inputStream", "readText"}),
    },
    "bothy-playground/src/main/java/cc/noharry/bothy/playground/nav/AMapNavEngine.kt": {
        "prefs": ("open AMap SDK navigation preferences", {"getSharedPreferences"}),
        "demoStart": ("persist playground demo-start toggle preference", {".edit().putBoolean"}),
        "agreed": ("read AMap SDK privacy consent preference", {"getSharedPreferences"}),
        "agree": ("persist AMap SDK privacy consent preference", {"getSharedPreferences", ".edit().putBoolean"}),
        "ensureStarted": ("persist AMap SDK consent state on startup", {"getSharedPreferences", ".edit().putBoolean"}),
    },
    "bothy-playground/src/main/java/cc/noharry/bothy/playground/nav/AmapKey.kt": {
        "saved": ("read AMap API key credential", {"readText"}),
        "save": ("persist AMap API key credential", {"writeText"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/TextBroadcastReceiver.kt": {
        "recordedWords": ("read adb debug audio/image test fixture bytes", {"readBytes"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/mcp/Connectors.kt": {
        "prefs": ("open connector pairing configuration preferences", {"getSharedPreferences"}),
        "connect": ("persist connector endpoint configuration", {".edit().putString"}),
        "connectAppLocked": ("persist connector pairing state", {".edit().putString"}),
        "record": ("persist connector status metadata", {".edit().putString"}),
        "refreshLocked": ("persist refreshed connector metadata", {".edit().putString"}),
        "savePairing": ("persist connector pairing configuration", {".edit().putString"}),
        "signIn": ("persist connector sign-in metadata", {".edit().putString"}),
        "test": ("persist connector test status", {".edit().putBoolean"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/server/OnboardingRoutes.kt": {
        "<import>": ("SharedPreferences import for onboarding flag", {"SharedPreferences"}),
        "prefs": ("open onboarding preferences", {"getSharedPreferences"}),
        "needed": ("read/migrate onboarding completion flag", {".edit().putBoolean"}),
        "finish": ("mark onboarding complete", {".edit().putBoolean"}),
        "recheck": ("read onboarding recheck flag", {"SharedPreferences"}),
        "recheckModel": ("update onboarding recheck flag", {".edit().putBoolean"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/server/StoredNames.kt": {
        "<import>": ("SharedPreferences import for app rename migration", {"SharedPreferences"}),
        "moveConversations": ("one-time package rename migration of storage root", {"renameTo"}),
        "movePreferences": ("one-time package rename migration of preferences", {"getSharedPreferences"}),
        "put": ("copy preference value during one-time package rename migration", {"SharedPreferences"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/tools/PlaygroundTool.kt": {
        "prefs": ("open playground mode preference", {"getSharedPreferences"}),
        "report": ("persist playground real-navigation mode toggle", {".edit().putBoolean"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/JevConfig.kt": {
        "loadJevConfig": ("load Jev voice judge configuration preferences", {"getSharedPreferences"}),
        "loadJevKey": ("read Jev API key credential", {"readText"}),
        "saveJevConfig": ("save Jev configuration and API key credential", {"getSharedPreferences", "writeText"}),
        "seedEmbeddedJev": ("seed build-provided Jev config and key once", {"getSharedPreferences", ".edit().putBoolean", "writeText"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/ScreenLanguage.kt": {
        "wrap": ("read app language preference for localized voice prompts", {"getSharedPreferences"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/VoiceConfig.kt": {
        "loadVoiceConfig": ("load voice recognizer configuration preferences", {"getSharedPreferences"}),
        "saveVoiceConfig": ("save voice recognizer configuration and API key", {"getSharedPreferences", "writeText"}),
        "loadDashscopeKey": ("read DashScope ASR API key credential", {"readText"}),
        "saveOverlayWake": ("persist overlay wake toggle preference", {"getSharedPreferences"}),
        "saveWakeSensitivity": ("persist wake sensitivity preference", {"getSharedPreferences", ".edit().putString"}),
        "migrateOverlayWakeDefault": ("one-time migration of overlay wake default preference", {"getSharedPreferences", ".edit().putBoolean"}),
        "wakeMigrationNotice": ("read wake migration notice flag", {"getSharedPreferences"}),
        "clearWakeMigrationNotice": ("clear wake migration notice flag", {"getSharedPreferences", ".edit().putBoolean"}),
        "seedEmbeddedVoice": ("seed build-provided DashScope ASR config once", {"getSharedPreferences", "writeText"}),
        "dashScopeVocabulary": ("cache DashScope hotword vocabulary id in preferences", {"getSharedPreferences", ".edit().putString"}),
        "double": ("read float/double threshold from voice SharedPreferences", {"SharedPreferences"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/WakeAck.kt": {
        "packaged": ("read packaged wake-ack WAV asset bytes", {"readBytes"}),
        "synthesized": ("cache synthesized wake-ack WAV audio clip under no_backup", {"readBytes", "writeBytes", "renameTo"}),
        "isUsableWakeAckFile": ("validate cached wake-ack WAV audio clip size/header", {"readBytes"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/WakeWord.kt": {
        "callerLevelDb": ("read calibrated wake loudness level preference", {"getSharedPreferences"}),
        "setCallerLevelDb": ("persist calibrated wake loudness level preference", {"getSharedPreferences", ".edit().putFloat"}),
        "heard": ("check wake loudness preference on wake detection", {"getSharedPreferences"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/realtime/DoubaoRealtime.kt": {
        "loadRealtimeConfig": ("load Doubao realtime voice configuration preferences", {"getSharedPreferences"}),
        "saveRealtimeConfig": ("save Doubao realtime voice configuration preferences", {"getSharedPreferences"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/tts/DoubaoTts.kt": {
        "loadDoubaoTtsKey": ("read Doubao TTS API key credential", {"readText"}),
        "saveDoubaoTtsKey": ("persist Doubao TTS API key credential", {"writeText"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/tts/SystemTts.kt": {
        "synthesize": ("synthesize temporary system TTS WAV file in cacheDir", {"synthesizeToFile", "readBytes"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/tts/TtsAnnouncer.kt": {
        "writeAudioFile": ("write temporary WAV playback buffer in cacheDir", {"writeBytes"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/tts/TtsConfig.kt": {
        "loadTtsKey": ("read TTS API key credential", {"readText"}),
        "saveTtsKey": ("persist TTS API key credential", {"writeText"}),
        "saveTtsChoice": ("persist TTS choice preference", {"getSharedPreferences", ".edit().putString"}),
        "saveTtsSettings": ("persist TTS settings preferences", {"getSharedPreferences"}),
        "savedTtsValues": ("read TTS settings preferences", {"getSharedPreferences"}),
    },
}

NAME_EXCEPTIONS: dict[tuple[str, str], str] = {
    (
        "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aJournal.kt",
        "clearA2aLegacyFiles",
    ): "one-way deletion of retired pre-0.6 a2a-delegations.json on data clear",
}

# Generic cache writers may be reached only from their source-backed adapter, never a new conversation store.
CACHE_CALLERS = {
    "cacheDrawnPage": {"agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/DrawnPages.kt"},
    "restoreDrawnPage": {
        "agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/DrawnPages.kt",
        "agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/PageLog.kt",
    },
    "saveDrawnPage": {
        "agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/DrawnPages.kt",
        "agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/PageToolProvider.kt",
    },
}


def strip_strings_and_line_comment(line: str) -> str:
    """Roughly strip quoted string contents and // comments for brace depth tracking."""
    out = []
    i = 0
    in_str = False
    while i < len(line):
        ch = line[i]
        if not in_str and ch == "/" and i + 1 < len(line) and line[i + 1] == "/":
            break
        if ch == "\\" and in_str:
            i += 2
            continue
        if ch == '"':
            in_str = not in_str
            i += 1
            continue
        if not in_str:
            out.append(ch)
        i += 1
    return "".join(out)


class _ScopeTracker:
    """Tracks the enclosing Kotlin/Java function or property name for each line."""

    def __init__(self) -> None:
        self.brace_depth = 0
        self.fn_stack: list[tuple[str, int, bool]] = []
        self.pending_fn: tuple[str, int, int] | None = None
        self.prop_scope: tuple[str, int] | None = None

    def _pop_expression_fns(self) -> None:
        while self.fn_stack and not self.fn_stack[-1][2] and self.fn_stack[-1][1] >= self.brace_depth:
            self.fn_stack.pop()

    def _resolve_body_kind(self, fn_name: str, fn_depth: int, snippet: str) -> tuple[str, int, int] | None:
        eq_pos = snippet.find("=")
        brace_pos = snippet.find("{")
        if eq_pos >= 0 and (brace_pos < 0 or eq_pos < brace_pos):
            self.fn_stack.append((fn_name, fn_depth, False))
            return None
        if brace_pos >= 0:
            self.fn_stack.append((fn_name, fn_depth, True))
            return None
        return (fn_name, fn_depth, -1)

    def _advance_pending(self, code: str) -> None:
        fn_name, fn_depth, p_depth = self.pending_fn  # type: ignore[misc]
        if p_depth == -1:
            self.pending_fn = self._resolve_body_kind(fn_name, fn_depth, code)
            return
        start_idx = code.find("(") if p_depth == 0 else 0
        if start_idx < 0:
            return
        for idx in range(start_idx, len(code)):
            if code[idx] == "(":
                p_depth += 1
            elif code[idx] == ")":
                p_depth -= 1
                if p_depth == 0:
                    self.pending_fn = self._resolve_body_kind(fn_name, fn_depth, code[idx + 1:])
                    return
        self.pending_fn = (fn_name, fn_depth, p_depth)

    def enter_line(self, raw: str, line: str, code: str) -> str:
        fm = FUNC_RE.match(raw)
        if fm:
            self._pop_expression_fns()
            self.prop_scope = None
            self.pending_fn = (fm.group(1), self.brace_depth, 0)
        elif self.pending_fn is None and (not self.fn_stack or not self.fn_stack[-1][2]):
            pm = PROP_RE.match(raw)
            if pm:
                self._pop_expression_fns()
                self.prop_scope = (pm.group(1), self.brace_depth)
        if self.pending_fn is not None:
            self._advance_pending(code)
        if line.startswith("import "):
            return "<import>"
        if self.pending_fn is not None:
            return self.pending_fn[0]
        if self.fn_stack:
            return self.fn_stack[-1][0]
        return self.prop_scope[0] if self.prop_scope is not None else "<top>"

    def exit_line(self, code: str) -> None:
        self.brace_depth = max(0, self.brace_depth + code.count("{") - code.count("}"))
        while self.fn_stack and self.fn_stack[-1][2] and self.brace_depth <= self.fn_stack[-1][1]:
            self.fn_stack.pop()
        if self.pending_fn is not None and self.brace_depth < self.pending_fn[1]:
            self.pending_fn = None
        if self.prop_scope is not None and self.brace_depth < self.prop_scope[1]:
            self.prop_scope = None


def _strip_block_comments(line: str, in_comment: bool) -> tuple[str, bool]:
    if in_comment:
        if "*/" not in line:
            return "", True
        line = line.split("*/", 1)[1].strip()
        in_comment = False
    if line.startswith("/*"):
        if "*/" not in line:
            return "", True
        line = line.split("*/", 1)[1].strip()
    return line, in_comment


def _check_line(
    relative: str, key: str, number: int, scope: str, line: str, file_rules: dict[str, tuple[str, set[str]]]
) -> list[str]:
    errors = []
    if (key, scope) not in NAME_EXCEPTIONS and any(name in line for name in OLD_NAMES):
        errors.append(f"{relative}:{number} ({scope}): legacy conversation filename outside approved cleanup")
    matches = FILE_IO.findall(line)
    if matches:
        allowed = file_rules.get(scope, ("", set()))[1]
        disallowed = [m for m in matches if m not in allowed]
        if disallowed:
            errors.append(
                f"{relative}:{number} ({scope}): unreviewed I/O {sorted(set(disallowed))} must use PluginFacts"
            )
    for helper, callers in CACHE_CALLERS.items():
        if re.search(rf"\b{helper}\b", line) and key not in callers:
            errors.append(f"{relative}:{number} ({scope}): cache writer {helper} is restricted to its reviewed callers")
    return errors


def problems(path: Path, text: str) -> list[str]:
    if not is_production(path):
        return []
    relative = path.relative_to(ROOT).as_posix()
    key = relative.removeprefix("plugins/")
    file_rules = FUNCTION_EXCEPTIONS.get(key, {})
    errors: list[str] = []
    in_comment = False
    tracker = _ScopeTracker()

    for number, raw in enumerate(text.splitlines(), 1):
        line, in_comment = _strip_block_comments(raw.strip(), in_comment)
        if not line or line.startswith("//"):
            continue
        code = strip_strings_and_line_comment(line)
        scope = tracker.enter_line(raw, line, code)
        errors.extend(_check_line(relative, key, number, scope, line, file_rules))
        tracker.exit_line(code)
    return errors


def is_production(path: Path) -> bool:
    found = re.search(r"/src/([^/]+)/", path.as_posix())
    if not found:
        return False
    source = found[1]
    test_source = source == "test" or source.endswith("Test") or (source.startswith("test") and source[4:5].isupper())
    return not test_source


def main() -> int:
    sources = sorted(
        path
        for directory in SCAN_DIRS
        for path in (ROOT / directory).rglob("*")
        if path.suffix in {".kt", ".java"} and is_production(path)
    )
    errors = [error for path in sources for error in problems(path, path.read_text())]
    for error in errors:
        print(f"[FAIL] {error}")
    if not errors:
        print(
            f"[OK] {len(sources)} production sources across {len(SCAN_DIRS)} modules use the log "
            f"or a function-scoped configuration/credential/cache exception."
        )
    return bool(errors)


if __name__ == "__main__":
    sys.exit(main())
