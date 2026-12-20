package cc.noharry.bothy.ui.platform

/** Returns the start of the current local calendar day (00:00:00) in epoch milliseconds. */
expect fun localDayStartEpochMillis(): Long

/** Returns `true` when the host operating system's primary language is Chinese (`zh`). */
expect fun systemIsZhLocale(): Boolean
