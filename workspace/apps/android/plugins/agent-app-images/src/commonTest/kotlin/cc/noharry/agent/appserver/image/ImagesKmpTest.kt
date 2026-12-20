package cc.noharry.agent.appserver.image

import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.GeneratedImageResult
import cc.noharry.agent.appserver.protocol.ImageModelConfig
import cc.noharry.agent.appserver.protocol.ImageModelProblem
import cc.noharry.agent.appserver.protocol.ImageModelSaveResult
import cc.noharry.agent.appserver.protocol.ImageTryResult
import cc.noharry.agent.appserver.protocol.PictureReadResult
import cc.noharry.agent.appserver.protocol.view.IMAGE_GENERATE_TOOL
import cc.noharry.agent.spi.ToolCallContext
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class ImagesKmpTest {
    @AfterTest
    fun tearDown() {
        PictureBoard.clear()
    }

    @Test
    @OptIn(ExperimentalEncodingApi::class)
    fun decodesPngJpegAndBase64PayloadsPureKmp() {
        val png = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x02, 0x00, // width = 512
            0x00, 0x00, 0x01, 0x80.toByte(), // height = 384
        )
        assertEquals("png", imageExtension(png))
        assertEquals("image/png", imageMimeType(png))
        assertEquals(512 to 384, decodeImageDimensions(png))

        val jpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08,
            0x01, 0x00, // height = 256
            0x01, 0x40, // width = 320
            0x03, 0x01, 0x11, 0x00,
        )
        assertEquals("jpg", imageExtension(jpeg))
        assertEquals(320 to 256, decodeImageDimensions(jpeg))

        val encoded = Base64.encode(png)
        val payload = parseImagePayload(
            Json.parseToJsonElement("""{"data":[{"b64_json":"data:image/png;base64,$encoded"}]}""").jsonObject,
        )
        assertTrue(payload is ImagePayload.Inline)
        assertEquals(png.size, payload.bytes.size)
        assertEquals(FindingCode.IMAGE_PROBLEM_NO_KEY, ImageModelProblem.NO_KEY.code)
    }

    @Test
    fun imageToolProviderAndPictureBoardRunPureKmp() = runTest {
        val provider = ImageToolProvider(
            ready = { true },
            shownOn = "chat",
            board = { true },
            generate = { _, _ ->
                ImageResult.Success(GeneratedImageResult("generated-images/s1/img-1.png", 512, 512, 128L, 10L, null))
            },
        )
        val ok = provider.callTool(IMAGE_GENERATE_TOOL, """{"prompt":"A mountain sunrise"}""", ToolCallContext("s1", "r1", "req-1"))
        assertTrue(ok.success)
        assertEquals("generated-images/s1/img-1.png", PictureBoard.all.value["req-1"]?.reference)

        val bad = provider.callTool(IMAGE_GENERATE_TOOL, """{"prompt":"   "}""", ToolCallContext("s1", "r2", "req-2"))
        assertFalse(bad.success)
        assertNull(PictureBoard.all.value["req-2"])
    }

    @Test
    fun kmpImagesPluginAcceptsInjectableBackend() {
        val backend = object : ImagePluginBackend {
            override fun isReady(): Boolean = false
            override suspend fun readConfig(): ImageModelConfig = ImageModelConfig()
            override suspend fun saveConfig(config: ImageModelConfig, replacementKey: String, clearKey: Boolean): ImageModelSaveResult =
                ImageModelSaveResult(config, null)
            override suspend fun listModels(baseUrl: String): Result<List<String>> = Result.success(emptyList())
            override suspend fun generate(config: ImageModelConfig, prompt: String, sessionId: String): ImageTryResult =
                ImageTryResult(failure = "stub")
            override suspend fun readPicture(reference: String): PictureReadResult = PictureReadResult()
            override suspend fun deleteSessionPictures(sessionId: String?): Boolean = true
        }
        val plugin = ImagesPlugin(backend = backend, shownOn = "desktop")
        assertEquals(ImagesPlugin.PLUGIN_ID, plugin.pluginId)
        assertNotNull(kmpImageModelExtensionRoutes(backend))
    }
}
