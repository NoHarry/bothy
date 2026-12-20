package cc.noharry.agent.appserver.a2a

import android.content.Context
import android.util.Log
import cc.noharry.agent.SteerResult
import cc.noharry.agent.a2a.server.A2aInputReceipt
import cc.noharry.agent.a2a.server.A2aOutput
import cc.noharry.agent.a2a.server.A2aRequest
import cc.noharry.agent.a2a.server.A2aRequestHandler
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.TurnEvent
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Transport adapter bridging inbound A2A server requests onto [A2aOutsideTurnRunner]. */
internal class AppA2aRequestHandler(
    context: Context,
    private val host: A2aHost,
    private val turns: A2aOutsideTurnRunner,
) : A2aRequestHandler {
    private val context = context.applicationContext ?: context
    private val running = ConcurrentHashMap<String, String>()

    override suspend fun postInput(request: A2aRequest, messageId: String, text: String, questionId: String?): A2aInputReceipt =
        when (turns.input("a2a-${request.contextId}", request.taskId, messageId, text, questionId)) {
            SteerResult.ACCEPTED -> A2aInputReceipt(true)
            SteerResult.NOT_RUNNING -> A2aInputReceipt(false, code = "RUN_NOT_ACTIVE")
            SteerResult.QUESTION_NOT_FOUND -> A2aInputReceipt(false, code = "QUESTION_NOT_FOUND")
            SteerResult.EMPTY_INPUT -> A2aInputReceipt(false, code = "EMPTY_INPUT")
            SteerResult.QUEUE_FULL -> A2aInputReceipt(false, code = "QUEUE_FULL")
            SteerResult.REQUEST_ID_CONFLICT -> A2aInputReceipt(false, code = "REQUEST_ID_CONFLICT")
            SteerResult.TURN_MISMATCH -> A2aInputReceipt(false, code = "TURN_MISMATCH")
        }

    override fun execute(request: A2aRequest): Flow<A2aOutput> = flow {
        host.intercept(request.metadata)?.let { ended ->
            emit(ended)
            return@flow
        }
        val sessionId = "a2a-${request.contextId}"
        val subscription = turns.follow(request.taskId)
        val mirror = A2aClientConsole.mirror(context, request)
        var result: A2aOutput.Result? = null
        try {
            if (mirror != null) announceInbound(request.metadata)
            running[request.taskId] = sessionId
            turns.run(request.text, request.taskId, sessionId)
            for (message in subscription.events) {
                if (message == A2aTurnMessage.Ended) break
                if (message is A2aTurnMessage.Runtime && (message.event as? TurnEvent.ItemStarted)?.item is SessionItem.Approval) {
                    result = A2aOutput.Result(
                        modelText("操作需要本地确认，A2A 入口暂不支持批准", "The action needs a confirmation on the device, which A2A cannot give"),
                        A2aOutput.State.REJECTED,
                    )
                    turns.cancel(sessionId, request.taskId)
                    continue
                }
                val output = a2aExecutionOutput(message) ?: continue
                if (output is A2aOutput.Result) {
                    if (result?.state != A2aOutput.State.REJECTED) result = output
                } else {
                    mirror?.publish(output)
                    emit(output)
                }
            }
            val terminal = result ?: A2aOutput.Result(modelText("运行结束但没有终态结果", "The run ended without a result"), A2aOutput.State.FAILED)
            mirror?.publish(terminal)
            emit(terminal)
        } finally {
            mirror?.close()
            subscription.close()
            running.remove(request.taskId)
            withContext(NonCancellable) { turns.cancel(sessionId, request.taskId) }
        }
    }.flowOn(Dispatchers.IO)

    fun stopAll() {
        val stopping = running.toMap()
        if (stopping.isEmpty()) return
        CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
            Log.w(TAG, "stopAll failed (${error.javaClass.simpleName})")
        }).launch { stopping.forEach { (taskId, sessionId) -> turns.cancel(sessionId, taskId) } }
    }

    private suspend fun announceInbound(metadata: Map<String, String>) {
        try {
            host.inboundStarted(metadata)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "The host's inboundStarted failed; the task runs", failure)
        }
    }
}

private const val TAG = "AppA2a"

internal fun a2aExecutionOutput(message: A2aTurnMessage): A2aOutput? = when (message) {
    is A2aTurnMessage.Runtime -> a2aRuntimeOutput(message.event)
    is A2aTurnMessage.Speech -> A2aOutput.Speech(message.text, message.final)
    is A2aTurnMessage.ToolStatus -> A2aOutput.Status(
        "${message.name} " + when (message.phase) {
            "started" -> modelText("正在调用", "calling")
            "completed" -> modelText("调用完成", "done")
            else -> modelText("调用失败", "failed")
        },
        message.phase, message.name, message.callId,
    )
    is A2aTurnMessage.Failure ->
        A2aOutput.Result(modelText("执行服务失败，请查看设备日志", "The run failed; see the device's log"), A2aOutput.State.FAILED)
    A2aTurnMessage.Stopped -> A2aOutput.Result(modelText("任务已取消", "Task cancelled"), A2aOutput.State.CANCELED)
    is A2aTurnMessage.ObserverIssue ->
        A2aOutput.Status(modelText("展示订阅中断，执行继续", "The display subscription broke; the run goes on"), "observer-failed")
    A2aTurnMessage.Ended -> null
}
