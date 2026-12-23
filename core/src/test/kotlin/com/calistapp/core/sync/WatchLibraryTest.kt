package com.calistapp.core.sync

import com.calistapp.core.model.PlannedExercise
import com.calistapp.core.model.WorkoutPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchLibraryTest {
    private val today = 20_000L
    private fun w(id: String, exercises: Int = 2) = WatchWorkout(
        id, "Workout $id",
        WorkoutPlan(id = id, exercises = List(exercises) { PlannedExercise(slotId = "$id-$it", exerciseId = "e$it", name = "Exercise $it of $id") }),
    )
    private val done = WatchDone(today, "Full-body", 94, 68, 127)

    private fun names(pages: List<WatchHomePage>) = pages.map {
        when (it) {
            is WatchHomePage.Done -> "done"
            is WatchHomePage.Workout -> "${it.workout.id}:${when (val t = it.tag) { WatchTag.Today -> "today"; is WatchTag.InDays -> "+${t.days}"; WatchTag.NothingPlanned -> "none"; WatchTag.Saved -> "saved" }}"
            is WatchHomePage.Free -> if (it.noWorkouts) "free!" else "free"
        }
    }

    @Test
    fun `today's planned workout comes first`() {
        val lib = WatchLibrary(listOf(w("a"), w("b"), w("c")), planned = mapOf(today to listOf("b")))
        assertEquals(listOf("b:today", "a:saved", "c:saved", "free"), names(lib.homePages(today)))
    }

    @Test
    fun `with nothing today the next planned one leads, named by its day`() {
        val lib = WatchLibrary(listOf(w("a"), w("b")), planned = mapOf(today + 2 to listOf("b"), today + 9 to listOf("a")))
        assertEquals(listOf("b:+2", "a:saved", "free"), names(lib.homePages(today)))
    }

    @Test
    fun `with no plan at all a saved one is offered`() =
        assertEquals(listOf("a:none", "b:saved", "free"), names(WatchLibrary(listOf(w("a"), w("b"))).homePages(today)))

    @Test
    fun `once trained the result leads and today's plan steps back`() {
        val lib = WatchLibrary(listOf(w("a"), w("b")), planned = mapOf(today to listOf("b")), lastDone = done)
        assertEquals(listOf("done", "a:saved", "b:saved", "free"), names(lib.homePages(today)))
        // The same copy, looked at the next morning.
        assertEquals(listOf("a:none", "b:saved", "free"), names(lib.homePages(today + 1)))
    }

    @Test
    fun `no workouts, or nothing received yet, still lets you start`() {
        assertEquals(listOf("free!"), names(WatchLibrary().homePages(today)))
        assertEquals(listOf("free!"), names((null as WatchLibrary?).homePages(today)))
    }

    @Test
    fun `a planned workout that was deleted is skipped`() =
        assertEquals(listOf("a:none", "free"), names(WatchLibrary(listOf(w("a")), planned = mapOf(today to listOf("gone"))).homePages(today)))

    @Test
    fun `it survives the trip and stays under the size limit`() {
        val lib = WatchLibrary(listOf(w("a"), w("b")), mapOf(today to listOf("a")), done)
        assertEquals(lib, WatchLibrary.decode(lib.encode()))
        val huge = WatchLibrary(List(60) { w("w$it", exercises = 14) }, planned = mapOf(today to listOf("w59")))
        val limit = huge.encode().size / 3
        val cut = huge.encodeWithin(limit)
        val back = WatchLibrary.decode(cut)
        assertTrue(cut.size <= limit)
        assertTrue("the planned one is never cut", back.workouts.any { it.id == "w59" })
        assertTrue(back.workouts.first().id == "w0")
    }
}
