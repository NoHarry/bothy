package cc.noharry.agent.appserver.memory

import android.content.Context
import cc.noharry.agent.appserver.protocol.DoneResult
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.FlagParams
import cc.noharry.agent.appserver.protocol.IdParams
import cc.noharry.agent.appserver.protocol.MemoryRequests
import cc.noharry.agent.appserver.protocol.MemorySource
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.MemoryWriteParams
import cc.noharry.agent.appserver.protocol.MemoryWriteResult
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Canonical extension routes for personal memory (`memory/{read,setEnabled,write,delete,clear}`). */
@ExperimentalAppServerApi
fun memoryExtensionRoutes(app: Context, ownerId: String = MemoryPlugin.PLUGIN_ID): List<ExtensionRoute> = listOf(
    ExtensionRoute(MemoryPlugin.MEMORY_READ_METHOD, ownerId) { _, _ ->
        val view = withContext(Dispatchers.IO) {
            MemoryView(enabled = userMemoryEnabled(app), memories = UserMemoryStore.all(app))
        }
        ProtocolJson.encodeToJsonElement(MemoryView.serializer(), view)
    },
    ExtensionRoute(MemoryRequests.SET_ENABLED.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(FlagParams.serializer(), requireNotNull(raw))
        withContext(Dispatchers.IO) { setUserMemoryEnabled(app, params.on) }
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
    ExtensionRoute(MemoryRequests.WRITE.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(MemoryWriteParams.serializer(), requireNotNull(raw))
        val written = withContext(Dispatchers.IO) { writeTypedMemory(app, params) }
        ProtocolJson.encodeToJsonElement(MemoryWriteResult.serializer(), written)
    },
    ExtensionRoute(MemoryRequests.DELETE.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(IdParams.serializer(), requireNotNull(raw))
        withContext(Dispatchers.IO) { UserMemoryStore.write(app) { it.forget(params.id) } }
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
    ExtensionRoute(MemoryRequests.CLEAR.name, ownerId) { _, _ ->
        val done = withContext(Dispatchers.IO) { UserMemoryStore.clear(app) }
        ProtocolJson.encodeToJsonElement(DoneResult.serializer(), DoneResult(done))
    },
)

private fun writeTypedMemory(app: Context, params: MemoryWriteParams): MemoryWriteResult {
    val result = UserMemoryStore.write(app) { book ->
        val id = params.id
        if (id == null) book.remember(params.category, params.content, MemorySource.TYPED)
        else book.update(id, params.content, params.category, MemorySource.TYPED)
    }
    return when (result) {
        is MemoryWrite.Saved -> MemoryWriteResult(saved = true, created = result.created)
        is MemoryWrite.Removed -> MemoryWriteResult(saved = true)
        is MemoryWrite.Refused -> MemoryWriteResult(saved = false, refusal = refusal(result))
    }
}
