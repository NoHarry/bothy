package cc.noharry.bothy.ui.threads

import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.ui.platform.localDayStartEpochMillis

private const val MILLIS_PER_DAY: Long = 86_400_000L

/** Named time bucket of sessions displayed in the thread drawer. */
data class ThreadDateGroup(
    val key: String,
    val label: String,
    val threads: List<SessionSummaryDto>,
)

/** Groups [threads] into Today, Yesterday, Last 7 days, and Older relative to local midnight. */
fun groupThreadsByDate(
    threads: List<SessionSummaryDto>,
    strings: AppStrings,
    todayStartMillis: Long = localDayStartEpochMillis(),
): List<ThreadDateGroup> {
    val yesterdayStart = todayStartMillis - MILLIS_PER_DAY
    val weekStart = todayStartMillis - 7L * MILLIS_PER_DAY
    val today = mutableListOf<SessionSummaryDto>()
    val yesterday = mutableListOf<SessionSummaryDto>()
    val last7 = mutableListOf<SessionSummaryDto>()
    val older = mutableListOf<SessionSummaryDto>()

    for (thread in threads) {
        val ts = thread.updatedAtEpochMillis
        when {
            ts >= todayStartMillis -> today += thread
            ts >= yesterdayStart -> yesterday += thread
            ts >= weekStart -> last7 += thread
            else -> older += thread
        }
    }

    return buildList {
        if (today.isNotEmpty()) add(ThreadDateGroup("today", strings.groupToday, today))
        if (yesterday.isNotEmpty()) add(ThreadDateGroup("yesterday", strings.groupYesterday, yesterday))
        if (last7.isNotEmpty()) add(ThreadDateGroup("last7", strings.groupLast7Days, last7))
        if (older.isNotEmpty()) add(ThreadDateGroup("older", strings.groupOlder, older))
    }
}

/** Resolves a human-readable session title, matching Flutter's fallback rules. */
fun displayThreadTitle(rawTitle: String?, strings: AppStrings): String {
    val trimmed = rawTitle?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed == "New session" || trimmed == "Debug session") {
        return strings.untitledThread
    }
    return trimmed
}
