package cc.noharry.bothy.server.server

import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingKind
import cc.noharry.agent.appserver.protocol.finding as protocolFinding
import cc.noharry.agent.appserver.protocol.text
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import kotlinx.serialization.json.JsonObject

/** Domain refusal carrying a localized [Finding], mapped cleanly to JSON-RPC REJECTED on the wire. */
internal class FoundException(val found: Finding) : IllegalStateException(found.code) {
    val finding: Finding get() = found

    fun toRpcException(): JsonRpcException = JsonRpcException(
        code = JsonRpcErrorCodes.REJECTED,
        message = found.code,
        data = ProtocolJson.encodeToJsonElement(Finding.serializer(), found),
    )
}

internal fun refuse(code: FindingKind, vararg args: Any): FoundException =
    FoundException(protocolFinding(code, *args))

internal fun Throwable.finding(): Finding =
    (this as? FoundException)?.found ?: text(message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName)

/** Typed DSL builder compiling Bothy request handlers directly to KMP 1.0 [ExtensionRoute]s. */
internal class BothyRouteTable(private val ownerId: String) {
    private val collected = mutableListOf<ExtensionRoute>()

    fun <P, R> on(method: RequestMethod<P, R>, handler: suspend (P) -> R) {
        collected += ExtensionRoute(method.name, ownerId = ownerId) { raw, _ ->
            try {
                val params = ProtocolJson.decodeFromJsonElement(method.params, raw ?: JsonObject(emptyMap()))
                val result = handler(params)
                ProtocolJson.encodeToJsonElement(method.result, result)
            } catch (found: FoundException) {
                throw found.toRpcException()
            }
        }
    }

    fun build(): List<ExtensionRoute> = collected.toList()
}

/** Modular group of Bothy extension routes installed into a KMP 1.0 [cc.noharry.agent.appserver.plugin.PluginRegistrar]. */
internal interface BothyRouteModule {
    fun BothyRouteTable.install()
}

internal fun BothyRouteModule.toExtensionRoutes(ownerId: String): List<ExtensionRoute> =
    BothyRouteTable(ownerId).apply { install() }.build()
