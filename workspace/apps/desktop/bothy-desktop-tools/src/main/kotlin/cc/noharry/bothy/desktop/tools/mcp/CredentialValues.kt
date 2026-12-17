package cc.noharry.bothy.desktop.tools.mcp

import java.net.URI
import java.net.URLDecoder

/** Only credentials become literal substitutions in transcripts and scoring data. */
class CredentialValues {
    private val values = linkedSetOf<String>()
    private val envName = Regex("(?i)(?:^|_)(?:KEY|API_?KEY|PRIVATE_KEY|TOKEN|PASSWORD|PASSWD|COOKIE|BEARER)$|SECRET|CREDENTIAL|AUTH")
    private val headerName = Regex("(?i)key|token|secret|auth|password|cookie|session")
    private val credential = Regex("(?i)(?:.*[-_])?(?:key|apikey|token|secret|password|passwd|pwd|auth|authorization|sig|signature|session|credential|bearer)")

    fun snapshot(): Set<String> = values.toSet()

    fun inherited(keys: Set<String>, lookup: (String) -> String?) {
        keys.filter(envName::containsMatchIn).mapNotNull(lookup).forEach(::register)
    }

    fun stdio(command: List<String>, env: Map<String, String>) {
        env.filterKeys(envName::containsMatchIn).values.forEach(::register)
        arguments(command.drop(1))
    }

    fun register(value: String) {
        val bare = value.trim().replaceFirst(Regex("(?i)^(Bearer|Basic)\\s+"), "")
        listOf(value, bare).filterTo(values) { it.isNotBlank() }
    }

    fun url(raw: String) {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return
        uri.rawUserInfo?.split(':', limit = 2)?.forEach {
            register(it)
            register(URLDecoder.decode(it.replace("+", "%2B"), Charsets.UTF_8))
        }
        uri.rawQuery?.split('&')?.forEach { pair ->
            if ('=' in pair && credential.matches(URLDecoder.decode(pair.substringBefore('='), Charsets.UTF_8))) {
                val token = pair.substringAfter('=')
                register(token)
                register(URLDecoder.decode(token, Charsets.UTF_8))
            }
        }
    }

    fun header(name: String, value: String) {
        if (!headerName.containsMatchIn(name)) return
        register(value.trim())
        if (name.contains("cookie", ignoreCase = true)) {
            val cookies = if (name.equals("set-cookie", true)) value.substringBefore(';') else value
            cookies.split(';').forEach { register(it.substringAfter('=', "").trim()) }
        }
    }

    private fun arguments(args: List<String>) {
        val iter = args.iterator()
        while (iter.hasNext()) {
            val arg = iter.next()
            if (arg == "--") break
            if (!arg.startsWith('-')) continue
            val name = arg.substringBefore('=')
            val isHeader = name == "--header" || arg.startsWith("-H")
            if (!isHeader && !credential.matches(name.trimStart('-'))) continue
            val value = when {
                arg.startsWith("-H") && arg.length > 2 -> arg.drop(2).removePrefix("=")
                '=' in arg -> arg.substringAfter('=')
                iter.hasNext() -> iter.next()
                else -> break
            }
            if (isHeader) header(value.substringBefore(':'), value.substringAfter(':', ""))
            else register(value)
        }
    }
}
