package cc.noharry.bothy.app.frontend

import android.content.Context
import android.widget.Toast
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.bothy.app.R

/**
 * The device's storage would not take a write: a request the server refused with [JsonRpcErrorCodes.STORAGE_FAILED]
 * (new chat, clear), or an error row of a turn or of background work that carries the runtime's `STORAGE_FAILED` code.
 * Both are worded the same, as something the person can act on, instead of the code and its stack.
 */
internal object StorageFailures {
    /** An error row's text starting with the code, after its title at most ("Runtime: STORAGE_FAILED: …"). */
    private val CODED_ROW = Regex("""^(?:[^:\n]{1,80}: )?STORAGE_FAILED\b""")

    fun isStorageRow(item: ConversationItem): Boolean =
        item is ConversationItem.MessageItem && item.role == TranscriptRole.ERROR && CODED_ROW.containsMatchIn(item.content)

    fun isStorageRefusal(refused: JsonRpcException): Boolean = refused.code == JsonRpcErrorCodes.STORAGE_FAILED

    /** [state] with its storage rows, the selected thread's and the followed ones', worded as [words]. */
    fun worded(state: ServerState, words: String): ServerState {
        val threads = state.threads.takeIf { all -> all.values.any { items -> items.any(::isStorageRow) } }
        if (threads == null && state.items.none(::isStorageRow)) return state
        return state.copy(
            items = state.items.map { word(it, words) },
            threads = threads?.mapValues { (_, items) -> items.map { word(it, words) } } ?: state.threads,
        )
    }

    /** Says so where the person is, for a request the storage refused. */
    fun show(context: Context) {
        Toast.makeText(context, context.getString(R.string.storage_full), Toast.LENGTH_LONG).show()
    }

    private fun word(item: ConversationItem, words: String): ConversationItem =
        if (isStorageRow(item)) (item as ConversationItem.MessageItem).copy(content = words) else item
}
