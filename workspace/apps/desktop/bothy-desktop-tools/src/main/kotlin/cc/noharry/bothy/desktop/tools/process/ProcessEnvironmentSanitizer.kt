package cc.noharry.bothy.desktop.tools.process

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

    private val SECRET_KEY_TOKENS = listOf(
        "API_KEY", "SECRET", "TOKEN", "PASSWORD", "PASSWD", "CREDENTIAL", "PRIVATE_KEY", "AUTH",
    )

    private val SECRET_PREFIXES = listOf(
        "OPENAI_", "ANTHROPIC_", "OLLAMA_", "GEMINI_", "DEEPSEEK_", "AWS_", "GH_", "GITHUB_", "AGENT_API_",
    )

    fun buildEnvironment(
        parentEnv: Map<String, String> = System.getenv(),
        allowedParentKeys: Set<String> = emptySet(),
        extraEnv: Map<String, String> = emptyMap(),
        nonInteractiveDefaults: Boolean = true,
    ): Map<String, String> {
        val result = linkedMapOf<String, String>()
        for ((key, value) in parentEnv) {
            if (key in allowedParentKeys || (key in DEFAULT_BASE_KEYS && !looksSensitive(key))) {
                result[key] = value
            }
        }
        if (nonInteractiveDefaults) {
            result.putIfAbsent("CI", "true")
            result.putIfAbsent("PAGER", "cat")
            result.putIfAbsent("GIT_PAGER", "cat")
            result.putIfAbsent("GIT_TERMINAL_PROMPT", "0")
        }
        for ((key, value) in extraEnv) {
            if (key.isNotBlank() && '\u0000' !in key && '\u0000' !in value) {
                result[key] = value
            }
        }
        return result
    }

    fun looksSensitive(key: String): Boolean {
        val upper = key.uppercase()
        return SECRET_KEY_TOKENS.any { it in upper } || SECRET_PREFIXES.any { upper.startsWith(it) }
    }
}
