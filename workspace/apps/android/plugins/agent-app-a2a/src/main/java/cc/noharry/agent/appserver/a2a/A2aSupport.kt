package cc.noharry.agent.appserver.a2a

import android.content.Context
import cc.noharry.agent.SteerResult
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.appserver.protocol.A2aClientState
import cc.noharry.agent.appserver.protocol.A2aModuleState
import cc.noharry.agent.appserver.protocol.DelegationView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.Serializable

@Serializable
data class A2aReadResult(
    val a2aClients: A2aModuleState = A2aModuleState(),
    val a2aClient: A2aClientState = A2aClientState(),
    val delegations: List<DelegationView> = emptyList(),
)

/** Events streamed by a host running an inbound A2A task. */
sealed interface A2aTurnMessage {
    data class Runtime(val event: TurnEvent) : A2aTurnMessage
    data class Speech(val text: String, val final: Boolean) : A2aTurnMessage
    data class ToolStatus(val phase: String, val name: String, val callId: String) : A2aTurnMessage
    data class Failure(val reason: String) : A2aTurnMessage
    data object Stopped : A2aTurnMessage
    data class ObserverIssue(val reason: String) : A2aTurnMessage
    data object Ended : A2aTurnMessage
}

interface A2aTurnSubscription : AutoCloseable {
    val events: ReceiveChannel<A2aTurnMessage>
}

/** Host seam executing inbound A2A server turns without coupling the plugin to server internals. */
interface A2aOutsideTurnRunner {
    fun follow(taskId: String): A2aTurnSubscription
    suspend fun run(input: String, taskId: String, sessionId: String)
    suspend fun input(sessionId: String, taskId: String, messageId: String, text: String, questionId: String?): SteerResult =
        SteerResult.NOT_RUNNING
    suspend fun cancel(sessionId: String, taskId: String) = Unit

    companion object {
        val NOOP: A2aOutsideTurnRunner = object : A2aOutsideTurnRunner {
            override fun follow(taskId: String): A2aTurnSubscription = object : A2aTurnSubscription {
                override val events: ReceiveChannel<A2aTurnMessage> =
                    kotlinx.coroutines.channels.Channel<A2aTurnMessage>(1).apply { trySend(A2aTurnMessage.Ended); close() }
                override fun close() = Unit
            }
            override suspend fun run(input: String, taskId: String, sessionId: String) = Unit
        }
    }
}

/** Host sink receiving settled delegation reports to deliver back into the user's conversation. */
interface A2aDelegationDeliverySink {
    suspend fun deliver(report: A2aReport) = Unit

    companion object {
        val NOOP: A2aDelegationDeliverySink = object : A2aDelegationDeliverySink {}
    }
}

/** Optional voice output hook used by [A2aClientConsole] when a host exposes TTS. */
interface A2aAnnouncer {
    fun announceFirst(text: String): Boolean = false
    fun speakWireSpeech(taskId: String, text: String, final: Boolean) = Unit
    fun stop() = Unit
}

interface A2aVoiceBridge {
    suspend fun ready(context: Context): Boolean = false
    fun createAnnouncer(context: Context, scope: CoroutineScope, onError: (String) -> Unit): A2aAnnouncer? = null
}

internal const val BLOCKED_ANSWER_CODE: String = "BLOCKED_ANSWER"
internal const val A2A_SKILL_SECTION: String = "a2a"
internal const val DELEGATION_TURN_LABEL: String = "delegation"
internal const val USER_TURN_LABEL: String = "user"

internal var a2aModelLanguageOverride: String? = null

internal fun modelText(zh: String, en: String): String =
    if (a2aModelLanguageOverride?.startsWith("zh", ignoreCase = true) == true) zh else en

internal fun lateAnswerText(question: String, answer: String): String =
    modelText("关于「$question」的补充回答：$answer", "Regarding \"$question\": $answer")

internal fun imageExtension(bytes: ByteArray): String = when {
    bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() -> "png"
    bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() -> "webp"
    else -> "jpg"
}

/** Filters conditional `<!-- key -->` / `<!-- no-key -->` markdown blocks by enabled [sections]. */
internal fun String.withSections(sections: Set<String>): String {
    val stack = ArrayDeque<Boolean>()
    val out = ArrayList<String>()
    for (line in lines()) {
        val trimmed = line.trim()
        val marker = if (trimmed.startsWith("<!--") && trimmed.endsWith("-->")) {
            trimmed.removePrefix("<!--").removeSuffix("-->").trim()
        } else {
            null
        }
        when {
            marker != null && marker.startsWith("/") -> if (stack.isNotEmpty()) stack.removeLast()
            marker != null && marker.isNotEmpty() && !marker.contains(' ') -> {
                val active = if (marker.startsWith("no-")) marker.removePrefix("no-") !in sections else marker in sections
                stack.addLast(active)
            }
            stack.all { it } -> out += line
        }
    }
    return out.joinToString("\n")
}
