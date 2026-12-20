package cc.noharry.bothy.ui.platform

import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

actual fun localDayStartEpochMillis(): Long =
    LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

actual fun systemIsZhLocale(): Boolean =
    Locale.getDefault().language.equals("zh", ignoreCase = true)
