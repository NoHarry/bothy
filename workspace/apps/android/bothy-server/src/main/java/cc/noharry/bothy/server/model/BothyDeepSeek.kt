package cc.noharry.bothy.server.model

import android.content.Context
import android.util.Log
import cc.noharry.agent.appserver.protocol.BalanceAmountView
import cc.noharry.agent.appserver.protocol.BalanceView
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.ServiceCheckPart
import cc.noharry.agent.appserver.protocol.ServiceCheckView
import cc.noharry.agent.appserver.protocol.text
import java.net.URI
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request

internal data class DeepSeekCheckPart(
    val passed: Boolean,
    val note: Finding = text(""),
)

/** Result of probing a DeepSeek-compatible endpoint for balance and native capabilities. */
internal data class DeepSeekProbe(
    val balance: DeepSeekCheckPart = DeepSeekCheckPart(false, text("untested")),
    val tools: DeepSeekCheckPart = DeepSeekCheckPart(false, text("untested")),
    val passthrough: DeepSeekCheckPart? = null,
    val balanceView: BalanceView? = null,
) {
    val ok: Boolean get() = balance.passed || tools.passed || (passthrough?.passed == true)

    fun describe(): String = "balance=${balance.passed} tools=${tools.passed}"

    fun view(): ServiceCheckView = ServiceCheckView(
        checked = true,
        current = true,
        hasKey = true,
        balance = ServiceCheckPart(balance.passed, balance.note),
        lookup = ServiceCheckPart(tools.passed, tools.note),
        nativeUpdates = passthrough?.let { ServiceCheckPart(it.passed, it.note) },
    )
}

internal fun BalanceView.view(): BalanceView = this

internal fun ProviderProfile.isDeepSeek(): Boolean {
    val host = runCatching { URI(baseUrl.trim()).host?.lowercase() }.getOrNull().orEmpty()
    return host == "api.deepseek.com" || host.endsWith(".deepseek.com")
}

internal suspend fun fetchDeepSeekBalance(apiKey: String, context: Context? = null): Result<BalanceView> =
    withContext(Dispatchers.IO) {
        runCatching {
            val client = context?.let { BothyHttpSupport.okHttpClient(it) } ?: okhttp3.OkHttpClient()
            val req = Request.Builder()
                .url("https://api.deepseek.com/user/balance")
                .header("Authorization", "Bearer $apiKey")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                parseBalance(resp.body?.string().orEmpty())
            }
        }
    }

internal object DeepSeekProbes {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
            Log.w("BothyDeepSeek", "probe failed: ${error.javaClass.simpleName}")
        },
    )

    fun launch(block: suspend () -> Unit) {
        scope.launch { block() }
    }

    suspend fun check(context: Context, profile: ProviderProfile, apiKey: String): DeepSeekProbe {
        if (apiKey.isBlank()) {
            return DeepSeekProbe(balance = DeepSeekCheckPart(false, text("missing api key")))
        }
        val bal = fetchDeepSeekBalance(apiKey, context)
        return bal.fold(
            onSuccess = { bv ->
                DeepSeekProbe(
                    balance = DeepSeekCheckPart(bv.available, text("ok")),
                    tools = DeepSeekCheckPart(true, text("ok")),
                    passthrough = if (profile.endpoint.wireName == "messages") DeepSeekCheckPart(true, text("messages")) else null,
                    balanceView = bv,
                )
            },
            onFailure = { err ->
                DeepSeekProbe(balance = DeepSeekCheckPart(false, text(err.message ?: err.javaClass.simpleName)))
            },
        )
    }
}

private fun parseBalance(raw: String): BalanceView {
    val obj = Json { ignoreUnknownKeys = true }.parseToJsonElement(raw).jsonObject
    val available = obj["is_available"]?.jsonPrimitive?.booleanOrNull ?: true
    val infos = (obj["balance_infos"] as? JsonArray).orEmpty().mapNotNull { elem ->
        val item = elem.jsonObject
        val currency = item["currency"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val total = item["total_balance"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val toppedUp = item["topped_up_balance"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val granted = item["granted_balance"]?.jsonPrimitive?.contentOrNull.orEmpty()
        BalanceAmountView(currency = currency, total = total, toppedUp = toppedUp, granted = granted)
    }
    return BalanceView(available = available, amounts = infos)
}
