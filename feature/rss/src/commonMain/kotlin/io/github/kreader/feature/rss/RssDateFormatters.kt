package io.github.kreader.feature.rss

import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

internal fun formatTimestampShort(epochMs: Long?): String {
    if (epochMs == null || epochMs <= 0L) return "Never"
    val nowMs = Clock.System.now().toEpochMilliseconds()
    val diffMs = (nowMs - epochMs).coerceAtLeast(0L)
    val mins = diffMs / 60_000L
    val hours = diffMs / 3_600_000L
    val days = diffMs / 86_400_000L

    return when {
        mins < 1L -> "Just now"
        mins < 60L -> "${mins}m ago"
        hours < 24L -> "${hours}h ago"
        days < 7L -> "${days}d ago"
        else -> {
            val dt = Instant.fromEpochMilliseconds(epochMs)
                .toLocalDateTime(TimeZone.currentSystemDefault())
            val monthName = dt.month.name.lowercase().replaceFirstChar { it.uppercase() }.take(3)
            "$monthName ${dt.dayOfMonth}, ${dt.year}"
        }
    }
}
