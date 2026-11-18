package cc.noharry.bothy.server.voice.realtime

import cc.noharry.bothy.server.voice.VoiceHistory
import cc.noharry.bothy.server.voice.VoiceHistoryTarget
import cc.noharry.bothy.voice.VoiceHandOver
import cc.noharry.bothy.voice.VoiceHandOverMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/** ASR is transient. An uncorrelated response cannot accept either side of overlapping inputs. */
internal class RealtimeInputHistory(
    private val scope: CoroutineScope,
) {
    private var item: String? = null
    private var target: VoiceHistoryTarget? = null
    private var pending: RealtimeHeard? = null
    private var outstanding = false
    private var hearing = false
    private var ambiguous = false
    private var noIdOverlap = false
    private val retired = LinkedHashSet<String>()
    private var accepted: RealtimeHeard? = null
    private var replyRecorded = false
    var receipt: Deferred<Boolean>? = null
        private set
    val acceptedWords: String? get() = accepted?.turn?.text
    val acceptedThread: String? get() = accepted?.target?.thread
    val uncorrelated: Boolean get() = ambiguous || (item == null && noIdOverlap)

    fun begin(itemId: String?) {
        if ((outstanding || target != null) && (itemId == null || item == null)) noIdOverlap = true
        retire()
        ambiguous = outstanding || target != null || (itemId == null && noIdOverlap)
        hearing = true
        pending = null
        accepted = null
        replyRecorded = false
        receipt = null
        item = itemId
        target = VoiceHistory.target()
    }

    fun matches(itemId: String?): Boolean =
        if (itemId == null) !noIdOverlap else itemId !in retired && (item == null || itemId == item)

    fun heard(text: String, from: Long, until: Long, itemId: String?) {
        if (!matches(itemId)) return
        if (pending != null) ambiguous = true
        item = itemId ?: item
        hearing = false
        pending = RealtimeHeard(VoiceHandOver(text, VoiceHandOverMode.NEW_TURN,
            startMs = from, endMs = until, engine = "seeduplex"), target ?: VoiceHistory.target())
        outstanding = true
    }

    fun accept(): RealtimeHeard? {
        val next = pending?.takeUnless { ambiguous } ?: return null
        pending = null
        accepted = next
        receipt = scope.async {
            try { VoiceHistory.accepted(next.turn, next.target) } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                cc.noharry.bothy.server.voice.VoiceLog.w("DebugRealtime", "accepted speech history unavailable: ${failure.javaClass.simpleName}")
                false
            }
        }
        return next
    }

    fun reply(): RealtimeHeard? = accepted?.takeUnless { replyRecorded }?.also { replyRecorded = true }

    fun responseDone() {
        // A response can end while a newer ASR is still in progress. It cannot clear or confirm that input.
        if (hearing) { ambiguous = true; outstanding = false; return }
        retire()
        clear()
    }

    fun reject() {
        retire()
        clear()
    }

    private fun retire() {
        item?.let { retired += it }
        while (retired.size > 64) retired.remove(retired.first())
    }

    fun discard() {
        clear()
        retired.clear()
        noIdOverlap = false
    }

    private fun clear() {
        pending = null
        accepted = null
        replyRecorded = false
        target = null
        receipt = null
        item = null
        outstanding = false
        hearing = false
        ambiguous = false
    }
}

internal data class RealtimeHeard(val turn: VoiceHandOver, val target: VoiceHistoryTarget)
