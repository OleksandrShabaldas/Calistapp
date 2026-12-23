package com.calistapp.core.progress

import com.calistapp.core.model.WorkoutPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneOffset

class TrainingRhythmTest {

    private val zone = ZoneOffset.UTC
    private val today = LocalDate.of(2026, 12, 6) // a Sunday
    private val now = at(today, 18)

    private fun at(d: LocalDate, hour: Int) = d.atTime(hour, 0).toInstant(zone).toEpochMilli()

    private fun session(back: Long, hour: Int = 10, minutes: Long = 24) = PerformedSession(
        id = "s$back-$hour", startMs = at(today.minusDays(back), hour), kcal = 94, activeDurationMs = 300_000,
        setLogs = emptyList(), plan = WorkoutPlan.EMPTY, avgHr = 127, totalDurationMs = minutes * 60_000,
    )

    private fun rhythm(vararg back: Long) = trainingRhythm(back.map { session(it) }, now, zone)

    @Test
    fun `one Sunday a week is one day a week`() {
        val r = rhythm(0, 7, 14, 21, 28, 35)!!
        assertEquals(1.0, r.perWeek, 0.001)
        assertEquals(1, r.days)
        assertEquals("about once a week", r.phrase)
        assertEquals(listOf(DayOfWeek.SUNDAY), r.usualDays)
        assertEquals(24, r.typicalMinutes)
        assertEquals(listOf(0, 0, 1, 1, 1, 1, 1, 1), r.daysByWeek)
    }

    @Test
    fun `two workouts on one day count once`() {
        val r = trainingRhythm(listOf(session(0, 9), session(0, 17), session(7), session(14), session(21)), now, zone)!!
        assertEquals(1.0, r.perWeek, 0.001)
    }

    @Test
    fun `barely training still plans one day, never zero`() {
        val r = rhythm(20, 60)!!
        assertEquals(0.25, r.perWeek, 0.001)
        assertEquals(1, r.days)
        assertEquals("less than once a week", r.phrase)
    }

    @Test
    fun `a first week is not a habit yet`() {
        val r = rhythm(0, 2, 4)!!
        assertFalse(r.isKnown)
        assertNull(r.days)
        assertFalse(r.disagreesWith(1))
    }

    @Test
    fun `no history has no rhythm`() = assertNull(trainingRhythm(emptyList(), now, zone))

    @Test
    fun `a session dated in the future is ignored`() = assertNull(rhythm(-3))

    @Test
    fun `asks again only when real weeks have clearly moved`() {
        val once = rhythm(0, 7, 14, 21)!!
        assertFalse(once.disagreesWith(1))
        assertFalse(once.disagreesWith(2))
        assertTrue(once.disagreesWith(3))
        val five = trainingRhythm((0L..27L).filter { it % 7 < 5 }.map { session(it) }, now, zone)!!
        assertEquals(5, five.days)
        assertTrue(five.disagreesWith(2))
        // "4+" already covers five.
        assertFalse(five.disagreesWith(4))
    }
}
