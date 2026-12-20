package cc.noharry.bothy.server.voice

import android.content.Context
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.protocol.UsageDays
import java.io.File
import java.time.LocalDate
import java.util.UUID
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Bothy-owned peripheral daily usage counters for voice-layer model calls (`voice.judge`, `voice.realtime`, `voice.ack`).
 *
 * Per D11 / B5: voice usage is Bothy's own peripheral concern — it is NEVER written to the core `.flog` session store, NEVER passes
 * through `AgentRuntime` / `PluginUsage`, and core turn finalization never waits for it. Bothy's usage UI sums these
 * daily totals with core `usage/read` totals on display.
 */
internal object VoiceUsageStore {
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun record(
        context: Context,
        model: String,
        usage: ModelUsage,
        day: LocalDate = LocalDate.now(),
    ) {
        val cleanModel = model.trim()
        if (cleanModel.isEmpty()) return
        if (usage.requests <= 0 && usage.inputTokens <= 0 && usage.outputTokens <= 0 &&
            usage.cacheReadTokens <= 0 && usage.cacheWriteTokens <= 0
        ) return
        val app = context.applicationContext
        val dayKey = day.toString()
        synchronized(lock) {
            runCatching {
                val current = readLocked(app)
                val dayMap = current[dayKey].orEmpty().toMutableMap()
                dayMap[cleanModel] = (dayMap[cleanModel] ?: ModelUsage()) + usage
                val updated = current.toMutableMap().apply { put(dayKey, dayMap) }
                writeLocked(app, updated)
            }.onFailure { error ->
                VoiceLog.w(TAG, "voice usage write skipped: ${error.javaClass.simpleName}")
            }
        }
    }

    fun read(context: Context): UsageDays {
        val app = context.applicationContext
        return synchronized(lock) {
            runCatching { readLocked(app) }.getOrDefault(emptyMap())
        }
    }

    internal fun clear(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            runCatching {
                val dir = File(app.filesDir, DIR_NAME)
                dir.listFiles()?.forEach { it.delete() }
                dir.delete()
            }
        }
    }

    private fun storeFile(context: Context): File = File(File(context.filesDir, DIR_NAME), FILE_NAME)

    private fun readLocked(context: Context): UsageDays {
        val file = storeFile(context)
        if (!file.isFile) return emptyMap()
        val text = file.readText(Charsets.UTF_8)
        if (text.isBlank()) return emptyMap()
        return runCatching { json.decodeFromString<UsageDays>(text) }.getOrDefault(emptyMap())
    }

    private fun writeLocked(context: Context, days: UsageDays) {
        val target = storeFile(context)
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, ".${FILE_NAME}.${UUID.randomUUID()}.tmp")
        temp.writeText(json.encodeToString(days), Charsets.UTF_8)
        if (!temp.renameTo(target)) {
            target.writeText(json.encodeToString(days), Charsets.UTF_8)
            temp.delete()
        }
    }

    private const val DIR_NAME = "voice-usage"
    private const val FILE_NAME = "daily.json"
    private const val TAG = "DebugVoice"
}
