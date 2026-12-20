package cc.noharry.bothy.playground.mcp

import cc.noharry.bothy.playground.PlaygroundStore
import cc.noharry.bothy.playground.cabin.ClimateMode
import cc.noharry.bothy.playground.cabin.Seat
import cc.noharry.bothy.playground.home.Room
import cc.noharry.bothy.playground.home.UserPlace
import cc.noharry.bothy.playground.home.World
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Debug-only loopback control surface (`/bench/state`, `/bench/reset`) for deterministic benchmark harnesses.
 * Keeps release builds untouched while allowing test runners to snapshot `World` + `CallLog` and seed initial states.
 */
class BenchControl(
    private val store: PlaygroundStore,
) {
    internal fun handle(request: HttpRequest): HttpResponse? = when (request.path) {
        "/bench/state" -> when (request.method) {
            "GET" -> HttpResponse(200, body = stateJson().toString(), type = "application/json")
            else -> HttpResponse(405, headers = mapOf("Allow" to "GET"))
        }
        "/bench/reset" -> when (request.method) {
            "POST" -> reset(request.body)
            else -> HttpResponse(405, headers = mapOf("Allow" to "POST"))
        }
        else -> null
    }

    internal fun stateJson(): JsonObject {
        val world = store.read()
        val calls = store.calls.value
        return buildJsonObject {
            put("user_at", world.userAt.id)
            put("cabin", world.cabin.toJson(userHere = world.userAt == UserPlace.CABIN))
            put("home", world.home.toJson(userHere = world.userAt == UserPlace.HOME))
            put(
                "calls",
                buildJsonArray {
                    calls.forEach { record ->
                        add(
                            buildJsonObject {
                                put("id", record.id)
                                put("at_millis", record.atMillis)
                                put("server", record.server)
                                put("tool", record.tool)
                                put("summary", record.summary)
                                put("from_assistant", record.fromAssistant)
                            },
                        )
                    }
                },
            )
        }
    }

    private fun reset(rawBody: String): HttpResponse {
        val patch = if (rawBody.isBlank()) null else {
            try {
                Json.parseToJsonElement(rawBody).jsonObject
            } catch (_: SerializationException) {
                return HttpResponse(400, body = """{"error":"invalid JSON"}""", type = "application/json")
            } catch (_: IllegalArgumentException) {
                return HttpResponse(400, body = """{"error":"expected JSON object"}""", type = "application/json")
            }
        }
        store.reset()
        if (patch != null) store.quietly { applyPatch(it, patch) }
        return HttpResponse(200, body = stateJson().toString(), type = "application/json")
    }

    private fun applyPatch(world: World, patch: JsonObject): World {
        val place = patch["user_at"]?.jsonPrimitive?.contentOrNull?.let { id ->
            UserPlace.entries.firstOrNull { it.id == id }
        } ?: world.userAt
        val cabinPatch = patch["cabin"] as? JsonObject
        val homePatch = patch["home"] as? JsonObject
        return world.copy(
            userAt = place,
            cabin = if (cabinPatch != null) patchCabin(world.cabin, cabinPatch) else world.cabin,
            home = if (homePatch != null) patchHome(world.home, homePatch) else world.home,
        )
    }

    private fun patchCabin(cabin: cc.noharry.bothy.playground.cabin.Cabin, obj: JsonObject): cc.noharry.bothy.playground.cabin.Cabin {
        var next = cabin
        obj["doors_locked"]?.jsonPrimitive?.booleanOrNull?.let { next = next.copy(doorsLocked = it) }
        obj["inside_temp_c"]?.jsonPrimitive?.doubleOrNull?.let { next = next.copy(insideTempC = it) }
        obj["screen_brightness"]?.jsonPrimitive?.intOrNull?.let { next = next.copy(screenBrightness = it.coerceIn(0, 100)) }
        (obj["climate"] as? JsonObject)?.let { c ->
            var cl = next.climate
            c["on"]?.jsonPrimitive?.booleanOrNull?.let { cl = cl.copy(on = it) }
            c["driver_temp_c"]?.jsonPrimitive?.doubleOrNull?.let { cl = cl.copy(driverTemp = it) }
            c["passenger_temp_c"]?.jsonPrimitive?.doubleOrNull?.let { cl = cl.copy(passengerTemp = it) }
            c["fan"]?.jsonPrimitive?.intOrNull?.let { cl = cl.copy(fan = it.coerceIn(1, 5)) }
            c["mode"]?.jsonPrimitive?.contentOrNull?.let { id ->
                ClimateMode.entries.firstOrNull { it.id == id }?.let { cl = cl.copy(mode = it) }
            }
            next = next.copy(climate = cl)
        }
        (obj["windows"] as? JsonObject)?.let { w ->
            val updated = next.windows.toMutableMap()
            Seat.entries.forEach { seat ->
                w[seat.id]?.jsonPrimitive?.intOrNull?.let { updated[seat] = it.coerceIn(0, 100) }
            }
            next = next.copy(windows = updated)
        }
        return next
    }

    private fun patchHome(home: cc.noharry.bothy.playground.home.Home, obj: JsonObject): cc.noharry.bothy.playground.home.Home {
        var next = home
        obj["door_locked"]?.jsonPrimitive?.booleanOrNull?.let { next = next.copy(doorLocked = it) }
        (obj["rooms"] as? JsonObject)?.let { roomsObj ->
            Room.entries.forEach { room ->
                val r = roomsObj[room.id] as? JsonObject ?: return@forEach
                next = next.withRoom(room) { st ->
                    var updated = st
                    r["curtain_open_pct"]?.jsonPrimitive?.intOrNull?.let { updated = updated.copy(curtainOpen = it.coerceIn(0, 100)) }
                    r["temp_c"]?.jsonPrimitive?.doubleOrNull?.let { updated = updated.copy(tempC = it) }
                    (r["light"] as? JsonObject)?.let { l ->
                        var light = updated.light
                        l["on"]?.jsonPrimitive?.booleanOrNull?.let { light = light.copy(on = it) }
                        l["brightness"]?.jsonPrimitive?.intOrNull?.let { light = light.copy(brightness = it.coerceIn(0, 100)) }
                        updated = updated.copy(light = light)
                    }
                    (r["climate"] as? JsonObject)?.let { c ->
                        if (room.hasClimate) {
                            var cl = updated.climate
                            c["on"]?.jsonPrimitive?.booleanOrNull?.let { cl = cl.copy(on = it) }
                            c["target_temp_c"]?.jsonPrimitive?.doubleOrNull?.let { cl = cl.copy(targetTemp = it) }
                            updated = updated.copy(climate = cl)
                        }
                    }
                    updated
                }
            }
        }
        return next
    }
}
