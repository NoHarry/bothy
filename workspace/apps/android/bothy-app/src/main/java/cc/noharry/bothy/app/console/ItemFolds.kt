package cc.noharry.bothy.app.console

import cc.noharry.bothy.protocol.ConversationItem
import cc.noharry.bothy.protocol.foldedByDefault

/**
 * The items the person opened or folded, per session, for as long as the process lives. A screen's own connection
 * keeps them only until the activity is recreated (a rotation, a fold, a language change) or the session switches.
 * Main thread.
 */
internal object ItemFolds {
    private val bySession = mutableMapOf<String, Map<Long, Boolean>>()

    fun set(sessionId: String, itemId: Long, folded: Boolean) {
        bySession[sessionId] = bySession[sessionId].orEmpty() + (itemId to folded)
    }

    /** Remembered folds for [sessionId], with any [current] connection overrides taking precedence. */
    fun forSession(sessionId: String, current: Map<Long, Boolean> = emptyMap()): Map<Long, Boolean> =
        bySession[sessionId].orEmpty() + current

    fun isFolded(
        sessionId: String,
        item: ConversationItem,
        current: Map<Long, Boolean> = emptyMap(),
    ): Boolean = current[item.id] ?: bySession[sessionId]?.get(item.id) ?: item.foldedByDefault

    internal fun clearForTest() = bySession.clear()
}
