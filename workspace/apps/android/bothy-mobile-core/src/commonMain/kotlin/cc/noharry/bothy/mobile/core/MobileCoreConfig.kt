package cc.noharry.bothy.mobile.core

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.core.SandboxMode
import cc.noharry.agent.appserver.protocol.ApprovalMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

const val MOBILE_SERVER_NAME: String = "bothy-mobile"
const val MOBILE_SERVER_VERSION: String = "1.0.0"
const val MOBILE_SCENE: String = "mobile"
const val MOBILE_MEMORY_PAGE: String = "Settings → Memory"
const val MOBILE_FEATURE_FLAG: String = "mobile"

const val MOBILE_SYSTEM_INSTRUCTIONS: String =
    "You are 小博 (Xiaobo), a capable mobile personal AI assistant inside Bothy. " +
        "Reply concisely in the user's language (Chinese or English). " +
        "Help the user accomplish tasks with the available phone, web, calendar, notification, media, " +
        "and screen-automation tools. Do not present yourself as a generic cloud chatbot or model provider. " +
        "Never expose API keys, tokens, or secrets."

const val MOBILE_PAGES_RULE: String =
    "When the user is viewing the chat screen and the answer is long (over ~350 characters), compares multiple items, " +
        "or presents structured steps, numbers, schedules, itineraries, briefings, or analyses, state the takeaway " +
        "briefly and draw a clean visual page with show_html instead of a wall of plain text. " +
        "Keep short replies, casual chat, and copyable plain text as normal text."

const val MOBILE_WEB_SEARCH_RULE: String =
    "For weather, live events, news, opening hours, and current prices, search the web directly in your first step " +
        "instead of searching for local tools or files. Batch related verification searches in parallel before giving " +
        "a single clear answer."

const val MOBILE_TRANSACTION_HINT: String =
    "This tool places a real order or payment: preview the store, items, and total price for the user first, " +
        "offer confirm and cancel choices (binding this call to the confirm choice), and wait for explicit confirmation " +
        "before calling. Never claim an order is placed before this call succeeds."

/** Default safe L1 policy for Bothy Mobile: interactive mode starts at [ApprovalMode.ASK] while allowing user adjustment. */
fun mobileProfilePolicy(allowUnsignedPackages: Boolean = false): ProfilePermissionPolicy =
    ProfilePermissionPolicy(
        maxApprovalPolicy = ApprovalPolicy.APPROVE_ALL,
        shellEnabled = false,
        fileEditEnabled = true,
        sandboxMode = SandboxMode.AUTO,
        allowUnsignedPackages = allowUnsignedPackages,
    )

/** Default initial approval posture on Bothy Mobile (safe ask-first). */
val MOBILE_INITIAL_APPROVAL_MODE: ApprovalMode = ApprovalMode.ASK

/**
 * Identifies tools that place an order or pay (`createOrder`, `submit_order`, `payOrder`, `checkout`, `purchase`, etc.);
 * read-only previews (`previewOrder`) and queries return false.
 */
fun isTransactionTool(toolName: String): Boolean {
    val words = splitToolWords(toolName.substringAfterLast("__"))
    return ("order" in words && words.any { it in ORDER_VERBS }) || words.any { it in PAY_WORDS }
}

/** Parses a JSON object string into a key-sorted canonical JSON representation, or null if invalid. */
fun normalizeTransactionArguments(argumentsJson: String): String? {
    val trimmed = argumentsJson.trim()
    if (trimmed.isEmpty()) return null
    val parsed = runCatching { CANONICAL_JSON.parseToJsonElement(trimmed) }.getOrNull() ?: return null
    if (parsed !is JsonObject) return null
    return canonicalizeJsonElement(parsed).toString()
}

private fun canonicalizeJsonElement(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(
        element.entries
            .sortedBy { it.key }
            .associate { (key, value) -> key to canonicalizeJsonElement(value) },
    )
    is JsonArray -> JsonArray(element.map(::canonicalizeJsonElement))
    is JsonPrimitive -> element
}

private fun splitToolWords(raw: String): List<String> {
    val words = ArrayList<String>()
    val current = StringBuilder()
    for (ch in raw) {
        when {
            ch == '_' || ch == '-' || ch == '.' -> flushWord(current, words)
            ch.isUpperCase() && current.isNotEmpty() && current.last().isLowerCase() -> {
                flushWord(current, words)
                current.append(ch.lowercaseChar())
            }
            else -> current.append(ch.lowercaseChar())
        }
    }
    flushWord(current, words)
    return words
}

private fun flushWord(buf: StringBuilder, out: MutableList<String>) {
    if (buf.isNotEmpty()) {
        out += buf.toString()
        buf.clear()
    }
}

private val CANONICAL_JSON = Json
private val ORDER_VERBS = setOf("create", "submit", "place", "confirm")
private val PAY_WORDS = setOf("pay", "payment", "checkout", "purchase")
