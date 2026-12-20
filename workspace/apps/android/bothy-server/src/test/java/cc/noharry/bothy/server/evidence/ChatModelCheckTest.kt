package cc.noharry.bothy.server.evidence

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ServiceEndpointView
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.appserver.protocol.parts
import cc.noharry.agent.appserver.protocol.text
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.bothy.protocol.BothyFindingCode
import cc.noharry.bothy.server.model.BothyHttpSupport
import cc.noharry.bothy.server.model.ProviderConfig
import cc.noharry.bothy.server.model.ProviderProfile
import cc.noharry.bothy.server.server.BothyServer
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ChatModelCheckTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val server = MockWebServer()
    private val answers = ServiceOnThisMachine()
    private lateinit var base: String

    @Before
    fun start() {
        BothyServer.resetForTests()
        server.dispatcher = answers
        server.start()
        base = server.url("/v1").toString().trimEnd('/')
    }

    @After
    fun stop() {
        server.shutdown()
        BothyServer.resetForTests()
    }

    @Test
    fun aServiceWhoseListPrefixesItsIdsListsTheSelectedModel() = runBlocking {
        val gemini = serviceView(listsModels = true)

        val result = check(gemini, profile(model = "flash", key = GOOD_KEY), listedIdPrefix = "models/")

        assertEquals(result.finding.toString(), CheckState.OK, result.state)
        assertEquals(Finding(BothyFindingCode.CHECKS_SERVICE_AVAILABLE, more = listOf(name("flash"))), result.finding)
        assertEquals("/v1/models", server.takeRequest(1, TimeUnit.SECONDS)?.path)
    }

    @Test
    fun aServiceWithNoListAndAGoodKeyIsAvailableAfterOneToken() = runBlocking {
        val zhipu = serviceView(listsModels = false)

        val result = check(zhipu, profile(model = "flash", key = GOOD_KEY))

        assertEquals(result.finding.toString(), CheckState.OK, result.state)
        val asked = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/v1/chat/completions", asked.path)
        assertEquals("Bearer $GOOD_KEY", asked.getHeader("Authorization"))
        val body = asked.body.readUtf8()
        assertTrue(body, body.contains("\"max_tokens\":1") && body.contains("\"model\":\"flash\""))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aServiceWithNoListAndAWrongKeyIsAWrongKey() = runBlocking {
        val zhipu = serviceView(listsModels = false)

        val result = check(zhipu, profile(model = "flash", key = "sk-wrong"))

        assertEquals(CheckState.FAIL, result.state)
        assertEquals(CheckFix.MODELS, result.fix)
        assertEquals(parts(name("flash"), finding(BothyFindingCode.CHECKS_HTTP_KEY, 401)), result.finding)
    }

    @Test
    fun aServiceWithNoListThatDoesNotOfferTheModelSaysWhatItOffers() = runBlocking {
        val zhipu = serviceView(listsModels = false)

        val result = check(zhipu, profile(model = "retired", key = GOOD_KEY))

        assertEquals(CheckState.WARN, result.state)
        assertEquals(BothyFindingCode.CHECKS_MODEL_NOT_LISTED.name, result.finding?.code)
        assertEquals(listOf("flash", "pro"), result.finding!!.more[2].more.map { it.args.single() })
    }

    @Test
    fun aPlainRelayIsCheckedAgainstItsListAsBefore() = runBlocking {
        val listed = check(null, profile(model = "relay-chat", key = GOOD_KEY))
        val stale = check(null, profile(model = "gone", key = GOOD_KEY))
        val wrongKey = check(null, profile(model = "relay-chat", key = "sk-wrong"))

        assertEquals(CheckState.OK, listed.state)
        assertEquals(CheckState.WARN, stale.state)
        assertEquals(BothyFindingCode.CHECKS_MODEL_NOT_LISTED.name, stale.finding?.code)
        assertEquals(parts(name("relay-chat"), finding(BothyFindingCode.CHECKS_HTTP_KEY, 401)), wrongKey.finding)
    }

    private suspend fun check(service: ServiceView?, profile: ProviderProfile, listedIdPrefix: String = ""): CheckResult {
        answers.hasList = service?.listsModels != false
        val loaded = ProviderConfig.load(context)
        val config = loaded.copy(profiles = loaded.profiles + profile, activeProfile = profile, streamEnabled = false)
        val transport = BothyHttpSupport.httpTransport(context)
        val lists = object : ModelListServer {
            override suspend fun services(): List<ServiceView> = listOfNotNull(service)

            override suspend fun models(profile: ProviderProfile): List<String> {
                val resp = transport.execute(
                    HttpRequest("GET", "${profile.baseUrl.trimEnd('/')}/models", mapOf("Authorization" to "Bearer ${profile.apiKey}")),
                )
                if (resp.statusCode !in 200..299) throw IllegalStateException("HTTP ${resp.statusCode}")
                val obj = Json.parseToJsonElement(resp.body.decodeToString()).jsonObject
                return obj["data"]?.jsonArray.orEmpty().mapNotNull { entry ->
                    val id = entry.jsonObject["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                    if (listedIdPrefix.isNotEmpty()) id.removePrefix(listedIdPrefix) else id
                }
            }
        }
        return checkSelectedModel(config, lists)
    }

    private fun serviceView(listsModels: Boolean = true) = ServiceView(
        id = "service",
        label = "Service",
        endpoints = listOf(ServiceEndpointView(ProviderEndpoint.CHAT_COMPLETIONS, base)),
        models = listOf("flash", "pro"),
        listsModels = listsModels,
    )

    private fun profile(model: String, key: String) =
        ProviderProfile("checked", "Checked", ModelProvider.OPENAI, key, model, base, ProviderEndpoint.CHAT_COMPLETIONS, streamEnabled = false)

    private fun name(model: String) = parts(text("Checked"), text(model))

    private class ServiceOnThisMachine : Dispatcher() {
        @Volatile
        var hasList = true

        override fun dispatch(request: RecordedRequest): MockResponse {
            if (!hasList && request.path == "/v1/models") return json(404, """{"error":{"message":"Not Found"}}""")
            if (request.getHeader("Authorization") != "Bearer $GOOD_KEY") {
                return json(401, """{"error":{"message":"Authentication Fails, your api key is invalid"}}""")
            }
            val body = request.body.peek().readUtf8()
            return when (request.path) {
                "/v1/models" -> json(200, """{"object":"list","data":[{"id":"models/flash"},{"id":"models/pro"},{"id":"relay-chat"}]}""")
                "/v1/chat/completions" -> if (body.contains("\"model\":\"flash\"")) {
                    json(200, """{"choices":[{"index":0,"message":{"role":"assistant","content":"Hi"},"finish_reason":"length"}],"usage":{"prompt_tokens":6,"completion_tokens":1}}""")
                } else {
                    json(400, """{"error":{"code":"1211","message":"Unknown model"}}""")
                }
                else -> json(404, """{"error":{"message":"Not Found"}}""")
            }
        }
    }

    private companion object {
        const val GOOD_KEY = "sk-good"

        fun json(status: Int, body: String): MockResponse =
            MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body)
    }
}
