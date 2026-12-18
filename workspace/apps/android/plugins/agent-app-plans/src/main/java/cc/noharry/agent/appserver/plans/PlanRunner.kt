package cc.noharry.agent.appserver.plans

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.Plan
import cc.noharry.agent.appserver.protocol.PlanDraft
import cc.noharry.agent.appserver.protocol.PlanFiring
import cc.noharry.agent.appserver.protocol.listing
import cc.noharry.agent.appserver.protocol.nextDueMillis
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class PlanRuntimeSession(
    val app: Context,
    val mcpBridge: PlanMcpBridge,
    val deliverySink: PlanDeliverySink,
    val approvalMode: () -> ConfirmationMode,
)

/** Manages timed & watched plans, alarm scheduling, firing replay, and host delivery. */
internal object PlanRunner {
    private val mutablePlans = MutableStateFlow<List<Plan>>(emptyList())
    private val mutableHistory = MutableStateFlow<List<PlanFiring>>(emptyList())
    val plans: StateFlow<List<Plan>> = mutablePlans
    val history: StateFlow<List<PlanFiring>> = mutableHistory
    var zone: () -> ZoneId = ZoneId::systemDefault
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
        Log.w(TAG, "plan runner failed: ${error.javaClass.simpleName}")
        reportFailure("plan runner", error)
    })
    private val lock = Mutex()
    private val effectLock = Mutex()
    private var retryAt = 0L
    @Volatile private var ledger: PlanLedger? = null
    @Volatile private var current = PlanLogState()
    @Volatile private var activeSession: PlanRuntimeSession? = null
    val running: Boolean get() = activeSession != null

    fun start(
        app: Context,
        mcpBridge: PlanMcpBridge,
        deliverySink: PlanDeliverySink,
        approvalMode: () -> ConfirmationMode,
    ) {
        val target = PlanLedger(File(app.filesDir, PLAN_FILE))
        ledger = target
        activeSession = PlanRuntimeSession(app, mcpBridge, deliverySink, approvalMode)
        val initial = target.load()
        settle(app, initial, target)
        init(app)
    }

    fun stop(context: Context) {
        activeSession = null
        ledger = null
        letGo(context.applicationContext ?: context)
    }

    fun init(context: Context) {
        val app = context.applicationContext ?: context
        scope.launch { check(app) }
    }

    private fun letGo(app: Context) {
        schedule(app, emptyList())
        PlanWatcher.refresh(app, emptyList())
    }

    internal fun forgetBook() {
        ledger = null
        current = PlanLogState()
        mutablePlans.value = emptyList()
        mutableHistory.value = emptyList()
    }

    fun book(context: Context): PlanBook = PlanBook(initialPlans = current.plans, initialHistory = current.history)

    suspend fun loadPlans(): List<Plan> = lock.withLock {
        val target = requireNotNull(ledger) { "Plans are not running" }
        target.load().also { current = it }.plans
    }

    suspend fun <T> write(context: Context, change: (PlanBook) -> T): T = lock.withLock {
        val target = requireNotNull(ledger) { "Plans are not running" }
        try {
            target.change(change)
        } finally {
            settle(context.applicationContext ?: context, target.state(), target)
        }
    }

    suspend fun setEnabled(context: Context, id: String, enabled: Boolean) {
        val now = System.currentTimeMillis()
        write(context) { it.update(id) { plan -> if (enabled) plan.resumed(now) else plan.copy(enabled = false) } }
    }

    suspend fun create(context: Context, draft: PlanDraft): Result<Plan> {
        pageTriggerError(draft.trigger, System.currentTimeMillis())?.let { return Result.failure(IllegalArgumentException(it)) }
        return runCatching { write(context) { it.add(draft.title, draft.message, draft.instruction, draft.trigger, said = null) } }
            .getOrElse { if (it is CancellationException) throw it else Result.failure(it) }
    }

    suspend fun delete(context: Context, id: String) {
        write(context) { it.remove(id) }
    }

    suspend fun check(context: Context) = backgroundFailure("check") {
        val app = context.applicationContext ?: context
        val sess = activeSession ?: return@backgroundFailure letGo(app)
        val target = ledger ?: return@backgroundFailure
        lock.withLock {
            if (activeSession !== sess) return@withLock
            val state = target.load()
            val now = System.currentTimeMillis()
            try {
                state.plans.forEach { plan ->
                    when (val due = plan.dueAt(now, zone())) {
                        is PlanDue.Fire -> target.recordFired(plan, due.dueAtMillis, now, due.late, null)
                        is PlanDue.Miss -> target.recordMissed(plan.id, due.dueAtMillis, due.paused)
                        null -> Unit
                    }
                }
                retryAt = 0L
            } catch (error: Exception) {
                retryAt = now + CHECK_RETRY_MS
                throw error
            } finally {
                settle(app, target.state(), target)
            }
        }
        process(sess, target)
    }

    fun conditionMet(context: Context, planId: String, reading: String?) {
        val app = context.applicationContext ?: context
        scope.launch {
            backgroundFailure("condition") {
                val sess = activeSession ?: return@backgroundFailure
                val target = ledger ?: return@backgroundFailure
                lock.withLock {
                    if (activeSession !== sess) return@withLock
                    val plan = target.load().plans.firstOrNull { it.id == planId && it.active } ?: return@withLock
                    val now = System.currentTimeMillis()
                    target.recordFired(plan, now, now, false, reading)
                    settle(app, target.state(), target)
                }
                process(sess, target)
            }
        }
    }

    private suspend fun process(sess: PlanRuntimeSession, target: PlanLedger): Unit = effectLock.withLock {
        if (activeSession !== sess) return@withLock
        try {
            runEffects(sess, target)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            scope.launch {
                delay(CHECK_RETRY_MS)
                if (activeSession === sess) backgroundFailure("effects retry") { process(sess, target) }
            }
            throw error
        }
        lock.withLock { if (activeSession === sess) settle(sess.app, target.state(), target) }
    }

    private suspend fun runEffects(sess: PlanRuntimeSession, target: PlanLedger) {
        PlanEffects(
            ledger = target,
            policy = AutomationPolicy.load(sess.app),
            mode = sess.approvalMode(),
            call = { action -> sess.mcpBridge.callAction(action) },
            deliver = { firing ->
                val now = System.currentTimeMillis()
                val delivery = planDelivery(firing.plan, firing.dueAt, firing.late || now - firing.dueAt > LATE_AFTER_MS, firing.reading, now, zone())
                sess.deliverySink.deliver(delivery.display, delivery.reply, delivery.modelText, firing.key)
            },
            notice = { firing ->
                val now = System.currentTimeMillis()
                val delivery = planDelivery(firing.plan, firing.dueAt, firing.late || now - firing.dueAt > LATE_AFTER_MS, firing.reading, now, zone())
                sess.deliverySink.onNotice(planNoticeEntry(firing.plan, delivery.reply))
            },
            active = { activeSession === sess },
            ran = { firing, lines -> sess.deliverySink.onActionsRan(firing.plan.id, listing(lines)) },
        ).recover()
    }

    fun pauseRunaway(context: Context, planId: String) {
        val app = context.applicationContext ?: context
        scope.launch {
            backgroundFailure("pause") {
                lock.withLock {
                    val target = ledger ?: return@withLock
                    target.recordRunaway(planId)
                    settle(app, target.state(), target)
                }
            }
        }
    }

    private suspend inline fun backgroundFailure(what: String, block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Log.w(TAG, "$what failed: ${error.javaClass.simpleName}")
            reportFailure(what, error)
        }
    }

    internal fun reportFailure(what: String, error: Throwable) {
        val sess = activeSession ?: return
        runCatching { sess.deliverySink.onFailure("plans $what", error) }
    }

    private fun settle(app: Context, state: PlanLogState, target: PlanLedger) {
        if (ledger !== target || !running) return
        current = state
        mutablePlans.value = state.plans
        mutableHistory.value = state.history
        schedule(app, state.plans)
        PlanWatcher.refresh(app, state.plans)
    }

    private fun schedule(app: Context, plans: List<Plan>) {
        val now = System.currentTimeMillis()
        val next = plans.mapNotNull { it.nextDueMillis(now, zone().utcOffsetAt(now)) }.minOrNull()
        val alarms = app.getSystemService(AlarmManager::class.java) ?: return
        val pending = PendingIntent.getBroadcast(
            app, 0, Intent(app, PlanAlarmReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (next == null) { alarms.cancel(pending); return }
        val at = maxOf(next, now + MIN_ALARM_DELAY_MS, retryAt)
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()
        if (exact) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
        else alarms.setWindow(AlarmManager.RTC_WAKEUP, at, INEXACT_WINDOW_MS, pending)
    }
}

class PlanAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
            Log.w(TAG, "plan alarm failed: ${error.javaClass.simpleName}")
            PlanRunner.reportFailure("alarm", error)
        }).launch {
            try { PlanRunner.check(context) } finally { pending.finish() }
        }
    }
}

internal fun planReminderSteer(reply: String): String = modelText(
    "【计划提醒】用户之前安排的提醒现在到点了。在这一轮的回复里把它原样告诉用户：「$reply」",
    "[Plan reminder] A reminder the user set is due now. In this turn's reply, tell the user exactly: \"$reply\"",
)

internal data class PlanDelivery(val display: String, val reply: String, val modelText: String?)

internal fun planDelivery(plan: Plan, dueAt: Long, late: Boolean, reading: String?, now: Long, zone: ZoneId): PlanDelivery {
    val watch = plan.trigger.watch()
    val lead = when {
        late -> Instant.ofEpochMilli(dueAt).atZone(zone).let { at ->
            modelText("你之前让我${at.format(CLOCK_TEXT)}提醒你：", "You asked me to remind you at ${at.format(CLOCK_PLAIN)}: ")
        }
        watch != null && watch.op.numeric -> if (plan.message.namesReading(watch.text)) "" else modelText("${watch.text}了，", "${watch.text}: ")
        watch != null || plan.message.startsWith("提醒") || plan.message.startsWith("remind", ignoreCase = true) -> ""
        else -> modelText("提醒你：", "Reminder: ")
    }
    val reply = if (plan.message.isNotBlank()) lead + plan.message
    else modelText("到点了，我来办：${plan.instruction.orEmpty()}", "It is time; I am on it: ${plan.instruction.orEmpty()}")
    val forModel = plan.instruction?.let { task ->
        val current = if (watch != null && reading != null) modelText("（现在 ${watch.field} 是 $reading）", " (${watch.field} is $reading now)") else ""
        val trigger = plan.trigger.describe(now, zone)
        modelText(
            "${PLAN_DUE_MARK_ZH}用户之前安排的计划「${plan.title}」（$trigger）到了$current，现在去办：$task。" +
                "办完用一两句话告诉用户；用户此刻没有说话，不要追问。",
            "$PLAN_DUE_MARK_EN The plan \"${plan.title}\" the user set ($trigger) is due$current. Do it now: $task. " +
                "Then tell the user in a sentence or two; the user did not just speak, so ask nothing.",
        )
    }
    return PlanDelivery(display = modelText("计划 · ", "Plan · ") + plan.title, reply = reply, modelText = forModel)
}

private const val PLAN_FILE = "plans/plans.json"
private const val MIN_ALARM_DELAY_MS = 1_000L
private const val CHECK_RETRY_MS = 60_000L
private const val INEXACT_WINDOW_MS = 10 * 60 * 1000L
const val PLAN_LOG_TAG = "DebugPlans"
private const val TAG = PLAN_LOG_TAG
private val CLOCK_TEXT: DateTimeFormatter = DateTimeFormatter.ofPattern(" HH:mm ")
private val CLOCK_PLAIN: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private const val PLAN_DUE_MARK_ZH = "【计划到点】"
private const val PLAN_DUE_MARK_EN = "[Plan due]"

fun String.isPlanRun(): Boolean = startsWith(PLAN_DUE_MARK_ZH) || startsWith(PLAN_DUE_MARK_EN)

private fun String.namesReading(watchText: String): Boolean =
    if (watchText.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }) {
        watchText.take(2) in this
    } else {
        watchText.split(' ').firstOrNull { it.length > 2 }?.let { contains(it, ignoreCase = true) } == true
    }
