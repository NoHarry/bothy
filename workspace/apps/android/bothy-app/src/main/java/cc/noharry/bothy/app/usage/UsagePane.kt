package cc.noharry.bothy.app.usage
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.protocol.PriceBook
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.agent.appserver.protocol.UsageData
import cc.noharry.agent.appserver.protocol.UsageDays
import cc.noharry.agent.appserver.protocol.UsageRequests
import cc.noharry.agent.appserver.protocol.costUsd
import cc.noharry.bothy.protocol.VoiceRequests
import cc.noharry.bothy.app.R
import cc.noharry.bothy.app.console.ConsoleColors
import cc.noharry.bothy.app.console.ConsoleType
import cc.noharry.bothy.app.console.Dimens
import cc.noharry.bothy.app.console.color
import cc.noharry.bothy.app.frontend.LocalServer
import cc.noharry.bothy.app.model.rememberServices
import java.time.LocalDate
import java.util.Locale

/**
 * Settings → 用量与费用: tokens per day and model for every model call (agent rounds, voice acknowledgements, Jev),
 * priced from models.dev (USD per million tokens) or by hand, shown in yuan at the set rate. 用量统计 charts the
 * ledger; 模型价格 holds the rate, the sync and the per-model prices. Kept across Clear runtime data; nothing here
 * clears it.
 */
@Composable
internal fun UsagePane() {
    val server = LocalServer.current
    var data by remember { mutableStateOf(UsageData()) }
    var voiceDays by remember { mutableStateOf<UsageDays>(emptyMap()) }
    var tab by rememberSaveable { mutableStateOf(UsageTab.STATS.name) }
    // The ledger is read again whenever the server says it or the prices changed; peripheral voice usage (D11) is summed here.
    LaunchedEffect(server.state.usageRevision, tab) {
        server.send(UsageRequests.READ, Empty) { data = it }
        server.send(VoiceRequests.USAGE_READ, Empty, onRefused = { voiceDays = emptyMap() }) { voiceDays = it.days }
    }
    val usage = remember(data.days, voiceDays) { mergeUsageDays(data.days, voiceDays) }
    val book = data.prices
    // A price from a service's own list names the service by its label.
    val services = rememberServices().orEmpty()
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(Dimens.spaceMd),
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceLg),
    ) {
        WrappingRow(Arrangement.spacedBy(Dimens.spaceLg)) {
            Text(
                stringResource(R.string.usage_title),
                style = ConsoleType.hero.copy(fontSize = TITLE_SIZE),
                color = ConsoleColors.text,
            )
            UsageSegmented(UsageTab.entries, UsageTab.valueOf(tab), { stringResource(it.label) }, framed = false) {
                tab = it.name
            }
        }
        when (UsageTab.valueOf(tab)) {
            UsageTab.STATS -> UsageStatsTab(usage, book, services)
            UsageTab.PRICES -> UsagePricesTab(usage, book, services)
        }
    }
}

private enum class UsageTab(@StringRes val label: Int) {
    STATS(R.string.usage_tab_stats),
    PRICES(R.string.usage_tab_prices),
}

@Composable
private fun UsageStatsTab(usage: UsageDays, book: PriceBook, services: List<ServiceView>) {
    val today = LocalDate.now()
    val daily = remember(usage) { dailyTokens(usage) }
    var rangeName by rememberSaveable { mutableStateOf(UsageRange.WEEK.name) }
    val range = UsageRange.valueOf(rangeName)
    UsageSummaryCard(usageSummary(usage, book, today))
    UsageActivityCard(usage, book, daily, today)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.usage_time_range),
            Modifier.weight(1f),
            style = ConsoleType.panelTitle,
            color = ConsoleColors.text,
        )
        UsageSegmented(UsageRange.entries, range, { stringResource(it.label) }) { rangeName = it.name }
    }
    UsageTrendCard(usage, book, daily, today, range)
    UsageModelsCard(usage, book, today.minusDays(range.days - 1L), services)
    Text(
        stringResource(R.string.usage_tokens_note),
        style = ConsoleType.bodySmall,
        color = ConsoleColors.tertiary,
    )
}

@Composable
private fun UsageSummaryCard(summary: UsageSummary) {
    val locale = screenLocale()
    val metrics = listOf(
        tokens(summary.totalTokens, locale) to stringResource(R.string.usage_total_tokens),
        tokens(summary.peakDayTokens, locale) to stringResource(R.string.usage_peak_day_tokens),
        yuan(summary.totalCostCny) to stringResource(R.string.usage_total_cost),
        pluralStringResource(R.plurals.usage_days, summary.currentStreak, summary.currentStreak) to
            stringResource(R.string.usage_current_streak),
        pluralStringResource(R.plurals.usage_days, summary.longestStreak, summary.longestStreak) to
            stringResource(R.string.usage_longest_streak),
    )
    UsageCard(null) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= SUMMARY_ONE_ROW) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    metrics.forEachIndexed { index, (value, label) ->
                        if (index > 0) Box(Modifier.width(1.dp).height(METRIC_DIVIDER).background(ConsoleColors.border))
                        UsageMetric(value, label)
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceLg)) {
                    metrics.chunked(METRICS_PER_ROW).forEach { row ->
                        Row { row.forEach { (value, label) -> UsageMetric(value, label) } }
                    }
                }
            }
        }
    }
}

@Composable
private fun RowScope.UsageMetric(value: String, label: String) {
    Column(Modifier.weight(1f).padding(horizontal = Dimens.spaceXs), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = ConsoleType.hero, color = ConsoleColors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(label, style = ConsoleType.bodySmall, color = ConsoleColors.muted, maxLines = 1, textAlign = TextAlign.Center)
    }
}

@Composable
private fun UsageActivityCard(usage: UsageDays, book: PriceBook, daily: Map<LocalDate, Long>, today: LocalDate) {
    var modeName by rememberSaveable { mutableStateOf(HeatMode.DAILY.name) }
    val mode = HeatMode.valueOf(modeName)
    var picked by remember { mutableStateOf<LocalDate?>(null) }
    val resources = LocalContext.current.resources
    val activity = stringResource(R.string.usage_token_activity)
    val modes: @Composable () -> Unit = {
        UsageSegmented(HeatMode.entries, mode, { stringResource(it.label) }) { modeName = it.name }
    }
    UsageCard(activity, modes) {
        UsageHeatmap(daily, today, mode, picked) { picked = if (picked == it) null else it }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                picked?.let { resources.heatDetail(mode, it, usage, book, daily) }
                    ?: stringResource(R.string.usage_heatmap_hint),
                Modifier.weight(1f),
                style = ConsoleType.bodySmall,
                color = if (picked == null) ConsoleColors.tertiary else ConsoleColors.text,
            )
            UsageHeatLegend()
        }
    }
}

/** The picked square in words, for what the mode colours it by. */
private fun Resources.heatDetail(
    mode: HeatMode,
    date: LocalDate,
    usage: UsageDays,
    book: PriceBook,
    daily: Map<LocalDate, Long>,
): String {
    val locale = screenLocale
    return when (mode) {
        HeatMode.DAILY -> dayDetail(date, usage, book)
        HeatMode.WEEKLY -> {
            val monday = date.minusDays(date.dayOfWeek.value - 1L)
            val week = (0L until DAYS_PER_WEEK).map(monday::plusDays)
            getString(
                R.string.usage_week_detail,
                shortDate(monday), shortDate(week.last()), tokens(week.sumOf { daily[it] ?: 0L }, locale),
                yuan(cost(usage.filterKeys { it in week.map(LocalDate::toString) }, book)),
            )
        }
        HeatMode.CUMULATIVE -> {
            val total = tokens(daily.filterKeys { !it.isAfter(date) }.values.sum(), locale)
            getString(R.string.usage_cumulative_detail, date.toString(), total)
        }
    }
}

private fun Resources.dayDetail(date: LocalDate, usage: UsageDays, book: PriceBook): String {
    val models = usage[date.toString()].orEmpty()
    val total = models.values.fold(ModelUsage(), ModelUsage::plus)
    val locale = screenLocale
    return getQuantityString(
        R.plurals.usage_day_detail, total.requests.toInt(),
        date.toString(), weekdayName(date, locale),
        tokens(total.totalTokens, locale), tokens(total.inputTokens, locale), tokens(total.outputTokens, locale),
        yuan(cost(mapOf(date.toString() to models), book)), total.requests,
    )
}

private fun shortDate(date: LocalDate) = "${date.monthValue}/${date.dayOfMonth}"

/** The language the screen shows, which picks the units and names in its numbers and dates. */
private val Resources.screenLocale: Locale get() = configuration.locales[0]

/** [screenLocale] of the resources this composition shows text from. */
@Composable
internal fun screenLocale(): Locale = LocalContext.current.resources.screenLocale

@Composable
private fun UsageTrendCard(usage: UsageDays, book: PriceBook, daily: Map<LocalDate, Long>, today: LocalDate, range: UsageRange) {
    var metricName by rememberSaveable { mutableStateOf(TrendMetric.TOKENS.name) }
    val metric = TrendMetric.valueOf(metricName)
    val series = when (metric) {
        TrendMetric.TOKENS -> rangeSeries(today, range) { (daily[it] ?: 0L).toDouble() }
        TrendMetric.COST -> rangeSeries(today, range) { dayCost(usage, book, it) }
    }
    var picked by remember(range) { mutableStateOf<LocalDate?>(null) }
    val resources = LocalContext.current.resources
    val inRange = daysFrom(usage, series.first().first)
    val requests = inRange.values.sumOf { models -> models.values.sumOf { it.requests } }
    val header: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd)) {
            Text(
                pluralStringResource(
                    R.plurals.usage_cost_requests, requests.toInt(), yuan(cost(inRange, book)), requests,
                ),
                style = ConsoleType.bodySmall,
                color = ConsoleColors.muted,
            )
            UsageSegmented(TrendMetric.entries, metric, { stringResource(it.label) }) { metricName = it.name }
        }
    }
    UsageCard(stringResource(metric.title), header) {
        if (series.all { it.second == 0.0 }) {
            val unpriced = metric == TrendMetric.COST && series.any { (daily[it.first] ?: 0L) > 0 }
            UsageEmptyBox(
                stringResource(R.string.usage_empty_title),
                stringResource(if (unpriced) R.string.usage_empty_unpriced else R.string.usage_empty_range),
            )
        } else {
            UsageTrendBars(series, metric, picked) { picked = if (picked == it) null else it }
            Text(
                picked?.let { resources.dayDetail(it, usage, book) } ?: stringResource(R.string.usage_bars_hint),
                style = ConsoleType.bodySmall,
                color = if (picked == null) ConsoleColors.tertiary else ConsoleColors.text,
            )
        }
    }
}

@Composable
private fun UsageModelsCard(usage: UsageDays, book: PriceBook, from: LocalDate, services: List<ServiceView>) {
    val locale = screenLocale()
    val models = modelTotals(usage, from).entries.sortedWith(
        compareByDescending<Map.Entry<String, ModelUsage>> { (model, use) -> book.costUsd(model, use) ?: 0.0 }
            .thenByDescending { it.value.totalTokens },
    )
    UsageCard(stringResource(R.string.usage_model_usage)) {
        if (models.isEmpty()) {
            UsageEmptyBox(stringResource(R.string.usage_no_calls_title), stringResource(R.string.usage_no_calls_body))
        } else {
            ModelRow(
                stringResource(R.string.usage_model), stringResource(R.string.usage_requests),
                stringResource(R.string.usage_input_with_cache_hits), stringResource(R.string.usage_output),
                stringResource(R.string.usage_cost), header = true,
            )
        }
        models.forEach { (model, use) ->
            HorizontalDivider(color = ConsoleColors.borderSubtle)
            val price = book.prices[model]
            ModelRow(
                model,
                "${use.requests}",
                stringResource(
                    R.string.usage_input_and_cache,
                    tokens(use.inputTokens, locale), tokens(use.cacheReadTokens, locale),
                ),
                tokens(use.outputTokens, locale),
                book.costUsd(model, use)?.let { yuan(it * book.usdToCny) } ?: stringResource(R.string.usage_unpriced),
                source = price?.let { priceSource(it, services) } ?: stringResource(R.string.usage_unpriced_hint),
                unpriced = price == null,
            )
        }
    }
}

@Composable
private fun ModelRow(model: String, requests: String, input: String, output: String, fee: String, header: Boolean = false, source: String? = null, unpriced: Boolean = false) {
    val tone = if (header) ConsoleColors.tertiary else ConsoleColors.text
    val style = if (header) ConsoleType.meta else ConsoleType.bodySmall
    Row(Modifier.fillMaxWidth().padding(vertical = Dimens.spaceXs), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(2.4f)) {
            Text(model, style = style, color = tone, maxLines = 1, overflow = TextOverflow.Ellipsis)
            source?.let { Text(it, style = ConsoleType.meta, color = if (unpriced) ConsoleColors.warning else ConsoleColors.tertiary, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        Text(requests, Modifier.weight(0.7f), style = style, color = tone, textAlign = TextAlign.End)
        Text(input, Modifier.weight(1.6f), style = style, color = tone, textAlign = TextAlign.End)
        Text(output, Modifier.weight(1f), style = style, color = tone, textAlign = TextAlign.End)
        Text(fee, Modifier.weight(1f), style = style, color = if (unpriced) ConsoleColors.warning else tone, textAlign = TextAlign.End)
    }
}

/** A rounded card with an optional title row; [action] sits at the title's end. */
@Composable
internal fun UsageCard(title: String?, action: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(Dimens.radiusLg)
    Column(
        Modifier.fillMaxWidth().background(ConsoleColors.elevated, shape).border(1.dp, ConsoleColors.borderSubtle, shape).padding(Dimens.spaceLg),
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
    ) {
        if (title != null) {
            WrappingRow {
                Text(title, Modifier.weight(1f).widthIn(min = CARD_TITLE_MIN_WIDTH), style = ConsoleType.panelTitle, color = ConsoleColors.text)
                action?.invoke()
            }
        }
        content()
    }
}

/** Pill tabs in the console's segmented style; [framed] puts them in a track, as inside cards. */
@Composable
internal fun <T> UsageSegmented(
    options: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    framed: Boolean = true,
    onSelect: (T) -> Unit,
) {
    val colors = ConsoleColors
    val shape = RoundedCornerShape(Dimens.radiusFull)
    val track = if (framed) Modifier.background(colors.bg, shape).border(1.dp, colors.borderSubtle, shape).padding(SEGMENT_INSET) else Modifier
    Row(track, horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXxs)) {
        options.forEach { option ->
            val on = option == selected
            Surface(
                onClick = { onSelect(option) },
                modifier = Modifier.semantics {
                    role = Role.Tab
                    this.selected = on
                },
                shape = shape,
                color = if (on) colors.ink else Color.Transparent,
                contentColor = if (!on) colors.muted else if (colors.isDark) colors.bg else Color.White,
            ) {
                Text(
                    label(option),
                    Modifier.padding(horizontal = Dimens.spaceMd + Dimens.spaceXxs, vertical = Dimens.spaceXsMd + 1.dp),
                    style = ConsoleType.bodySmall.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

/**
 * A title and its controls on one line where they fit; on a phone the controls wrap under the title rather than squeeze
 * it into a column of letters.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WrappingRow(
    horizontalArrangement: Arrangement.Horizontal = Arrangement.Start,
    content: @Composable FlowRowScope.() -> Unit,
) {
    FlowRow(
        horizontalArrangement = horizontalArrangement,
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
        itemVerticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** Sums core agent usage and Bothy's peripheral voice usage by day and model (D11). */
internal fun mergeUsageDays(primary: UsageDays, secondary: UsageDays): UsageDays {
    if (secondary.isEmpty()) return primary
    if (primary.isEmpty()) return secondary
    val out = LinkedHashMap<String, MutableMap<String, ModelUsage>>()
    fun addAll(source: UsageDays) {
        source.forEach { (day, models) ->
            val target = out.getOrPut(day) { LinkedHashMap() }
            models.forEach { (model, usage) ->
                target[model] = (target[model] ?: ModelUsage()) + usage
            }
        }
    }
    addAll(primary)
    addAll(secondary)
    return out
}

/** Yuan for [days] at the book's rate; models without a price add nothing. */
internal fun cost(days: UsageDays, book: PriceBook): Double =
    days.values.sumOf { models -> models.entries.sumOf { (model, usage) -> book.costUsd(model, usage) ?: 0.0 } } * book.usdToCny

internal fun yuan(amount: Double): String = when {
    amount == 0.0 -> "¥0"
    amount < 1 -> "¥%.4f".format(amount)
    else -> "¥%.2f".format(amount)
}

private val TITLE_SIZE = 24.sp
private val CARD_TITLE_MIN_WIDTH = 160.dp
private val SUMMARY_ONE_ROW = 600.dp
private const val METRICS_PER_ROW = 3
private val METRIC_DIVIDER = 32.dp
private val SEGMENT_INSET = 3.dp
