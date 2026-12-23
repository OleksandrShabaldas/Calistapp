package com.calistapp.core.progress

import com.calistapp.core.time.startOfWeekMs
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * How often someone really trains, read from what they did rather than what they aimed for.
 *
 * The coach plans around this. Without it, it told someone managing one session a week to "aim for 3",
 * because nothing in its prompt said otherwise. Counted in *days*, not sessions: two workouts on one
 * Sunday is still one day that fitted into the week.
 */
data class TrainingRhythm(
    /** Days trained per calendar week, oldest first; the last entry is the week in progress. */
    val daysByWeek: List<Int>,
    /** Average days a week over the last four weeks, or over the whole history when it's shorter. */
    val perWeek: Double,
    /** How much history that average rests on, capped at four weeks. */
    val weeksMeasured: Int,
    /** Median length of the last sessions, in minutes. Null when none has a usable length. */
    val typicalMinutes: Int?,
    /** The weekdays training tends to land on: those holding at least two days and a third of the total. */
    val usualDays: List<DayOfWeek>,
) {
    /** True once there are two weeks to judge by. One good first week says nothing about a habit. */
    val isKnown: Boolean get() = weeksMeasured >= MIN_WEEKS

    /** The whole days a week this rhythm supports: at least one, since they do train. Null until known. */
    val days: Int? get() = if (isKnown) perWeek.roundToInt().coerceAtLeast(1) else null

    /** "about once a week", for the coach's question and its prompt. */
    val phrase: String
        get() = when {
            perWeek < 0.75 -> "less than once a week"
            perWeek < 1.25 -> "about once a week"
            perWeek < 1.75 -> "once or twice a week"
            else -> "about ${perWeek.roundToInt()} times a week"
        }

    /**
     * Whether real weeks have drifted from the [chosen] number of days, so it's worth asking again.
     * [OPEN_ENDED] means "that many or more", so training more than it isn't a disagreement.
     */
    fun disagreesWith(chosen: Int): Boolean =
        weeksMeasured >= WINDOW_WEEKS && abs(perWeek - chosen) >= DRIFT && !(chosen >= OPEN_ENDED && perWeek > chosen)

    companion object {
        const val WINDOW_WEEKS = 4
        const val MIN_WEEKS = 2

        /** The coach's last answer is "4+". */
        const val OPEN_ENDED = 4
        private const val DRIFT = 1.5
    }
}

/** Read the rhythm out of a training history. Null when there's no history at all. */
fun trainingRhythm(
    sessions: List<PerformedSession>,
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    weekCount: Int = 8,
): TrainingRhythm? {
    fun date(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    val today = date(nowMs)
    val days = sessions.mapTo(sortedSetOf()) { date(it.startMs) }.filter { !it.isAfter(today) }
    val first = days.firstOrNull() ?: return null

    val windowDays = TrainingRhythm.WINDOW_WEEKS * 7L
    val spanDays = ChronoUnit.DAYS.between(first, today) + 1
    val weeks = ceil(spanDays.coerceAtMost(windowDays) / 7.0).toInt().coerceAtLeast(1)
    val recent = days.count { ChronoUnit.DAYS.between(it, today) < windowDays }

    val monday = date(startOfWeekMs(nowMs, zone))
    val byWeek = (weekCount - 1 downTo 0).map { back ->
        val start = monday.minusWeeks(back.toLong())
        days.count { !it.isBefore(start) && it.isBefore(start.plusWeeks(1)) }
    }

    val span = days.filter { ChronoUnit.DAYS.between(it, today) < weekCount * 7L }
    val usual = span.groupingBy { it.dayOfWeek }.eachCount()
        .filter { it.value >= 2 && it.value * 3 >= span.size }
        .entries.sortedByDescending { it.value }.map { it.key }

    val lengths = sessions.sortedByDescending { it.startMs }.take(8)
        .map { (it.totalDurationMs / 60_000L).toInt() }.filter { it > 0 }.sorted()

    return TrainingRhythm(
        daysByWeek = byWeek,
        perWeek = recent.toDouble() / weeks,
        weeksMeasured = weeks,
        typicalMinutes = lengths.getOrNull(lengths.size / 2),
        usualDays = usual,
    )
}
