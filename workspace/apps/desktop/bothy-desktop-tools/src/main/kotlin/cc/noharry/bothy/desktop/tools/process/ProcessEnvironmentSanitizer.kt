package cc.noharry.bothy.desktop.tools.process

import java.util.Locale

/**
 * Controls how parent host environment variables are inherited by child processes.
 *
 * - [ALL_MINUS_SECRETS]: Frontier default for local shell commands (aligned with Codex CLI / Gemini CLI) —
 *   inherits host developer toolchain & proxy variables while automatically stripping secret-like keys.
 * - [CORE_ALLOWLIST]: Stricter core OS allowlist used for untrusted/third-party stdio MCP servers.
 */
enum class EnvironmentInheritanceMode {
    ALL_MINUS_SECRETS,
    CORE_ALLOWLIST,
}

/**
 * Builds a deterministic, credential-scrubbed child process environment so host API keys and tokens never
 * accidentally leak into shell commands or untrusted local MCP servers unless explicitly allowlisted.
 */
object ProcessEnvironmentSanitizer {
    private val DEFAULT_BASE_KEYS = setOf(
        "PATH", "HOME", "USER", "LOGNAME", "LANG", "LC_ALL", "LC_CTYPE", "TERM",
        "TMPDIR", "TEMP", "TMP", "SHELL", "JAVA_HOME", "PYTHONPATH", "VIRTUAL_ENV",
        "NODE_PATH", "GOPATH", "CARGO_HOME", "RUSTUP_HOME", "XDG_CACHE_HOME", "XDG_CONFIG_HOME",
    )

    private val WINDOWS_BASE_KEYS = setOf(
        "SYSTEMROOT", "WINDIR", "COMSPEC", "PATHEXT", "USERPROFILE",
        "APPDATA", "LOCALAPPDATA", "HOMEDRIVE", "HOMEPATH",
        "PROGRAMFILES", "PROGRAMFILES(X86)", "PROGRAMDATA",
        "COMMONPROGRAMFILES", "COMMONPROGRAMFILES(X86)",
        "OS", "NUMBER_OF_PROCESSORS", "PROCESSOR_ARCHITECTURE",
        "SYSTEMDRIVE", "POWERSHELL_TELEMETRY_OPTOUT",
        "USERNAME", "COMPUTERNAME", "USERDOMAIN", "PUBLIC",
    )

    private val SECRET_KEY_TOKENS = listOf(
        "API_KEY", "APIKEY", "ACCESS_KEY", "SECRET", "TOKEN", "PASSWORD", "PASSWD", "CREDENTIAL", "PRIVATE_KEY", "AUTH",
    )

    private val SECRET_PREFIXES = listOf(
        "OPENAI_", "ANTHROPIC_", "OLLAMA_", "GEMINI_", "DEEPSEEK_", "AWS_", "GH_", "GITHUB_", "AGENT_API_",
    )

    private val NON_SECRET_EXCEPTIONS = setOf(
        "SSH_AUTH_SOCK", "XAUTHORITY", "ICEAUTHORITY",
    )

    internal fun isWindowsPlatform(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT).contains("win")

    fun buildEnvironment(
        parentEnv: Map<String, String> = System.getenv(),
        allowedParentKeys: Set<String> = emptySet(),
        extraEnv: Map<String, String> = emptyMap(),
        nonInteractiveDefaults: Boolean = true,
        inheritMode: EnvironmentInheritanceMode = EnvironmentInheritanceMode.ALL_MINUS_SECRETS,
        caseInsensitiveKeys: Boolean = isWindowsPlatform(),
    ): Map<String, String> {
        val result = linkedMapOf<String, String>()
        val actualKeyByUpper = if (caseInsensitiveKeys) hashMapOf<String, String>() else null
        val allowedUpper = if (caseInsensitiveKeys) allowedParentKeys.mapTo(HashSet()) { it.uppercase(Locale.ROOT) } else emptySet()
        val baseKeysUpper = if (caseInsensitiveKeys) DEFAULT_BASE_KEYS + WINDOWS_BASE_KEYS else DEFAULT_BASE_KEYS

        for ((key, value) in parentEnv) {
            if (!isValidEntry(key, value)) continue
            val upper = if (caseInsensitiveKeys) key.uppercase(Locale.ROOT) else key
            val explicitlyAllowed = if (caseInsensitiveKeys) upper in allowedUpper else key in allowedParentKeys
            val allowed = when {
                explicitlyAllowed -> true
                looksSensitive(key) -> false
                inheritMode == EnvironmentInheritanceMode.ALL_MINUS_SECRETS -> true
                else -> upper in baseKeysUpper
            }
            if (allowed) putEntry(result, actualKeyByUpper, key, value)
        }
        if (nonInteractiveDefaults) {
            putEntry(result, actualKeyByUpper, "CI", "true", onlyIfAbsent = true)
            putEntry(result, actualKeyByUpper, "PAGER", "cat", onlyIfAbsent = true)
            putEntry(result, actualKeyByUpper, "GIT_PAGER", "cat", onlyIfAbsent = true)
            putEntry(result, actualKeyByUpper, "GIT_TERMINAL_PROMPT", "0", onlyIfAbsent = true)
        }
        for ((key, value) in extraEnv) putEntry(result, actualKeyByUpper, key, value)
        return result
    }

    private fun isValidEntry(key: String, value: String): Boolean =
        key.isNotBlank() && '=' !in key && '\u0000' !in key && '\u0000' !in value

    private fun putEntry(
        result: MutableMap<String, String>,
        actualKeyByUpper: MutableMap<String, String>?,
        key: String,
        value: String,
        onlyIfAbsent: Boolean = false,
    ) {
        if (!isValidEntry(key, value)) return
        if (actualKeyByUpper != null) {
            val upper = key.uppercase(Locale.ROOT)
            val existing = actualKeyByUpper[upper]
            if (onlyIfAbsent && existing != null) return
            if (existing != null && existing != key) result.remove(existing)
            actualKeyByUpper[upper] = key
            result[key] = value
        } else if (onlyIfAbsent) {
            result.putIfAbsent(key, value)
        } else {
            result[key] = value
        }
    }

    fun looksSensitive(key: String): Boolean {
        val upper = key.uppercase(Locale.ROOT)
        if (upper in NON_SECRET_EXCEPTIONS) return false
        return SECRET_KEY_TOKENS.any { it in upper } || SECRET_PREFIXES.any { upper.startsWith(it) }
    }
}
