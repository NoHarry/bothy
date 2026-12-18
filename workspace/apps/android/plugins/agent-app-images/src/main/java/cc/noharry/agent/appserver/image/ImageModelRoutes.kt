package cc.noharry.agent.appserver.image

import android.content.Context
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.ImageModelConfig
import cc.noharry.agent.appserver.protocol.ImageModelRequests
import cc.noharry.agent.appserver.protocol.ImageModelSaveParams
import cc.noharry.agent.appserver.protocol.ImageModelSaveResult
import cc.noharry.agent.appserver.protocol.ImageTryResult
import cc.noharry.agent.appserver.protocol.ModelListResult
import cc.noharry.agent.appserver.protocol.PictureReadParams
import cc.noharry.agent.appserver.protocol.PictureReadResult
import cc.noharry.agent.appserver.protocol.PictureRequests
import cc.noharry.agent.appserver.protocol.TextParams
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Canonical extension routes for image model settings, test generation, and picture reads. */
@ExperimentalAppServerApi
fun imageModelExtensionRoutes(app: Context, ownerId: String = ImagesPlugin.PLUGIN_ID): List<ExtensionRoute> = listOf(
    ExtensionRoute(ImageModelRequests.READ.name, ownerId) { _, _ ->
        val config = withContext(Dispatchers.IO) { loadImageModelConfig(app) }
        ProtocolJson.encodeToJsonElement(ImageModelConfig.serializer(), config)
    },
    ExtensionRoute(ImageModelRequests.SAVE.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(ImageModelSaveParams.serializer(), requireNotNull(raw))
        val saved = withContext(Dispatchers.IO) {
            val problem = saveImageModelConfig(app, params.config, params.replacementKey, params.clearKey)
            ImageModelSaveResult(loadImageModelConfig(app), problem)
        }
        ProtocolJson.encodeToJsonElement(ImageModelSaveResult.serializer(), saved)
    },
    ExtensionRoute(ImageModelRequests.MODELS.name, ownerId) { _, _ ->
        val saved = withContext(Dispatchers.IO) { loadImageModelConfig(app) }
        val models = fetchImageModels(app, saved.baseUrl).getOrElse {
            throw JsonRpcException(JsonRpcErrorCodes.REJECTED, it.message.orEmpty())
        }
        ProtocolJson.encodeToJsonElement(ModelListResult.serializer(), ModelListResult(models))
    },
    ExtensionRoute(ImageModelRequests.TRY.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(TextParams.serializer(), requireNotNull(raw))
        val saved = withContext(Dispatchers.IO) { loadImageModelConfig(app) }
        val outcome = when (val result = ImageGenerator(app).generate(saved, params.text, IMAGE_TEST_SESSION, keep = TEST_IMAGES_KEPT)) {
            is ImageResult.Success -> ImageTryResult(image = result.image, elapsedMillis = result.image.elapsedMillis)
            is ImageResult.Failure -> ImageTryResult(failure = result.message, elapsedMillis = result.elapsedMillis)
        }
        ProtocolJson.encodeToJsonElement(ImageTryResult.serializer(), outcome)
    },
    ExtensionRoute(PictureRequests.READ.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(PictureReadParams.serializer(), requireNotNull(raw))
        val read = withContext(Dispatchers.IO) { readStoredPicture(app, params.reference) }
        ProtocolJson.encodeToJsonElement(PictureReadResult.serializer(), read)
    },
)
