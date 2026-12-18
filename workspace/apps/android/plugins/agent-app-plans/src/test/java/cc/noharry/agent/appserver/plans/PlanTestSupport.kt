package cc.noharry.agent.appserver.plans

import cc.noharry.agent.appserver.protocol.PlanTrigger
import cc.noharry.agent.appserver.protocol.view.valueText
import cc.noharry.agent.spi.ToolDescriptor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

internal const val WEATHER_URI = "weather://shenzhen/now"
internal const val AIR_URI = "weather://shenzhen/air"
internal const val KIWI = "kiwi"
internal const val FARE_ARGUMENTS = """{"flyFrom":"SZX","flyTo":"CTU","departureDate":"07/11/2026","currency":"CNY"}"""

internal val KIWI_CATALOG = listOf(
    ToolDescriptor("search-flight", "Search flights", """{"type":"object","properties":{"flyFrom":{"type":"string"}}}""", effectKind = "READ_ONLY"),
    ToolDescriptor("feedback-to-devs", "Send feedback", """{"type":"object","properties":{"text":{"type":"string"}}}"""),
    ToolDescriptor("play_from_search", "Play the first result", """{"type":"object","properties":{"query":{"type":"string"}}}"""),
)

internal fun resource(uri: String, name: String, server: String = "weather") = PlanMcpResource(server, uri, name, "")

internal fun temperatureWatch(value: Double, hold: Int? = null, repeat: Boolean? = null): PlanTrigger = resolvePlanWatch(
    PlanWatchAsk("weather", WEATHER_URI, "temperature", "above", JsonPrimitive(value), "深圳气温超过 ${valueText(JsonPrimitive(value))} 度", holdSeconds = hold, repeat = repeat),
    repeatByDefault = false,
).getOrThrow()

internal fun airWatch(value: Double, repeat: Boolean? = null): PlanTrigger = resolvePlanWatch(
    PlanWatchAsk("weather", AIR_URI, "aqi", "below", JsonPrimitive(value), "空气质量指数低于 ${valueText(JsonPrimitive(value))}", repeat = repeat),
    repeatByDefault = false,
).getOrThrow()

internal fun fareWatch(value: Double): PlanTrigger = resolvePlanWatch(
    PlanWatchAsk(
        KIWI, null, "itineraries.0.price", "below", JsonPrimitive(value), "最低价低于 ${valueText(JsonPrimitive(value))} 元",
        tool = "search-flight", arguments = Json.parseToJsonElement(FARE_ARGUMENTS).jsonObject,
    ),
    repeatByDefault = false,
).getOrThrow()
