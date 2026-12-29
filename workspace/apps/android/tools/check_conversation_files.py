#!/usr/bin/env python3
"""Bothy's conversation state must live in the SDK log; configuration, credentials, and reviewed caches are ClassName.funcName-scoped."""
import os
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
SCAN_DIRS = (
    "plugins",
    "bothy-server",
    "bothy-mobile-core",
    "bothy-mobile-server",
    "bothy-client",
    "bothy-ui",
    "bothy-ios-framework",
    "bothy-mobile-android",
    "bothy-app",
    "bothy-voice",
    "bothy-llm",
    "bothy-playground",
)

OLD_NAMES = (
    "turns.jsonl", '"meta.json"', ".history.json", ".thread.json", "loop-history.json",
    "usage-ledger.json", "subagents.jsonl", "a2a-delegations.json",
)

FILE_IO = re.compile(
    r"\b(?:FileInputStream|FileOutputStream|FileReader|FileWriter|PrintWriter|RandomAccessFile|FileChannel|Files|AtomicFile|"
    r"EncryptedSharedPreferences|getDefaultSharedPreferences|PreferenceManager|DataStore|preferencesDataStore|dataStoreFile|RoomDatabase)\b|"
    r"\bMediaRecorder\s*\(|\bMediaMuxer\s*\(|\bsetOutputFile\s*\(|"
    r"\bParcelFileDescriptor\s*\.\s*open\s*\((?![^)]*MODE_READ_ONLY\s*\))|"
    r"\bopenAssetFileDescriptor\s*\((?![^)]*,\s*\"r\"\s*\))|"
    r"\.\s*(?:redirectOutput|redirectError)\s*\(|"
    r"\bDownloadManager\s*\.\s*Request\s*\(|\bsetDestination(?:Uri|InExternalFilesDir|InExternalPublicDir)\s*\(|"
    r"\bRoom\s*\.\s*(?:databaseBuilder|inMemoryDatabaseBuilder)\b|"
    r"java\.nio\.file\.\*|java\.sql|android\.database|androidx\.room|androidx\.datastore|kotlin\.io\.path\b|"
    r"okio\.(?:FileSystem|Okio)\b|FileSystem\.SYSTEM\b|\bOkio\s*\.\s*(?:sink|source|appendingSink)\b|"
    r"\.\s*(?:sink|source|appendingSink)\s*\(|"
    r"\bFile\s*\.\s*createTempFile\s*\(|"
    r"\b(?:readText|readBytes|readLines|writeText|appendText|writeBytes|appendBytes|appendLines|writeLines|inputStream|outputStream|"
    r"bufferedReader|bufferedWriter|printWriter|writeReliabilityText|saveFileAtomically|readTextOrNull|readLinesOrEmpty|"
    r"SharedPreferences|getSharedPreferences|openFileInput|openFileOutput|openOutputStream|openOrCreateDatabase|"
    r"createNewFile|copyTo|copyRecursively|renameTo|synthesizeToFile)\b|"
    r"\bopenFileDescriptor\s*\((?![^)]*,\s*\"r\"\s*\))|"
    r"\.\s*(?:reader|writer|printWriter)\s*\(|::\s*(?:reader|writer|printWriter)\b|kotlin\.io\.(?:reader|writer|printWriter)\b|"
    r"\.\s*edit\s*(?:\(\s*\)|\{)"
)

PREF_PUT_RE = re.compile(r"\b(?:putString|putStringSet|putInt|putLong|putFloat|putBoolean)\s*\(")
PATH_WRITE_RE = re.compile(r"\.\s*(?:createFile|createTempFile|moveTo)\s*\(")
NIO_IMPORT_RE = re.compile(r"\b(?:kotlin\.io\.path|java\.nio\.file)\b")
PREFS_CONTEXT_RE = re.compile(r"\b(?:SharedPreferences|getSharedPreferences|PreferenceManager|EncryptedSharedPreferences)\b|\.\s*edit\s*(?:\(\s*\)|\{)")

TYPE_RE = re.compile(
    r"^\s*(?:(?:public|private|internal|protected|open|final|abstract|sealed|data|inner|value|enum|annotation|expect|actual|static)\s+)*"
    r"(?:(?:companion\s+)?object|class|interface)\s*(?:(\w+))?"
)
FUNC_RE = re.compile(
    r"^\s*(?:@\w+(?:\([^)]*\))?\s+)*"
    r"(?:(?:public|private|internal|protected|override|inline|suspend|operator|infix|tailrec|open|final|actual|expect|synchronized)\s+)*"
    r"fun\s+(?:<[^>]+>\s*)?(?:[\w.<>?]+\.)?(\w+)\s*\("
)
PROP_RE = re.compile(
    r"^\s*(?:(?:public|private|internal|protected|override|const|lateinit|open|final)\s+)*"
    r"(?:val|var)\s+(?:[\w.<>?]+\.)?(\w+)\b"
)


def _normalize_match(match: str) -> str:
    stripped = match.strip()
    if re.fullmatch(r"\.\s*edit\s*(?:\(\s*\)|\{)", stripped):
        return ".edit"
    if stripped.startswith("openFileDescriptor"):
        return "openFileDescriptor"
    if stripped.startswith("openAssetFileDescriptor"):
        return "openAssetFileDescriptor"
    if stripped.startswith("ParcelFileDescriptor"):
        return "ParcelFileDescriptor.open"
    if re.fullmatch(r"\.\s*(?:redirectOutput|redirectError)\s*\(", stripped):
        return stripped.rstrip("(").strip()
    if stripped.startswith("MediaMuxer"):
        return "MediaMuxer"
    if stripped.startswith("DownloadManager"):
        return "DownloadManager.Request"
    if stripped.startswith("setDestination"):
        return stripped.rstrip("(").strip()
    if re.fullmatch(r"File\s*\.\s*createTempFile\s*\(", stripped):
        return "File.createTempFile"
    if re.fullmatch(r"MediaRecorder\s*\(", stripped):
        return "MediaRecorder"
    if re.fullmatch(r"setOutputFile\s*\(", stripped):
        return "setOutputFile"
    return stripped


# ClassName.funcName-scoped exemptions only (top-level functions use bare funcName; never whole-file).
# Structure: { relative_file_key: { scope_name: (reason, set_of_ops) } }
# "<import>" permits only explicit import lines of reviewed APIs; "<top>" is only for top-level declarations if needed.
FUNCTION_EXCEPTIONS: dict[str, dict[str, tuple[str, set[str]]]] = {
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aClientConsole.kt": {
        "A2aClientConsole.isEnabled": ("read external-agent client-mode toggle preference", {"getSharedPreferences"}),
        "A2aClientConsole.isSpeakingExternal": ("read external-agent speech toggle preference", {"getSharedPreferences"}),
        "A2aClientConsole.setEnabled": ("persist external-agent client-mode toggle preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "A2aClientConsole.setSpeakExternal": ("persist external-agent speech toggle preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
    },
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aModuleConfig.kt": {
        "<import>": ("SharedPreferences import for remote agent profiles", {"SharedPreferences"}),
        "A2aModuleConfig.load": ("load shipped and user remote agent profiles", {"bufferedReader", "getSharedPreferences", "readText"}),
        "A2aModuleConfig.hasEnabledProfiles": ("check enabled remote agent profiles preference", {"getSharedPreferences"}),
        "A2aModuleConfig.setEnabledProfiles": ("save enabled remote agent profile ids", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "A2aModuleConfig.saveUserProfile": ("save user-configured remote agent profile", {"getSharedPreferences"}),
        "A2aModuleConfig.deleteUserProfile": ("delete user-configured remote agent profile", {"getSharedPreferences"}),
        "migrateLegacySelection": ("migrate legacy remote agent selection preference", {"SharedPreferences", ".edit", "SharedPreferences.put"}),
        "readUserProfiles": ("read user-configured remote agent profiles from preferences", {"SharedPreferences"}),
        "writeUserProfiles": ("write user-configured remote agent profiles to preferences", {"SharedPreferences", ".edit", "SharedPreferences.put"}),
    },
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aServerManager.kt": {
        "A2aServerManager.serverToken": ("read/create local A2A server auth token under no_backup", {"AtomicFile", "readText"}),
    },
    "agent-app-a2a/src/main/java/cc/noharry/agent/appserver/a2a/A2aTokens.kt": {
        "A2aTokens.read": ("read remote agent auth token credential", {"readText"}),
        "A2aTokens.save": ("persist remote agent auth token credential", {"writeText"}),
    },
    "agent-app-images/src/main/java/cc/noharry/agent/appserver/image/ImageGenerator.kt": {
        "saveGeneratedImage": ("write settings/debug test image preview cache", {"writeBytes"}),
    },
    "agent-app-images/src/main/java/cc/noharry/agent/appserver/image/ImageModelConfig.kt": {
        "loadImageModelConfig": ("load image model settings from preferences", {"getSharedPreferences"}),
        "loadImageModelKey": ("read image model API key credential", {"readText"}),
        "saveImageModelConfig": ("save image model settings and API key credential", {"getSharedPreferences", ".edit", "SharedPreferences.put", "writeText"}),
        "seedEmbeddedImageModel": ("seed build-provided image model config once", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
    },
    "agent-app-images/src/main/java/cc/noharry/agent/appserver/image/LoggedImages.kt": {
        "readStoredPicture": ("read generated preview picture bytes from app files cache", {"readBytes"}),
    },
    "agent-app-memory/src/main/java/cc/noharry/agent/appserver/memory/UserMemory.kt": {
        "<import>": ("FileOutputStream import for atomic user memory book writer", {"FileOutputStream"}),
        "UserMemoryBook.load": ("read user memory book (not conversation state)", {"readText"}),
        "UserMemoryBook.save": ("atomically save user memory book (not conversation state)", {"saveFileAtomically"}),
        "saveFileAtomically": ("atomically save user memory book file", {"saveFileAtomically", "FileOutputStream", "renameTo"}),
        "setAsideUnreadable": ("quarantine unreadable user memory book file", {"renameTo"}),
        "userMemoryEnabled": ("read user memory feature toggle preference", {"getSharedPreferences"}),
        "setUserMemoryEnabled": ("persist user memory feature toggle preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
    },
    "agent-app-pages/src/main/java/cc/noharry/agent/appserver/pages/DrawnPages.kt": {
        "<import>": ("FileOutputStream import for rebuildable HTML page cache", {"FileOutputStream"}),
        "cacheDrawnPage": ("atomically write rebuildable HTML page cache", {"FileOutputStream", "renameTo"}),
        "readDrawnPage": ("read rebuildable HTML page cache", {"readText"}),
    },
    "agent-app-plans/src/main/java/cc/noharry/agent/appserver/plans/PlanActions.kt": {
        "AutomationPolicy.load": ("read shipped and local automation policy asset/config", {"bufferedReader", "readText"}),
    },
    "agent-app-plans/src/main/java/cc/noharry/agent/appserver/plans/PlanLedger.kt": {
        "PlanLedger.readInitial": ("read scheduled-plan ledger snapshot (configuration state, not conversation log)", {"readText"}),
    },
    "agent-app-plans/src/main/java/cc/noharry/agent/appserver/plans/PlanSupport.kt": {
        "savePlanFileAtomically": ("atomically save scheduled-plan ledger snapshot", {"writeText", "renameTo"}),
    },
    "agent-device-capabilities/src/main/kotlin/cc/noharry/agent/device/appserver/DeviceToolsPlugin.kt": {
        "isDeviceToolServerEnabled": ("read device tool server toggle preference", {"getSharedPreferences"}),
        "setDeviceToolServerEnabled": ("persist device tool server toggle preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
    },
    "bothy-app/src/main/java/cc/noharry/bothy/app/console/AppLanguage.kt": {
        "AppLanguages.prefs": ("open app language preferences", {"getSharedPreferences"}),
        "AppLanguages.set": ("persist selected app language", {".edit", "SharedPreferences.put"}),
    },
    "bothy-app/src/main/java/cc/noharry/bothy/app/console/ConsoleAppearance.kt": {
        "ConsoleAppearance.prefs": ("open console appearance preferences", {"getSharedPreferences"}),
        "ConsoleAppearance.load": ("read/migrate console appearance theme preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "ConsoleAppearance.set": ("persist console appearance theme preference", {".edit", "SharedPreferences.put"}),
    },
    "bothy-app/src/main/java/cc/noharry/bothy/app/console/DisplaySettings.kt": {
        "DisplaySettings.prefs": ("open display settings preferences", {"getSharedPreferences"}),
        "DisplaySettings.setShowThinking": ("persist show-thinking toggle preference", {".edit", "SharedPreferences.put"}),
    },
    "bothy-app/src/main/java/cc/noharry/bothy/app/console/FrontEnd.kt": {
        "FrontEnd.prefs": ("open frontend layout preferences", {"getSharedPreferences"}),
        "FrontEnd.set": ("persist frontend layout preference", {".edit", "SharedPreferences.put"}),
    },
    "bothy-app/src/main/java/cc/noharry/bothy/app/overlay/OverlaySpot.kt": {
        "bubbleSpot": ("read overlay bubble position preference", {"getSharedPreferences"}),
        "saveBubbleSpot": ("persist overlay bubble position preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
    },
    "bothy-client/src/androidMain/kotlin/cc/noharry/bothy/client/state/AppPreferences.android.kt": {
        "<import>": ("SharedPreferences import for client UI-only preferences", {"SharedPreferences"}),
        "AndroidPreferencesContext.sharedPreferences": ("open client UI-only preferences", {"SharedPreferences", "getSharedPreferences"}),
        "AndroidPreferencesStorage.prefs": ("open client UI-only preferences", {"SharedPreferences"}),
        "AndroidPreferencesStorage.putString": ("persist client UI-only string preference (theme/language/transport/last selection)", {".edit", "SharedPreferences.put"}),
        "AndroidPreferencesStorage.putInt": ("persist client UI-only int preference (TCP port)", {".edit", "SharedPreferences.put"}),
        "AndroidPreferencesStorage.remove": ("clear client UI-only preference key", {".edit"}),
    },
    "bothy-llm/src/main/kotlin/cc/noharry/bothy/llm/LlamaServer.kt": {
        "pumpLines": ("read local llama-server child process stdout/stderr stream", {"bufferedReader"}),
        "LlamaServer.readOutput": ("attach to local llama-server child process output stream", {"inputStream"}),
    },
    "bothy-llm/src/main/kotlin/cc/noharry/bothy/llm/ModelDownloader.kt": {
        "<import>": ("FileOutputStream import for GGUF model download", {"FileOutputStream"}),
        "ModelDownloader.download": ("atomically commit downloaded GGUF model weight and sha256 stamp", {"renameTo", "writeText"}),
        "ModelDownloader.fetchFrom": ("stream downloaded GGUF model weight bytes to partial file", {"FileOutputStream", "inputStream"}),
        "ModelDownloader.isReady": ("check GGUF model sha256 stamp file", {"readTextOrNull"}),
        "readTextOrNull": ("read GGUF model sha256 stamp file", {"readText", "readTextOrNull"}),
        "sha256": ("compute sha256 hash of downloaded GGUF model weight file", {"inputStream"}),
    },
    "bothy-mobile-core/src/androidMain/kotlin/cc/noharry/bothy/mobile/core/MobileWebFetchTransport.android.kt": {
        "executeAndroidWebFetch": ("read HTTP response body stream for mobile web_fetch", {"inputStream"}),
    },
    "bothy-mobile-core/src/commonMain/kotlin/cc/noharry/bothy/mobile/core/MobileConfigStorage.kt": {
        "MobileRawFileStore.readBytes": ("config byte reader contract for non-secret mobile-config.json", {"readBytes"}),
        "MobileRawFileStore.writeBytes": ("config byte writer contract for non-secret mobile-config.json", {"writeBytes"}),
        "MobileConfigPersistence.readConfigBytes": ("read non-secret mobile-config.json and re-hydrate API keys from secret store", {"readBytes"}),
        "MobileConfigPersistence.writeConfigBytes": ("strip API keys into secret store and write non-secret mobile-config.json", {"writeBytes"}),
    },
    "bothy-mobile-core/src/iosMain/kotlin/cc/noharry/bothy/mobile/core/ios/BothyIosMobileBridge.kt": {
        "IosRawFileStore.readBytes": ("read non-secret mobile-config.json bytes on iOS", {"readBytes"}),
        "IosRawFileStore.writeBytes": ("atomically write non-secret mobile-config.json bytes on iOS", {"writeBytes"}),
    },
    "bothy-mobile-core/src/jvmMain/kotlin/cc/noharry/bothy/mobile/core/MobileWebFetchTransport.jvm.kt": {
        "executeJvmWebFetch": ("read HTTP response body stream for mobile web_fetch", {"inputStream"}),
    },
    "bothy-mobile-server/src/main/kotlin/cc/noharry/bothy/mobile/server/MobileServerConfig.kt": {
        "AndroidRawConfigFileStore.readBytes": ("read non-secret bothy-mobile-config.json bytes", {"readBytes"}),
        "AndroidRawConfigFileStore.writeBytes": ("atomically write non-secret bothy-mobile-config.json bytes", {"writeBytes", "renameTo"}),
        "AndroidNoBackupSecretStore.getString": ("read mobile provider API key credential under noBackupFilesDir", {"readText"}),
        "AndroidNoBackupSecretStore.putString": ("atomically persist mobile provider API key credential under noBackupFilesDir", {"writeText", "renameTo"}),
    },
    "bothy-playground/src/main/java/cc/noharry/bothy/playground/PlaygroundLanguage.kt": {
        "AppLanguages.prefs": ("open playground language preferences", {"getSharedPreferences"}),
        "AppLanguages.set": ("persist playground language preference", {".edit", "SharedPreferences.put"}),
    },
    "bothy-playground/src/main/java/cc/noharry/bothy/playground/headunit/HeadUnitMode.kt": {
        "HeadUnitModes.load": ("load playground head-unit mode preference", {"getSharedPreferences"}),
        "HeadUnitModes.set": ("persist playground head-unit mode preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
    },
    "bothy-playground/src/main/java/cc/noharry/bothy/playground/headunit/KeylessWeather.kt": {
        "KeylessWeather.fetch": ("read HTTP response body stream from weather API", {"bufferedReader", "inputStream", "readText"}),
    },
    "bothy-playground/src/main/java/cc/noharry/bothy/playground/nav/AMapNavEngine.kt": {
        "AMapNavEngine.prefs": ("open AMap SDK navigation preferences", {"getSharedPreferences"}),
        "AMapNavEngine.demoStart": ("persist playground demo-start toggle preference", {".edit", "SharedPreferences.put"}),
        "AMapPrivacy.agreed": ("read AMap SDK privacy consent preference", {"getSharedPreferences"}),
        "AMapPrivacy.agree": ("persist AMap SDK privacy consent preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "AMapNavEngine.ensureStarted": ("persist AMap SDK consent state on startup", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
    },
    "bothy-playground/src/main/java/cc/noharry/bothy/playground/nav/AmapKey.kt": {
        "AmapKey.saved": ("read AMap API key credential", {"readText"}),
        "AmapKey.save": ("persist AMap API key credential", {"writeText"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/TextBroadcastReceiver.kt": {
        "TextBroadcastReceiver.recordedWords": ("read adb debug audio/image test fixture bytes", {"readBytes"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/mcp/BothyMcpStore.kt": {
        "McpSecrets.readAll": ("read MCP server credentials under noBackupFilesDir", {"readText"}),
        "McpSecrets.writeAll": ("atomically persist MCP server credentials under noBackupFilesDir", {"writeText", "renameTo", "readText"}),
        "loadMcpServers": ("read configured MCP server list from preferences", {"getSharedPreferences"}),
        "loadMcpProviders": ("read MCP provider toggle preferences", {"getSharedPreferences"}),
        "setMcpServerEnabled": ("persist MCP provider toggle preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "writeMcpServers": ("persist configured MCP server list to preferences", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/mcp/Connectors.kt": {
        "ConnectorController.prefs": ("open connector pairing configuration preferences", {"getSharedPreferences"}),
        "ConnectorController.connect": ("persist connector endpoint configuration", {".edit", "SharedPreferences.put"}),
        "ConnectorController.connectAppLocked": ("persist connector pairing state", {".edit", "SharedPreferences.put"}),
        "ConnectorController.disconnectLocked": ("clear connector pairing preferences on disconnect", {".edit"}),
        "ConnectorController.forget": ("clear connector pairing preferences on disconnect", {".edit"}),
        "ConnectorController.record": ("persist connector status metadata", {".edit", "SharedPreferences.put"}),
        "ConnectorController.refreshLocked": ("persist refreshed connector metadata", {".edit", "SharedPreferences.put"}),
        "ConnectorController.savePairing": ("persist connector pairing configuration", {".edit", "SharedPreferences.put"}),
        "ConnectorController.signIn": ("persist connector sign-in metadata", {".edit", "SharedPreferences.put"}),
        "ConnectorController.signOut": ("clear connector sign-in preferences on sign-out", {".edit"}),
        "ConnectorController.test": ("persist connector test status", {".edit", "SharedPreferences.put"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/model/BothyHttpSupport.kt": {
        "BothyHttpSupport.BothyOkHttpTransport.stream": ("stream HTTP response body from OkHttp transport", {".source("}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/model/BothyProviderConfig.kt": {
        "ProviderConfig.load": ("load provider profile configuration preferences", {"getSharedPreferences"}),
        "ProviderConfig.selectProfile": ("persist active provider profile preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "ProviderConfig.setStream": ("persist provider streaming toggle preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "ProviderConfig.readLegacyPrefSecrets": ("read legacy provider API key credentials from preferences", {"SharedPreferences"}),
        "ProviderConfig.readCustomProfiles": ("read user-defined provider profiles from preferences", {"getSharedPreferences"}),
        "ProviderConfig.writeCustomProfiles": ("persist sanitized user-defined provider profiles to preferences", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "ProviderConfig.readOverrides": ("read provider profile overrides from preferences", {"getSharedPreferences"}),
        "ProviderConfig.writeOverrides": ("persist provider profile overrides to preferences", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "ProviderConfig.readSecrets": ("read provider API key credentials under noBackupFilesDir", {"readText"}),
        "ProviderConfig.writeSecretsFile": ("atomically persist provider API key credentials under noBackupFilesDir", {"writeText", "renameTo", "readText"}),
        "saveContextWindow": ("persist per-model context window preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "SearchBackend.set": ("persist search backend preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "SearchBackend.usesApi": ("read search backend preference", {"getSharedPreferences"}),
        "FetchFallback.set": ("persist web fetch fallback preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "FetchFallback.enabled": ("read web fetch fallback preference", {"getSharedPreferences"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/server/BothyHostRoutes.kt": {
        "BothyHostRoutes.installMcpAndCapabilityRoutes": ("read packaged skill markdown asset for settings viewer", {"bufferedReader", "readText"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/server/OnboardingRoutes.kt": {
        "<import>": ("SharedPreferences import for onboarding flag", {"SharedPreferences"}),
        "Onboarding.prefs": ("open onboarding preferences", {"getSharedPreferences"}),
        "Onboarding.needed": ("read/migrate onboarding completion flag", {".edit", "SharedPreferences.put"}),
        "Onboarding.finish": ("mark onboarding complete", {".edit", "SharedPreferences.put"}),
        "Onboarding.recheck": ("read/update onboarding recheck flag", {"SharedPreferences", ".edit", "SharedPreferences.put"}),
        "Onboarding.recheckModel": ("update onboarding recheck flag", {".edit", "SharedPreferences.put"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/server/StoredNames.kt": {
        "<import>": ("SharedPreferences import for app rename migration", {"SharedPreferences"}),
        "StoredNames.moveConversations": ("one-time package rename migration of storage root", {"renameTo"}),
        "StoredNames.movePreferences": ("one-time package rename migration of preferences", {"getSharedPreferences", ".edit"}),
        "StoredNames.put": ("copy preference value during one-time package rename migration", {"SharedPreferences", "SharedPreferences.put"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/tools/BothySkillsSupport.kt": {
        "loadSubagentSettings": ("load subagent settings from preferences", {"getSharedPreferences"}),
        "saveSubagentSettings": ("persist subagent settings to preferences", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "loadSubagentKinds": ("load subagent kind overrides from preferences", {"getSharedPreferences"}),
        "saveSubagentKind": ("persist subagent kind overrides to preferences", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/tools/BothyWorkspacePlugin.kt": {
        "loadBothyBasicTools": ("load basic workspace tool toggle preferences", {"getSharedPreferences"}),
        "setBothyBasicTool": ("persist basic workspace tool toggle preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "enabledBothyBasicToolNames": ("read enabled basic workspace tool preferences", {"getSharedPreferences"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/tools/PlaygroundTool.kt": {
        "PlaygroundMode.prefs": ("open playground mode preference", {"getSharedPreferences"}),
        "PlaygroundMode.report": ("persist playground real-navigation mode toggle", {".edit", "SharedPreferences.put"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/tools/ToolCatalogCheck.kt": {
        "countPackagedToolsJson": ("read packaged mcp/tools.json asset for tool catalog health check", {"bufferedReader", "readText"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/JevConfig.kt": {
        "loadJevConfig": ("load Jev voice judge configuration preferences", {"getSharedPreferences"}),
        "loadJevKey": ("read Jev API key credential", {"readText"}),
        "saveJevConfig": ("save Jev configuration and API key credential", {"getSharedPreferences", ".edit", "SharedPreferences.put", "writeText"}),
        "seedEmbeddedJev": ("seed build-provided Jev config and key once", {"getSharedPreferences", ".edit", "SharedPreferences.put", "writeText"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/ScreenLanguage.kt": {
        "ScreenLanguage.wrap": ("read app language preference for localized voice prompts", {"getSharedPreferences"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/VoiceConfig.kt": {
        "loadVoiceConfig": ("load voice recognizer configuration preferences and drop legacy keep_voice_history key", {"getSharedPreferences", ".edit"}),
        "saveVoiceConfig": ("save voice recognizer configuration and API key", {"getSharedPreferences", ".edit", "SharedPreferences.put", "writeText"}),
        "loadDashscopeKey": ("read DashScope ASR API key credential", {"readText"}),
        "saveOverlayWake": ("persist overlay wake toggle preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "saveWakeSensitivity": ("persist wake sensitivity preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "migrateOverlayWakeDefault": ("one-time migration of overlay wake default preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "wakeMigrationNotice": ("read wake migration notice flag", {"getSharedPreferences"}),
        "clearWakeMigrationNotice": ("clear wake migration notice flag", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "seedEmbeddedVoice": ("seed build-provided DashScope ASR config once", {"getSharedPreferences", ".edit", "SharedPreferences.put", "writeText"}),
        "seedEmbeddedVoice.seed": ("local helper inside seedEmbeddedVoice for build-provided DashScope ASR config", {"SharedPreferences.put"}),
        "dashScopeVocabulary": ("cache DashScope hotword vocabulary id in preferences", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "double": ("read float/double threshold from voice SharedPreferences", {"SharedPreferences"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/VoiceUsageStore.kt": {
        "VoiceUsageStore.readLocked": ("D11 peripheral daily voice-model usage counters (voice.judge/realtime/ack), outside SessionStore (.flog) and never conversation content", {"readText"}),
        "VoiceUsageStore.writeLocked": ("D11 peripheral daily voice-model usage counters (voice.judge/realtime/ack), outside SessionStore (.flog) and never conversation content", {"writeText", "renameTo"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/WakeAck.kt": {
        "WakeAck.packaged": ("read packaged wake-ack WAV asset bytes", {"readBytes"}),
        "WakeAck.synthesized": ("cache synthesized wake-ack WAV audio clip under no_backup", {"readBytes", "writeBytes", "renameTo"}),
        "isUsableWakeAckFile": ("validate cached wake-ack WAV audio clip size/header", {"readBytes"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/WakeWord.kt": {
        "WakeWord.callerLevelDb": ("read calibrated wake loudness level preference", {"getSharedPreferences"}),
        "WakeWord.setCallerLevelDb": ("persist calibrated wake loudness level preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "WakeWord.heard": ("check wake loudness preference on wake detection", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/realtime/DoubaoRealtime.kt": {
        "loadRealtimeConfig": ("load Doubao realtime voice configuration preferences", {"getSharedPreferences"}),
        "saveRealtimeConfig": ("save Doubao realtime voice configuration preferences", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/tts/DoubaoTts.kt": {
        "loadDoubaoTtsKey": ("read Doubao TTS API key credential", {"readText"}),
        "saveDoubaoTtsKey": ("persist Doubao TTS API key credential", {"writeText"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/tts/SystemTts.kt": {
        "SystemTts.synthesize": ("synthesize temporary system TTS WAV file in cacheDir", {"synthesizeToFile", "readBytes"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/tts/TtsAnnouncer.kt": {
        "AndroidTtsPlayer.writeAudioFile": ("write temporary WAV playback buffer in cacheDir", {"File.createTempFile", "writeBytes"}),
    },
    "bothy-server/src/main/java/cc/noharry/bothy/server/voice/tts/TtsConfig.kt": {
        "loadTtsKey": ("read TTS API key credential", {"readText"}),
        "saveTtsKey": ("persist TTS API key credential", {"writeText"}),
        "saveTtsChoice": ("persist TTS choice preference", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
        "saveTtsSettings": ("persist TTS settings preferences", {"getSharedPreferences", ".edit", "SharedPreferences.put"}),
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
    """Tracks the enclosing ClassName.funcName (or bare funcName for top-level) for each line."""

    def __init__(self) -> None:
        self.brace_depth = 0
        self.type_stack: list[tuple[str, int]] = []
        # (type_name, header_brace_depth, paren_depth, seen_paren)
        self.pending_type: tuple[str, int, int, bool] | None = None
        self.fn_stack: list[tuple[str, int, bool]] = []
        self.pending_fn: tuple[str, int, int] | None = None
        self.prop_scope: tuple[str, int] | None = None

    def _qualify(self, name: str) -> str:
        if self.fn_stack:
            return f"{self.fn_stack[-1][0]}.{name}"
        if self.type_stack:
            return f"{'.'.join(t[0] for t in self.type_stack)}.{name}"
        return name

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

    def _advance_pending_type(self, code: str) -> None:
        type_name, depth, p_depth, seen_paren = self.pending_type  # type: ignore[misc]
        for ch in code:
            if ch == "(":
                p_depth += 1
                seen_paren = True
            elif ch == ")":
                p_depth = max(0, p_depth - 1)
            elif ch == "{" and p_depth == 0:
                self.type_stack.append((type_name, depth))
                self.pending_type = None
                return
        self.pending_type = (type_name, depth, p_depth, seen_paren)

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
        # Pop finished expression-body functions and bodiless declarations (e.g. `expect fun`, interface methods)
        # before checking top-level/member declarations.
        if TYPE_RE.match(raw) or FUNC_RE.match(raw) or PROP_RE.match(raw):
            self._pop_expression_fns()
            if self.pending_fn is not None and self.pending_fn[2] == -1:
                self.pending_fn = None
        # Track class/object declarations outside function bodies so nested functions get ClassName.funcName.
        if not self.fn_stack and self.pending_fn is None:
            tm = TYPE_RE.match(raw)
            if tm and (self.pending_type is None or self.pending_type[2] == 0):
                self.prop_scope = None
                type_name = tm.group(1) or "Companion"
                self.pending_type = (type_name, self.brace_depth, 0, False)
                self._advance_pending_type(code[tm.end():])
            elif self.pending_type is not None:
                # If a bodiless declaration (e.g. `data class Foo(val x: Int)`) finished its parens and the next
                # top-level declaration starts with `fun`/`val`/`var`, drop pending_type before matching it.
                if self.pending_type[2] == 0 and (FUNC_RE.match(raw) or PROP_RE.match(raw)):
                    self.pending_type = None
                else:
                    self._advance_pending_type(code)
        # Skip matching constructor parameters (`val x: Int`) while still inside a class's primary constructor parens.
        in_type_ctor = self.pending_type is not None and self.pending_type[2] > 0
        fm = None if in_type_ctor else FUNC_RE.match(raw)
        if fm:
            self._pop_expression_fns()
            self.prop_scope = None
            self.pending_fn = (self._qualify(fm.group(1)), self.brace_depth, 0)
        elif not in_type_ctor and self.pending_fn is None and (not self.fn_stack or not self.fn_stack[-1][2]):
            pm = PROP_RE.match(raw)
            if pm:
                self._pop_expression_fns()
                self.prop_scope = (self._qualify(pm.group(1)), self.brace_depth)
        if self.pending_fn is not None:
            self._advance_pending(code)
        if line.startswith("import "):
            return "<import>"
        if self.pending_fn is not None:
            return self.pending_fn[0]
        if self.fn_stack:
            return self.fn_stack[-1][0]
        if self.prop_scope is not None:
            return self.prop_scope[0]
        return self._qualify("<top>") if self.type_stack else "<top>"

    def exit_line(self, code: str) -> None:
        self.brace_depth = max(0, self.brace_depth + code.count("{") - code.count("}"))
        while self.fn_stack and self.fn_stack[-1][2] and self.brace_depth <= self.fn_stack[-1][1]:
            self.fn_stack.pop()
        if self.pending_fn is not None and self.brace_depth < self.pending_fn[1]:
            self.pending_fn = None
        if self.prop_scope is not None and self.brace_depth < self.prop_scope[1]:
            self.prop_scope = None
        while self.type_stack and self.brace_depth <= self.type_stack[-1][1]:
            self.type_stack.pop()
        if self.pending_type is not None and self.brace_depth < self.pending_type[1]:
            self.pending_type = None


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
    relative: str,
    key: str,
    number: int,
    scope: str,
    line: str,
    file_rules: dict[str, tuple[str, set[str]]],
    has_prefs_context: bool,
    has_nio_import: bool,
) -> list[str]:
    errors = []
    if (key, scope) not in NAME_EXCEPTIONS and any(name in line for name in OLD_NAMES):
        errors.append(f"{relative}:{number} ({scope}): legacy conversation filename outside approved cleanup")
    matches = [_normalize_match(m) for m in FILE_IO.findall(line)]
    if has_prefs_context and PREF_PUT_RE.search(line):
        matches.append("SharedPreferences.put")
    if has_nio_import:
        matches.extend(m.strip() for m in PATH_WRITE_RE.findall(line))
    if matches:
        allowed = file_rules.get(scope, ("", set()))[1]
        disallowed = [m for m in matches if m not in allowed]
        if disallowed:
            errors.append(
                f"{relative}:{number} ({scope}): unreviewed I/O {sorted(set(disallowed))} must use SessionStore (.flog) or a reviewed exception"
            )
    for helper, callers in CACHE_CALLERS.items():
        if re.search(rf"\b{helper}\b", line) and key not in callers:
            errors.append(f"{relative}:{number} ({scope}): cache writer {helper} is restricted to its reviewed callers")
    return errors


def _relative_key(path: Path) -> str:
    resolved_root = ROOT.resolve()
    resolved_path = path.resolve()
    try:
        return resolved_path.relative_to(resolved_root).as_posix()
    except ValueError:
        return Path(os.path.relpath(resolved_path, resolved_root)).as_posix()


def problems(path: Path, text: str) -> list[str]:
    if not is_production(path):
        return []
    relative = _relative_key(path)
    key = relative.removeprefix("plugins/")
    file_rules = FUNCTION_EXCEPTIONS.get(key, {})
    parsed_lines: list[tuple[int, str, str, str]] = []
    in_comment = False
    for number, raw in enumerate(text.splitlines(), 1):
        line, in_comment = _strip_block_comments(raw.strip(), in_comment)
        if not line or line.startswith("//"):
            continue
        code = strip_strings_and_line_comment(line)
        parsed_lines.append((number, raw, line, code))
    code_text = "\n".join(code for _, _, _, code in parsed_lines)
    has_prefs_context = bool(PREFS_CONTEXT_RE.search(code_text))
    has_nio_import = bool(NIO_IMPORT_RE.search(code_text))
    errors: list[str] = []
    tracker = _ScopeTracker()

    for number, raw, line, code in parsed_lines:
        scope = tracker.enter_line(raw, line, code)
        errors.extend(_check_line(relative, key, number, scope, line, file_rules, has_prefs_context, has_nio_import))
        tracker.exit_line(code)
    return errors


def is_production(path: Path) -> bool:
    found = re.search(r"/src/([^/]+)/", path.as_posix())
    if not found:
        return False
    source = found[1]
    return not re.match(
        r"(?:test|androidTest|androidUnitTest|androidHostTest|androidInstrumentedTest|"
        r"commonTest|jvmTest|iosTest|iosArm64Test|iosSimulatorArm64Test|"
        r"screenshotTest|testFixtures|unitTest)(?:$|[A-Z])",
        source,
    )


def main() -> int:
    sources = sorted(
        path
        for directory in SCAN_DIRS
        for base in ((ROOT / directory),)
        if base.exists()
        for path in base.rglob("*")
        if path.suffix in {".kt", ".java"} and is_production(path)
    )
    errors = [error for path in sources for error in problems(path, path.read_text())]
    for error in errors:
        print(f"[FAIL] {error}")
    if not errors:
        print(
            f"[OK] {len(sources)} production sources across {len(SCAN_DIRS)} modules use the log "
            f"or a ClassName.funcName-scoped configuration/credential/cache/D11-voice-usage exception."
        )
    return bool(errors)


if __name__ == "__main__":
    sys.exit(main())
