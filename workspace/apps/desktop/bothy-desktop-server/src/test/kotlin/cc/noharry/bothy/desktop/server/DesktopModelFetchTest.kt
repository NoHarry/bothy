package cc.noharry.bothy.desktop.server

import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class DesktopModelFetchTest {
    private class StubTransport(
        private val handler: (HttpRequest) -> HttpResponse,
    ) : HttpTransport {
        val requests = mutableListOf<HttpRequest>()
        override suspend fun execute(request: HttpRequest): HttpResponse {
            requests += request
            return handler(request)
        }
        override fun stream(request: HttpRequest) = error("unused")
    }

    @Test
    fun fallsBackToV1ModelsWhenRootBaseUrlReturns404() = runBlocking {
        val transport = StubTransport { req ->
            when {
                req.headers["Authorization"] != "Bearer sk-test" -> HttpResponse(401, emptyMap(), ByteArray(0))
                req.url == "https://relay.example.com/models" -> HttpResponse(404, emptyMap(), ByteArray(0))
                req.url == "https://relay.example.com/v1/models" ->
                    HttpResponse(200, emptyMap(), """{"data":[{"id":"deepseek-chat"},{"id":"qwen-max"}]}""".toByteArray())
                else -> HttpResponse(404, emptyMap(), ByteArray(0))
            }
        }
        val models = DesktopWireModelClientFactory.fetchRemoteModels(
            transport = transport,
            baseUrl = "https://relay.example.com",
            apiKey = "sk-test",
            headers = emptyMap(),
        )
        assertEquals(listOf("deepseek-chat", "qwen-max"), models)
        assertEquals(
            listOf("https://relay.example.com/models", "https://relay.example.com/v1/models"),
            transport.requests.map { it.url },
        )
    }

    @Test
    fun supportsAnthropicAndGoogleAuthHeadersAndPrefixStripping() = runBlocking {
        val anthropicTransport = StubTransport { req ->
            if (req.headers["x-api-key"] == "sk-ant" && req.headers["anthropic-version"] != null) {
                HttpResponse(200, emptyMap(), """{"data":[{"id":"claude-sonnet-5-5"}]}""".toByteArray())
            } else {
                HttpResponse(401, emptyMap(), ByteArray(0))
            }
        }
        assertEquals(
            listOf("claude-sonnet-5-5"),
            DesktopWireModelClientFactory.fetchRemoteModels(
                anthropicTransport,
                "https://api.anthropic.com/v1",
                "sk-ant",
                emptyMap(),
            ),
        )

        val googleTransport = StubTransport { req ->
            if (req.headers["x-goog-api-key"] == "gk-123") {
                HttpResponse(200, emptyMap(), """{"models":[{"name":"models/gemini-2.5-pro"}]}""".toByteArray())
            } else {
                HttpResponse(401, emptyMap(), ByteArray(0))
            }
        }
        assertEquals(
            listOf("gemini-2.5-pro"),
            DesktopWireModelClientFactory.fetchRemoteModels(
                googleTransport,
                "https://generativelanguage.googleapis.com/v1beta",
                "gk-123",
                emptyMap(),
            ),
        )
    }
}
