@file:OptIn(ExperimentalA2aClientApi::class)

package cc.noharry.agent.appserver.a2a
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.a2a.ExperimentalA2aClientApi
import cc.noharry.agent.a2a.RemoteAgentRef
import cc.noharry.agent.appserver.protocol.view.GENERATED_IMAGES_DIR
import java.net.URI
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class A2aReportImagesTest {
    private lateinit var context: Context
    private val server = MockWebServer()
    private val facts = PictureFacts()
    private val id = "0f9866f0-1d06-4b26-b0c2-150168931aa1"

    @Before
    fun start() {
        context = ApplicationProvider.getApplicationContext()
        server.start()
        A2aTokens.save(context, "user-grok-bot", "tok-0123456789")
    }

    @After
    fun stop() {
        server.shutdown()
        A2aTokens.clear(context, "user-grok-bot")
    }

    @Test
    fun picturesAreFetchedWithTheProfileTokenAndSavedAsGeneratedPictures() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(PNG)))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("<html>"))
        val remote = RemoteAgentRef(id = "user-grok-bot", endpoint = URI(server.url("/a2a").toString()))

        val saved = fetchReportPictures(context, remote, listOf("/files/$id/1.png" to "门头", "/files/$id/2.png" to ""), facts = facts)

        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(PNG).joinToString("") { "%02x".format(it) }
        assertEquals(listOf(A2aReportPicture("generated-images/_host/$sha.png", "门头", sha)), saved)
        assertEquals("Bearer tok-0123456789", server.takeRequest().getHeader("Authorization"))
        assertTrue(facts.readBlob(null, saved.single().sha256!!)!!.contentEquals(PNG))
        assertTrue(!java.io.File(context.filesDir, GENERATED_IMAGES_DIR).exists())
    }

    @Test
    fun pathsOutsideTheRelaysFilesRouteAreNeverRequested() = runBlocking {
        val remote = RemoteAgentRef(id = "user-grok-bot", endpoint = URI(server.url("/a2a").toString()))

        val saved = fetchReportPictures(context, remote, listOf("https://img.example.com/a.png" to "", "/a2a" to ""), facts = facts)

        assertTrue(saved.isEmpty())
        assertEquals(0, server.requestCount)
    }

    private companion object {
        val PNG = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10, 0, 0, 0, 13)
    }
}

@OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
private class PictureFacts : cc.noharry.agent.appserver.server.PluginFacts {
    override val namespace = "a2a"
    private val blobs = mutableMapOf<String, ByteArray>()
    override suspend fun putBlob(threadId: String?, bytes: ByteArray, mediaType: String): String {
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        blobs[sha] = bytes.copyOf()
        return sha
    }
    override suspend fun readBlob(threadId: String?, sha256: String) = blobs[sha256]
    override suspend fun append(threadId: String?, kind: String, body: kotlinx.serialization.json.JsonObject, key: String?) = error("unused")
    override fun post(threadId: String?, kind: String, body: kotlinx.serialization.json.JsonObject) = error("unused")
    override fun <S : Any> projection(projection: cc.noharry.agent.spi.LogProjection<S>): cc.noharry.agent.appserver.server.FactView<S> = error("unused")
    override fun renders(kind: String, row: (cc.noharry.agent.appserver.server.Fact) -> cc.noharry.agent.appserver.server.TranscriptRow?) = Unit
}
