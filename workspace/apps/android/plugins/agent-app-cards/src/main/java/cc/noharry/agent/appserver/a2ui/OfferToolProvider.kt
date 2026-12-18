package cc.noharry.agent.appserver.a2ui

import cc.noharry.agent.appserver.protocol.view.BoundCall
import cc.noharry.agent.appserver.protocol.view.Control
import cc.noharry.agent.appserver.protocol.view.MAX_OFFER_OPTIONS
import cc.noharry.agent.appserver.protocol.view.Offer
import cc.noharry.agent.appserver.protocol.view.OfferOption
import cc.noharry.agent.appserver.protocol.view.SliderOffer
import cc.noharry.agent.appserver.protocol.view.WidgetCard
import cc.noharry.agent.appserver.protocol.view.offerKey
import cc.noharry.agent.appserver.protocol.view.parseJsonObject
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolCallTrace
import cc.noharry.agent.spi.ToolCatalogCacheIdentity
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolPrefetchProvider
import cc.noharry.agent.spi.ToolPrefetchRequest
import cc.noharry.agent.spi.ToolPrefetchTrace
import cc.noharry.agent.spi.ToolProvider
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal data class BindableTool(val providerId: String, val descriptor: ToolDescriptor, val qualifiedName: String)

internal class BindableTools(private val providers: () -> List<ToolProvider>) {
    constructor(providers: List<ToolProvider>) : this({ providers })

    suspend fun find(name: String): BindableTool? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        for (provider in providers()) {
            val tools = runCatching { provider.listTools() }.getOrDefault(emptyList())
            for (desc in tools) {
                val qualified = "mcp__${provider.providerId}__${desc.name.replace('.', '_')}"
                if (trimmed == desc.name || trimmed == qualified || trimmed.substringAfterLast("__") == desc.name) {
                    return BindableTool(provider.providerId, desc, qualified)
                }
            }
        }
        return null
    }
}

internal class OfferToolProvider(
    private val bindable: BindableTools,
    private val cards: CardHooks = CardHooks.NONE,
    private val persist: (suspend (String, String, Long, (Offer) -> Offer) -> Offer)? = null,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : ToolProvider, ToolPrefetchProvider, ToolCatalogCacheIdentity {
    override val providerId: String = CARD_TOOL_SERVER
    override val displayName: String get() = cardText("选项卡片", "Cards and options")
    override val catalogCacheIdentity: String get() = "app-server:$CARD_TOOL_SERVER:v3:${cardText("zh", "en")}"
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe()
    override val remotePrefetchEnabled: Boolean get() = false

    override suspend fun listTools(): List<ToolDescriptor> = listOf(
        ToolDescriptor(OFFER_OPTIONS_TOOL, cardText("登记选项给用户选择。", "Register choices for the user."), OFFER_OPTIONS_SCHEMA, title = cardText("登记选项", "Register options"), effectKind = "READ_ONLY"),
        ToolDescriptor(OFFER_SLIDER_TOOL, cardText("展示滑块控件。", "Show a slider control."), OFFER_SLIDER_SCHEMA, title = cardText("滑块设值", "Slider"), effectKind = "READ_ONLY"),
        ToolDescriptor(OFFER_SWITCH_TOOL, cardText("展示开关控件。", "Show a switch control."), OFFER_SWITCH_SCHEMA, title = cardText("开关", "Switch"), effectKind = "READ_ONLY"),
        ToolDescriptor(OFFER_CHOICE_TOOL, cardText("展示档位选择控件。", "Show a choice control."), OFFER_CHOICE_SCHEMA, title = cardText("档位选择", "Choice"), effectKind = "READ_ONLY"),
        ToolDescriptor(SHOW_CARD_TOOL, cardText("展示结构化卡片。", "Show a structured card."), SHOW_CARD_SCHEMA, title = cardText("展示卡片", "Show a card"), effectKind = "READ_ONLY"),
    )

    override fun localToolNames(request: ToolPrefetchRequest): List<String> =
        listOf(OFFER_OPTIONS_TOOL, OFFER_SLIDER_TOOL, OFFER_SWITCH_TOOL, OFFER_CHOICE_TOOL, SHOW_CARD_TOOL)

    override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace): List<String> = emptyList()

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult =
        when (toolName) {
            OFFER_OPTIONS_TOOL -> offerOptions(argumentsJson, context)
            OFFER_SLIDER_TOOL, OFFER_SWITCH_TOOL, OFFER_CHOICE_TOOL, SHOW_CARD_TOOL -> showWidget(toolName, argumentsJson, context)
            else -> failure("UNKNOWN_TOOL", "Unknown tool: $toolName")
        }

    private suspend fun showWidget(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val args = parseJsonObject(argumentsJson) ?: return failure("ARGUMENT_INVALID", "Arguments must be an object.")
        val change: (Offer) -> Offer = try {
            when (toolName) {
                OFFER_SLIDER_TOOL -> withControl(parseSliderOffer(args, bindable))
                OFFER_SWITCH_TOOL -> withControl(parseSwitchOffer(args, bindable))
                OFFER_CHOICE_TOOL -> withControl(parseChoiceOffer(args, bindable))
                else -> parseCard(args).let { parsed ->
                    cards.problem(context.requestId, parsed)?.let { throw IllegalArgumentException(it) }
                    withCard(cards.finish(parsed))
                }
            }
        } catch (invalid: IllegalArgumentException) {
            return failure("WIDGET_INVALID", invalid.message.orEmpty())
        }
        val shownCards = update(context, change).cards.size
        val message = if (toolName == SHOW_CARD_TOOL) {
            cardText("已显示 $shownCards 张卡片，用一两句话总结要点。", "Shown $shownCards card(s); summarize concisely.") + cards.closing()
        } else {
            cardText("已显示控件，等待用户确认。", "Control shown; wait for user confirmation.")
        }
        return ToolCallResult(
            success = true,
            resultJson = buildJsonObject { put("ok", true); put("message", message) }.toString(),
            trace = ToolCallTrace(validationOk = true, validationCode = "OK"),
        )
    }

    private fun withControl(control: Control): (Offer) -> Offer = { offer ->
        var controls = offer.controls.filterNot { it.label == control.label } + control
        if (controls.count { it is SliderOffer } > MAX_SLIDERS) controls = controls - controls.first { it is SliderOffer }
        offer.copy(controls = controls.takeLast(MAX_CONTROLS))
    }

    private fun withCard(card: WidgetCard): (Offer) -> Offer = { offer ->
        val at = offer.cards.indexOfFirst { it.title == card.title && it.layout == card.layout }
        val updated = if (at >= 0) offer.cards.toMutableList().apply { set(at, card) } else offer.cards + card
        offer.copy(cards = updated.takeLast(MAX_CARDS))
    }

    private suspend fun offerOptions(argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val items = (parseJsonObject(argumentsJson)?.get("options") as? JsonArray)?.map { it as? JsonObject }
            ?: return failure("ARGUMENT_INVALID", "options must be an array of objects.")
        if (items.size !in 2..MAX_OFFER_OPTIONS || items.any { it == null }) {
            return failure("ARGUMENT_INVALID", "Offer 2 to $MAX_OFFER_OPTIONS options.")
        }
        val problems = mutableListOf<String>()
        val options = items.filterNotNull().mapIndexed { index, item -> parseOption(index + 1, item, problems) }
        val labels = options.map { it.label.offerKey() }
        if (labels.toSet().size != labels.size) problems += "Option labels must be distinct."
        if (problems.isNotEmpty()) return failure("OFFER_INVALID", problems.joinToString(" "))
        update(context) { it.copy(options = options) }
        return ToolCallResult(
            success = true,
            resultJson = buildJsonObject { put("ok", true); put("count", options.size) }.toString(),
            trace = ToolCallTrace(validationOk = true, validationCode = "OK"),
        )
    }

    private suspend fun parseOption(ordinal: Int, item: JsonObject, problems: MutableList<String>): OfferOption {
        val label = (item["label"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (label.isEmpty()) problems += "Option $ordinal needs label."
        val toolName = (item["tool"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val call = if (toolName.isNotEmpty()) {
            val target = bindable.find(toolName)
            if (target == null) {
                problems += "Option $ordinal: unknown tool $toolName."
                null
            } else {
                val args = (item["arguments"] as? JsonObject) ?: JsonObject(emptyMap())
                checkArguments(target.descriptor.inputSchemaJson, args)?.let { problems += "Option $ordinal: $it" }
                BoundCall(target.providerId, target.descriptor.name, target.qualifiedName, args.toString())
            }
        } else null
        return OfferOption(label = label, call = call)
    }

    private suspend fun update(context: ToolCallContext, change: (Offer) -> Offer): Offer {
        val turnId = context.turnId?.value ?: context.requestId
        return persist?.invoke(context.sessionId, turnId, nowMillis(), change)
            ?: OfferStore.update(context.sessionId, turnId, nowMillis(), change)
    }

    private fun failure(code: String, message: String): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject { put("ok", false); put("code", code); put("message", message) }.toString(),
        trace = ToolCallTrace(validationOk = false, validationCode = code, validationMessage = message),
    )
}

internal fun checkArguments(schemaJson: String, args: JsonObject): String? {
    val schema = parseJsonObject(schemaJson) ?: return null
    val required = (schema["required"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    val missing = required.filter { it !in args }
    if (missing.isNotEmpty()) return "Missing required arguments: ${missing.joinToString(", ")}."
    return null
}

internal const val OFFER_OPTIONS_TOOL = "offer_options"
private const val MAX_CONTROLS = 4
private const val MAX_SLIDERS = 2
private const val MAX_CARDS = 4

private const val OFFER_OPTIONS_SCHEMA = """{"type":"object","required":["options"],"properties":{"options":{"type":"array","items":{"type":"object","required":["label"],"properties":{"label":{"type":"string"},"tool":{"type":"string"},"arguments":{"type":"object"}}}}}}"""
