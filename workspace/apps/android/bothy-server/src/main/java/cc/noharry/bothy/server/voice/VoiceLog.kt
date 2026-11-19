package cc.noharry.bothy.server.voice
import android.util.Log
import cc.noharry.bothy.server.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The voice's log lines (wake, recording, gates, turns, end-to-end), written to logcat in debug builds only
 * ([BuildConfig.DEBUG]) and kept in memory so 问题反馈 and log uploads carry timing and state diagnostics. Recognized
 * speech text is never logged here or to release logcat (S-B5 / D5); only lengths and statuses are recorded. The last
 * [MAX_LINES] stay for this process only. Thread-safe.
 */
internal object VoiceLog {
    private val lines = ArrayDeque<String>()
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun i(tag: String, message: String) {
        if (BuildConfig.DEBUG) runCatching { Log.i(tag, message) }
        keep("I", tag, message)
    }

    fun w(tag: String, message: String) {
        if (BuildConfig.DEBUG) runCatching { Log.w(tag, message) }
        keep("W", tag, message)
    }

    fun e(tag: String, message: String) {
        if (BuildConfig.DEBUG) runCatching { Log.e(tag, message) }
        keep("E", tag, message)
    }

    /** The kept lines, oldest first. */
    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }

    private fun keep(level: String, tag: String, message: String) {
        synchronized(lines) {
            lines.addLast("${stamp.format(Date())} $level $tag: $message")
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
    }

    /** About an hour of a busy voice session's lines; ~150 KB. */
    private const val MAX_LINES = 1_500
}
