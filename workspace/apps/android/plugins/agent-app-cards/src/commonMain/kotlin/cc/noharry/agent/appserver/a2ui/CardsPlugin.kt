package cc.noharry.agent.appserver.a2ui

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
import kotlinx.serialization.Serializable

/**
 * Canonical KMP 1.0 [AppServerPlugin] (`cards`) registering `show_card` and offer controls (`offer_options`,
 * `offer_slider`, `offer_switch`, `offer_choice`), durable `.flog` offer extension records, and `cards/read`.
 */
@ExperimentalAppServerApi
expect class CardsPlugin(
    bindableProviders: () -> List<ToolProvider> = { emptyList() },
    cardHooks: () -> CardHooks = { CardHooks.NONE },
) : AppServerPlugin {
    override val pluginId: String
    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge)
    override suspend fun onShutdown()

    companion object {
        val PLUGIN_ID: String
        val CARDS_READ_METHOD: String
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

internal suspend fun registerCardsPlugin(
    pluginId: String,
    bindableProviders: () -> List<ToolProvider>,
    cardHooks: () -> CardHooks,
    registrar: PluginRegistrar,
    runtimeBridge: PluginRuntimeBridge,
) {
    registrar.addFeatureFlag(ServerFeatures.CARDS)
    registrar.addToolProvider(
        OfferToolProvider(
            bindable = BindableTools(bindableProviders),
            cards = cardHooks(),
            persist = { sessionId, turnId, nowMillis, change ->
                val updated = OfferStore.update(sessionId, turnId, nowMillis, change)
                contributeOffer(pluginId, runtimeBridge, sessionId, updated)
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
        ExtensionRoute(CARDS_READ_ROUTE, pluginId) { raw, _ ->
            val params = raw?.let { ProtocolJson.decodeFromJsonElement(CardsReadParams.serializer(), it) }
            val offer = params?.sessionId?.let { OfferStore.latest(it) }
            ProtocolJson.encodeToJsonElement(CardsReadResult.serializer(), CardsReadResult(offer, OfferStore.latestOffers.value))
        },
    )
}

internal fun shutdownCardsPlugin() {
    OfferStore.clear()
}

private suspend fun contributeOffer(pluginId: String, bridge: PluginRuntimeBridge, sessionId: String, offer: Offer) {
    if (sessionId.isBlank()) return
    val payload = ProtocolJson.encodeToString(Offer.serializer(), offer)
    runCatching {
        bridge.contributeExtension(
            sessionId = SessionId(sessionId),
            contribution = ExtensionContribution(
                operationId = "cards-${randomCardOpId()}",
                streamId = sessionId,
                events = listOf(ExtensionEventRecord(namespace = pluginId, eventType = "offer_updated", payloadJson = payload)),
            ),
        )
    }
}

internal const val CARDS_PLUGIN_ID = "cards"
internal const val CARDS_READ_ROUTE = "cards/read"
internal const val CARD_TOOL_SERVER = "app_ui"
