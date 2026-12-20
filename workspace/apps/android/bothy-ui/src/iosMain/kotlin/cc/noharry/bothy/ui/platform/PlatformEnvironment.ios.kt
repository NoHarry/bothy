package cc.noharry.bothy.ui.platform

import platform.Foundation.NSCalendar
import platform.Foundation.NSDate
import platform.Foundation.NSLocale
import platform.Foundation.preferredLanguages
import platform.Foundation.timeIntervalSince1970

actual fun localDayStartEpochMillis(): Long {
    val startOfDay = NSCalendar.currentCalendar.startOfDayForDate(NSDate())
    return (startOfDay.timeIntervalSince1970 * 1000.0).toLong()
}

actual fun systemIsZhLocale(): Boolean {
    val first = NSLocale.preferredLanguages.firstOrNull() as? String ?: return false
    return first.lowercase().startsWith("zh")
}
