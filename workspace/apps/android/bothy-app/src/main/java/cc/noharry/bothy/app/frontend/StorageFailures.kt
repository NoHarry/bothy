package cc.noharry.bothy.app.frontend

import android.content.Context
import android.widget.Toast
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.bothy.app.R
import cc.noharry.bothy.protocol.BothyState
import cc.noharry.bothy.protocol.ConversationItem
import cc.noharry.bothy.protocol.TranscriptRole
import cc.noharry.bothy.protocol.isTurnStart

/**
 * The device's storage would not take a write: a request the server refused with [JsonRpcErrorCodes.STORAGE_FAILED]
 * (new chat, clear), or an error row of a turn or of background work that carries the runtime's `STORAGE_FAILED` code.
 * Both are worded the same, as something the person can act on, instead of the code and its stack.
 */
internal object StorageFailures {
    /** An error row's text starting with the code, after its title at most ("Runtime: STORAGE_FAILED: …"). */
    private val CODED_ROW = Regex("""^(?:[^:\n]{1,80}: )?STORAGE_FAILED\b""")

    /** The log's own note on a turn whose end it never got ("PROCESS_ENDED: The app stopped before the turn ended."). */
    private val PROCESS_ENDED_ROW = Regex("""^(?:[^:\n]{1,80}: )?PROCESS_ENDED\b""")

    /** What a client says for the rows it words: the storage, and a turn the app did not see end. */
    class Words(val storage: String, val processEnded: String)

    fun isStorageRow(item: ConversationItem): Boolean = isError(item, CODED_ROW)

    private fun isProcessEndedRow(item: ConversationItem): Boolean = isError(item, PROCESS_ENDED_ROW)

    private fun isError(item: ConversationItem, code: Regex): Boolean =
        item is ConversationItem.MessageItem && item.role == TranscriptRole.ERROR && code.containsMatchIn(item.content)

    fun isStorageRefusal(refused: JsonRpcException): Boolean = refused.code == JsonRpcErrorCodes.STORAGE_FAILED

    /** [state] with its storage and ended-turn rows worded as [words]. */
    fun worded(state: BothyState, words: Words): BothyState {
        if (!needsWords(state.items)) return state
        return state.copy(items = wordedItems(state.items, words))
    }

    private fun needsWords(items: List<ConversationItem>): Boolean = items.any { isStorageRow(it) || isProcessEndedRow(it) }

    /**
     * [items] turn by turn. A turn's storage rows show once (a full disk puts the turn's own there and each plugin's,
     * N4). Its "PROCESS_ENDED" row says the storage words when the turn had a storage failure, as the app did not stop
     * (N3); otherwise [Words.processEnded], in the person's language, not the log's English and code.
     */
    internal fun wordedItems(items: List<ConversationItem>, words: Words): List<ConversationItem> {
        val out = ArrayList<ConversationItem>(items.size)
        var start = 0
        while (start < items.size) {
            var end = start + 1
            while (end < items.size && !items[end].isTurnStart) end++
            val turn = items.subList(start, end)
            val storage = turn.any(::isStorageRow)
            var said = false
            turn.forEach { item ->
                when {
                    isStorageRow(item) || storage && isProcessEndedRow(item) ->
                        if (!said) out += (item as ConversationItem.MessageItem).copy(content = words.storage).also { said = true }
                    isProcessEndedRow(item) -> out += (item as ConversationItem.MessageItem).copy(content = words.processEnded)
                    else -> out += item
                }
            }
            start = end
        }
        return out
    }

    /** Says so where the person is, for a request the storage refused. */
    fun show(context: Context) {
        Toast.makeText(context, context.getString(R.string.storage_full), Toast.LENGTH_LONG).show()
    }

    /** The words [context]'s language gives. */
    fun words(context: Context): Words = Words(context.getString(R.string.storage_full), context.getString(R.string.turn_process_ended))
}
