package cc.noharry.agent.appserver.image

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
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
import cc.noharry.agent.session.SessionId

/**
 * Pure-KMP backend contract powering [ImagesPlugin] across JVM, iOS, and Android hosts without
 * coupling `commonMain` to Android `Context`, `BitmapFactory`, or OkHttp.
 */
@ExperimentalAppServerApi
interface ImagePluginBackend {
    fun isReady(): Boolean
    suspend fun readConfig(): ImageModelConfig
    suspend fun saveConfig(config: ImageModelConfig, replacementKey: String = "", clearKey: Boolean = false): ImageModelSaveResult
    suspend fun listModels(baseUrl: String): Result<List<String>>
    suspend fun generate(config: ImageModelConfig, prompt: String, sessionId: String): ImageTryResult
    suspend fun readPicture(reference: String): PictureReadResult
    suspend fun deleteSessionPictures(sessionId: String?): Boolean
}

/**
 * Canonical KMP 1.0 [AppServerPlugin] (`images`) registering `image_generate`, `imageModel/{read,save,models,try}`,
 * `pictures/read`, `.flog` durable extension records, and `HostTurnLifecycleHook.beforeSessionDelete` cleanup.
 */
@ExperimentalAppServerApi
expect class ImagesPlugin(
    backend: ImagePluginBackend,
    shownOn: String? = null,
) : AppServerPlugin {
    override val pluginId: String
    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge)
    override suspend fun onShutdown()

    companion object {
        val PLUGIN_ID: String
    }
}

internal fun kmpImageModelExtensionRoutes(
    backend: ImagePluginBackend,
    ownerId: String = IMAGES_PLUGIN_ID,
): List<ExtensionRoute> = listOf(
    ExtensionRoute(ImageModelRequests.READ.name, ownerId) { _, _ ->
        ProtocolJson.encodeToJsonElement(ImageModelConfig.serializer(), backend.readConfig())
    },
    ExtensionRoute(ImageModelRequests.SAVE.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(ImageModelSaveParams.serializer(), requireNotNull(raw))
        val saved = backend.saveConfig(params.config, params.replacementKey, params.clearKey)
        ProtocolJson.encodeToJsonElement(ImageModelSaveResult.serializer(), saved)
    },
    ExtensionRoute(ImageModelRequests.MODELS.name, ownerId) { _, _ ->
        val saved = backend.readConfig()
        val models = backend.listModels(saved.baseUrl).getOrElse {
            throw JsonRpcException(JsonRpcErrorCodes.REJECTED, it.message.orEmpty())
        }
        ProtocolJson.encodeToJsonElement(ModelListResult.serializer(), ModelListResult(models))
    },
    ExtensionRoute(ImageModelRequests.TRY.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(TextParams.serializer(), requireNotNull(raw))
        val saved = backend.readConfig()
        val outcome = backend.generate(saved, params.text, IMAGE_TEST_SESSION)
        ProtocolJson.encodeToJsonElement(ImageTryResult.serializer(), outcome)
    },
    ExtensionRoute(PictureRequests.READ.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(PictureReadParams.serializer(), requireNotNull(raw))
        ProtocolJson.encodeToJsonElement(PictureReadResult.serializer(), backend.readPicture(params.reference))
    },
)

internal suspend fun registerKmpImagesPlugin(
    pluginId: String,
    backend: ImagePluginBackend,
    shownOn: String?,
    isRunning: () -> Boolean,
    registrar: PluginRegistrar,
    runtimeBridge: PluginRuntimeBridge,
) {
    registrar.addFeatureFlag(pluginId)
    registrar.addToolProvider(
        ImageToolProvider(
            ready = backend::isReady,
            shownOn = shownOn,
            board = isRunning,
            generate = { prompt, sessionId ->
                val cfg = backend.readConfig()
                val outcome = backend.generate(cfg, prompt, sessionId)
                val img = outcome.image
                if (img != null) {
                    recordGeneratedPicture(runtimeBridge, sessionId, prompt, img)
                    ImageResult.Success(img)
                } else {
                    ImageResult.Failure(outcome.failure ?: "Image generation failed.", outcome.elapsedMillis)
                }
            },
        ),
    )
    registrar.addTurnLifecycleHook(
        object : HostTurnLifecycleHook {
            override suspend fun beforeSessionDelete(sessionId: SessionId) {
                backend.deleteSessionPictures(sessionId.value)
            }
        },
    )
    kmpImageModelExtensionRoutes(backend, pluginId).forEach(registrar::addExtensionRoute)
}
