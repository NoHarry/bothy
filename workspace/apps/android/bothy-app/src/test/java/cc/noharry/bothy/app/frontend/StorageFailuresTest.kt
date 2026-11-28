package cc.noharry.bothy.app.frontend

import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** M2: the storage failure's code, in a refusal or an error row, is worded for the person on every screen. */
class StorageFailuresTest {
    private val words = "存储空间不足，请清理后重试"
    private val ended = "这一轮没有完成：应用在它结束前停止了"
    private val both = StorageFailures.Words(words, ended)
    private fun error(id: Long, text: String) = ConversationItem.MessageItem(id, TranscriptRole.ERROR, text)
    private fun asked(id: Long) = ConversationItem.TurnHeader(id, "You", "q$id", "q$id")
    private fun shown(items: List<ConversationItem>) = items.map { (it as? ConversationItem.MessageItem)?.content ?: (it as ConversationItem.TurnHeader).fullText }

    @Test fun errorRowsCarryingTheCodeAreWordedAndOthersStayAsTheyAre() {
        val coded = listOf(
            error(1, "STORAGE_FAILED: the thread's log could not be written. The log could not be committed."),
            error(2, "Runtime: STORAGE_FAILED: the thread's log could not be written."),
            error(3, "STORAGE_FAILED: Starting the conversation: the device's storage would not take the write."),
        )
        val others = listOf(
            error(4, "LOG_LOCKED: another process writes the log store."),
            error(5, "Runtime: the model said STORAGE_FAILED somewhere in the middle of a long sentence: kept"),
            ConversationItem.MessageItem(6, TranscriptRole.ASSISTANT, "STORAGE_FAILED: an answer is not an error row"),
        )
        val state = ServerState(items = coded + others, threads = mapOf("other" to listOf(error(7, "STORAGE_FAILED: x"), others[0])))
        val shown = StorageFailures.worded(state, both)
        // One storage failure shows once in its turn: the three coded rows read as one (N4).
        assertEquals(listOf(words), shown.items.take(1).map { (it as ConversationItem.MessageItem).content })
        assertEquals(others, shown.items.drop(1))
        assertEquals(listOf(words, others[0].content), shown.threads.getValue("other").map { (it as ConversationItem.MessageItem).content })
    }

    @Test fun eachTurnSaysItsStorageFailureOnce() {
        val items = listOf(
            asked(1),
            error(2, "STORAGE_FAILED: Plugin cards: the device's storage would not take the write."),
            error(3, "STORAGE_FAILED: The turn could not be logged."),
            error(4, "STORAGE_FAILED: Plugin plans: the device's storage would not take the write."),
            asked(6),
            error(7, "STORAGE_FAILED: The turn could not be logged."),
        )
        assertEquals(listOf("q1", words, "q6", words), shown(StorageFailures.wordedItems(items, both)))
    }

    @Test fun eachTurnSaysItsStorageFailureOnceAndAnEndedTurnAfterOneSaysTheStorageNotTheAppStopped() {
        val items = listOf(
            asked(1),
            error(2, "STORAGE_FAILED: Plugin cards: the device's storage would not take the write."),
            error(3, "STORAGE_FAILED: The turn could not be logged."),
            error(4, "STORAGE_FAILED: Plugin plans: the device's storage would not take the write."),
            error(5, "PROCESS_ENDED: The app stopped before the turn ended."),
            asked(6),
            error(7, "STORAGE_FAILED: The turn could not be logged."),
            asked(8),
            error(9, "PROCESS_ENDED: The app stopped before the turn ended."),
        )
        assertEquals(listOf("q1", words, "q6", words, "q8", ended), shown(StorageFailures.wordedItems(items, both)))
    }

    @Test fun aStateWithoutStorageRowsIsHandedOnAsItIs() {
        val state = ServerState(items = listOf(error(1, "Runtime: timed out")))
        assertSame(state, StorageFailures.worded(state, both))
    }

    @Test fun onlyTheStorageCodeIsAStorageRefusal() {
        assertTrue(StorageFailures.isStorageRefusal(JsonRpcException(JsonRpcErrorCodes.STORAGE_FAILED, "full")))
        assertFalse(StorageFailures.isStorageRefusal(JsonRpcException(JsonRpcErrorCodes.INTERNAL_ERROR, "STORAGE_FAILED: x")))
    }
}
