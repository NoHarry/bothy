package cc.noharry.agent.appserver.plans
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.Plan
import cc.noharry.agent.appserver.protocol.PlanDraft
import cc.noharry.agent.appserver.protocol.PlanEnd
import cc.noharry.agent.appserver.protocol.PlanFiring
import cc.noharry.agent.appserver.protocol.PlanTrigger
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.appserver.protocol.listing
import cc.noharry.agent.appserver.protocol.nextDueMillis
import cc.noharry.agent.appserver.runtime.modelText
import cc.noharry.agent.appserver.server.Delivery
import cc.noharry.agent.appserver.server.PluginContext
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Runs the plans (owner 2026-10-15: 「可以开始计划的模块，这个模块要有可见性」): rebuilds them from durable host facts and
 * keeps a cache under `files/plans/`, wakes the app at the next due time with an exact alarm ([PlanAlarmReceiver]; inexact where the system
 * grants no exact alarms), fires or gives up what came due, and has [PlanWatcher] read the device for condition plans.
 * A plan coming due chimes and shows in [PlanNotice] for five seconds, then is spoken as written, without the model (a
 * reminder), or becomes a turn the assistant runs (a task), handed to the conversation through the plugin
 * ([PluginContext.deliver]). Only while [PlansPlugin] runs ([start], [stop]). The log names plans by id only.
 */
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
    private val lock = kotlinx.coroutines.sync.Mutex()
    private val effectLock = kotlinx.coroutines.sync.Mutex()
    private var retryAt = 0L
    @Volatile private var ledger: PlanLedger? = null
    @Volatile private var current = PlanLogState()
    @Volatile private var plugin: PluginContext? = null
    val running: Boolean get() = plugin != null

    fun start(ctx: PluginContext) {
        val target = PlanLedger(ctx.facts, File(ctx.app.filesDir, PLAN_FILE))
        ledger = target
        plugin = ctx
        // The plans are on the host stream alone: no conversation is read for them.
        val subscription = target.view.followHost {
            scope.launch { backgroundFailure("refresh") {
                lock.withLock {
                    if (plugin === ctx) settle(ctx.app, target.load(), target)
                }
            } }
        }
        ctx.onStop { subscription.close() }
        init(ctx.app)
    }

    fun stop(context: Context) {
        plugin = null
        ledger = null
        letGo(context.applicationContext)
    }

    fun init(context: Context) {
        scope.launch { check(context.applicationContext) }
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

    /** An already folded, in-memory copy; no caller can accidentally read the JSON cache as authority. */
    fun book(context: Context): PlanBook = PlanBook(initialPlans = current.plans, initialHistory = current.history)

    suspend fun loadPlans(): List<Plan> = lock.withLock {
        val target = requireNotNull(ledger) { "Plans are not running" }
        target.load().also { current = it }.plans
    }

    /** Preserve the tool's coroutine context so the host fact retains its causal call/thread metadata. */
    suspend fun <T> write(context: Context, change: (PlanBook) -> T): T = lock.withLock {
        val target = requireNotNull(ledger) { "Plans are not running" }
        try {
            target.change(change)
        } finally {
            settle(context.applicationContext, target.state(), target)
        }
    }

    suspend fun setEnabled(context: Context, id: String, enabled: Boolean) {
        val now = System.currentTimeMillis()
        write(context) { it.update(id) { plan -> if (enabled) plan.resumed(now) else plan.copy(enabled = false) } }
    }

    suspend fun create(context: Context, draft: PlanDraft): Result<Plan> {
        pageTriggerError(draft.trigger, System.currentTimeMillis())?.let { return Result.failure(IllegalArgumentException(it)) }
        return runCatching { write(context) { it.add(draft.title, draft.message, draft.instruction, draft.trigger, said = null) } }
            .getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it else Result.failure(it) }
    }

    suspend fun delete(context: Context, id: String) { write(context) { it.remove(id) } }

    suspend fun check(context: Context) = backgroundFailure("check") {
        val app = context.applicationContext
        val ctx = plugin ?: return@backgroundFailure letGo(app)
        val target = ledger ?: return@backgroundFailure
        lock.withLock {
            if (plugin !== ctx) return@withLock
            val state = target.load()
            val now = System.currentTimeMillis()
            try {
                state.plans.forEach { plan ->
                    when (val due = plan.dueAt(now, zone())) {
                        is PlanDue.Fire -> fire(target, plan, due.dueAtMillis, due.late, null)
                        is PlanDue.Miss -> target.facts.append(null, "missed", buildJsonObject {
                            put("planId", plan.id); put("dueAt", due.dueAtMillis); put("paused", due.paused)
                        }, "missed:${plan.id}:${due.dueAtMillis}")
                        null -> Unit
                    }
                }
                retryAt = 0L
            } catch (error: Exception) {
                retryAt = now + CHECK_RETRY_MS
                throw error
            } finally { settle(app, target.state(), target) }
        }
        process(ctx, target)
    }

    fun conditionMet(context: Context, planId: String, reading: String?) {
        scope.launch { backgroundFailure("condition") {
            val ctx = plugin ?: return@backgroundFailure
            val target = ledger ?: return@backgroundFailure
            lock.withLock {
                if (plugin !== ctx) return@withLock
                val plan = target.load().plans.firstOrNull { it.id == planId && it.active } ?: return@withLock
                fire(target, plan, System.currentTimeMillis(), false, reading)
                settle(context.applicationContext, target.state(), target)
            }
            process(ctx, target)
        } }
    }

    private suspend fun fire(target: PlanLedger, plan: Plan, dueAt: Long, late: Boolean, reading: String?) {
        val body = target.planBody(plan)
        target.facts.append(null, "fired", buildJsonObject {
            put("planId", plan.id); put("plan", body); put("title", plan.title)
            put("dueAt", dueAt); put("at", System.currentTimeMillis()); put("late", late)
            reading?.let { put("reading", it) }
        }, "fired:${plan.id}:$dueAt")
    }

    private suspend fun process(ctx: PluginContext, target: PlanLedger): Unit = effectLock.withLock {
        if (plugin !== ctx) return@withLock
        try {
            effects(ctx, target)
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            scope.launch {
                kotlinx.coroutines.delay(CHECK_RETRY_MS)
                if (plugin === ctx) backgroundFailure("effects retry") { process(ctx, target) }
            }
            throw error
        }
        lock.withLock { if (plugin === ctx) settle(ctx.app, target.state(), target) }
    }

    private suspend fun effects(ctx: PluginContext, target: PlanLedger) {
        PlanEffects(target, AutomationPolicy.load(ctx.app), ctx.approvalMode,
            call = { action -> callPlanAction(ctx.app, action) },
            deliver = { firing ->
                val now = System.currentTimeMillis()
                val delivery = planDelivery(firing.plan, firing.dueAt, firing.late || now - firing.dueAt > LATE_AFTER_MS, firing.reading, now, zone())
                ctx.deliver(delivery.toConversation(ctx.app.getString(R.string.plans_label), firing.key))
            },
            notice = { firing ->
                val now = System.currentTimeMillis()
                val delivery = planDelivery(firing.plan, firing.dueAt, firing.late || now - firing.dueAt > LATE_AFTER_MS, firing.reading, now, zone())
                PlanNotice.show(planNoticeEntry(firing.plan, delivery.reply), ctx.voice, ctx.assistant)
            },
            active = { plugin === ctx },
            ran = { firing, lines -> PlanNotice.ran(firing.plan.id, listing(lines), ctx.assistant) },
        ).recover()
    }

    fun pauseRunaway(context: Context, planId: String) {
        scope.launch { backgroundFailure("pause") {
            lock.withLock {
                val target = ledger ?: return@withLock
                target.facts.append(null, "runaway", buildJsonObject { put("planId", planId) })
                settle(context.applicationContext, target.state(), target)
            }
        } }
    }

    private suspend inline fun backgroundFailure(what: String, block: () -> Unit) {
        try { block() } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            Log.w(TAG, "$what failed: ${error.javaClass.simpleName}")
            reportFailure(what, error)
        }
    }

    /** A plan's background work failed (the storage full, say): shown on the conversation on screen, not only logged. */
    internal fun reportFailure(what: String, error: Throwable) {
        val target = plugin ?: return
        try {
            target.reportFailure("plans $what", error)
        } catch (failure: Exception) {
            Log.w(TAG, "could not show a failure: ${failure.javaClass.simpleName}")
        }
    }

    private fun settle(app: Context, state: PlanLogState, target: PlanLedger) {
        if (ledger !== target || !running) return
        current = state
        mutablePlans.value = state.plans
        mutableHistory.value = state.history
        val plans = if (running) state.plans else emptyList()
        schedule(app, plans)
        PlanWatcher.refresh(app, plans)
    }

    private fun schedule(app: Context, plans: List<Plan>) {
        val now = System.currentTimeMillis()
        val next = plans.mapNotNull { it.nextDueMillis(now, zone().utcOffsetAt(now)) }.minOrNull()
        val alarms = app.getSystemService(AlarmManager::class.java) ?: return
        val pending = PendingIntent.getBroadcast(app, 0, Intent(app, PlanAlarmReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        if (next == null) { alarms.cancel(pending); return }
        val at = maxOf(next, now + MIN_ALARM_DELAY_MS, retryAt)
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()
        if (exact) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
        else alarms.setWindow(AlarmManager.RTC_WAKEUP, at, INEXACT_WINDOW_MS, pending)
    }
}

/** The alarm owns a coroutine until its durable check has finished. */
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

/** A reminder for a device still running a turn: that turn's agent passes it on. */
internal fun planReminderSteer(reply: String): String = modelText(
    "【计划提醒】用户之前安排的提醒现在到点了。在这一轮的回复里把它原样告诉用户：「$reply」",
    "[Plan reminder] A reminder the user set is due now. In this turn's reply, tell the user exactly: \"$reply\"",
)

/**
 * What a plan coming due shows and says: [reply] spoken as written, or, with [modelText], a turn the assistant runs.
 */
internal data class PlanDelivery(val display: String, val reply: String, val modelText: String?) {
    /**
     * As the conversation takes it, named [label] on the card: a task opens the card the assistant works on and is a
     * turn; a reminder already showed in the plan popup and is only spoken, or passed on by a turn still running.
     */
    fun toConversation(label: String, key: String? = null): Delivery = if (modelText != null) {
        Delivery(shown = display, title = label, forModel = modelText, showCard = true, key = key)
    } else {
        Delivery(shown = display, title = label, forModel = planReminderSteer(reply), said = reply, key = key)
    }
}

/**
 * The words for [plan] coming due: the user line 「计划 · 拿快递」; a reminder says its message (「你之前让我 15:00 提醒你：…」
 * when late); a task tells the model what was planned and that nobody just spoke.
 */
internal fun planDelivery(plan: Plan, dueAt: Long, late: Boolean, reading: String?, now: Long, zone: ZoneId): PlanDelivery {
    val watch = plan.trigger.watch()
    val lead = when {
        late -> Instant.ofEpochMilli(dueAt).atZone(zone).let { at ->
            modelText("你之前让我${at.format(CLOCK_TEXT)}提醒你：", "You asked me to remind you at ${at.format(CLOCK_PLAIN)}: ")
        }
        // A number's words say what was reached unless the model already did (「续航低于50公里了，该充电了」): an old
        // plan's 「该充电了」 alone would not say why.
        watch != null && watch.op.numeric -> if (plan.message.namesReading(watch.text)) "" else modelText("${watch.text}了，", "${watch.text}: ")
        watch != null || plan.message.startsWith("提醒") || plan.message.startsWith("remind", ignoreCase = true) -> ""
        else -> modelText("提醒你：", "Reminder: ")
    }
    val reply = if (plan.message.isNotBlank()) {
        lead + plan.message
    } else {
        modelText("到点了，我来办：${plan.instruction.orEmpty()}", "It is time; I am on it: ${plan.instruction.orEmpty()}")
    }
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

private fun PlanTrigger.kind(): String = when (this) {
    is PlanTrigger.Once -> "once"
    is PlanTrigger.Repeat -> "repeat"
    is PlanTrigger.Watch -> "watch:${watch.server}"
}

private const val PLAN_FILE = "plans/plans.json"
/** An alarm for a time already past still waits this long, so a plan never fires inside the write that made it. */
private const val MIN_ALARM_DELAY_MS = 1_000L
/** After a check that could not save (a full disk), the next one waits this long. */
private const val CHECK_RETRY_MS = 60_000L
/** Android 12+ stretches a shorter window to this anyway. */
private const val INEXACT_WINDOW_MS = 10 * 60 * 1000L
private const val MILLIS_PER_SECOND = 1_000L
private const val MILLIS_PER_MINUTE = 60_000L
const val PLAN_LOG_TAG = "DebugPlans"
private const val TAG = PLAN_LOG_TAG
private val CLOCK_TEXT: DateTimeFormatter = DateTimeFormatter.ofPattern(" HH:mm ")
private val CLOCK_PLAIN: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** The mark a plan's own run starts with, which the action gate lets order what the plan was made to. */
private const val PLAN_DUE_MARK_ZH = "【计划到点】"
private const val PLAN_DUE_MARK_EN = "[Plan due]"

/** Whether [this] run input is a plan's own run coming due: it carries what the user approved when making the plan. */
fun String.isPlanRun(): Boolean = startsWith(PLAN_DUE_MARK_ZH) || startsWith(PLAN_DUE_MARK_EN)

/** Whether a reminder's message already says what its watch reached: 「续航低于50公里了」 names 「续航低于50公里」. */
private fun String.namesReading(watchText: String): Boolean =
    if (watchText.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }) {
        watchText.take(2) in this
    } else {
        watchText.split(' ').firstOrNull { it.length > 2 }?.let { contains(it, ignoreCase = true) } == true
    }
