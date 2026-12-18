package cc.noharry.agent.appserver.a2ui

import android.content.Context
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.view.Offer
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.ExtensionEventRecord
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ToolProvider
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.Serializable

/**
 * Canonical KMP 1.0 [AppServerPlugin] (`cards`) registering `show_card` and offer controls (`offer_options`,
 * `offer_slider`, `offer_switch`, `offer_choice`), durable `.flog` offer extension records, and `cards/read`.
 */
@ExperimentalAppServerApi
class CardsPlugin(
    private val context: Context,
    private val bindableProviders: () -> List<ToolProvider> = { emptyList() },
    private val hooks: (Context) -> CardHooks = { CardHooks.NONE },
) : AppServerPlugin {
    override val pluginId: String = PLUGIN_ID

    private val appContext: Context = context.applicationContext ?: context

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addFeatureFlag(ServerFeatures.CARDS)
        registrar.addToolProvider(
            OfferToolProvider(
                bindable = BindableTools(bindableProviders),
                cards = hooks(appContext),
                persist = { sessionId, turnId, nowMillis, change ->
                    val updated = OfferStore.update(sessionId, turnId, nowMillis, change)
                    contributeOffer(runtimeBridge, sessionId, updated)
                    updated
                },
            ),
        )
        registrar.addTurnLifecycleHook(
            object : HostTurnLifecycleHook {
                override suspend fun beforeSessionDelete(sessionId: SessionId) {
                    OfferStore.removeSession(sessionId.value)
                }
            },
        )
        registrar.addExtensionRoute(
            ExtensionRoute(CARDS_READ_METHOD, pluginId) { raw, _ ->
                val params = raw?.let { ProtocolJson.decodeFromJsonElement(CardsReadParams.serializer(), it) }
                val offer = params?.sessionId?.let { OfferStore.latest(it) }
                ProtocolJson.encodeToJsonElement(CardsReadResult.serializer(), CardsReadResult(offer, OfferStore.latestOffers.value))
            },
        )
    }

    override suspend fun onShutdown() {
        OfferStore.clear()
    }

    private suspend fun contributeOffer(bridge: PluginRuntimeBridge, sessionId: String, offer: Offer) {
        if (sessionId.isBlank()) return
        val payload = ProtocolJson.encodeToString(Offer.serializer(), offer)
        runCatching {
            bridge.contributeExtension(
                sessionId = SessionId(sessionId),
                contribution = ExtensionContribution(
                    operationId = "cards-${UUID.randomUUID()}",
                    streamId = sessionId,
                    events = listOf(ExtensionEventRecord(namespace = PLUGIN_ID, eventType = "offer_updated", payloadJson = payload)),
                ),
            )
        }
    }

    companion object {
        const val PLUGIN_ID: String = "cards"
        const val CARDS_READ_METHOD: String = "cards/read"
    }
}

@ExperimentalAppServerApi
@Serializable
data class CardsReadParams(val sessionId: String? = null)

@ExperimentalAppServerApi
@Serializable
data class CardsReadResult(
    val offer: Offer? = null,
    val offers: Map<String, Offer> = emptyMap(),
)

internal fun cardText(chinese: String, english: String): String =
    if (Locale.getDefault().language.equals("zh", ignoreCase = true)) chinese else english

internal const val CARD_TOOL_SERVER = "app_ui"
