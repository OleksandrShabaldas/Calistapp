package com.calistapp.app.data.sync

import android.content.Context
import com.calistapp.app.data.session.SavedWorkoutRepository
import com.calistapp.app.data.session.ScheduleRepository
import com.calistapp.app.data.session.SessionRepository
import com.calistapp.app.di.ApplicationScope
import com.calistapp.core.sync.WatchDone
import com.calistapp.core.sync.WatchLibrary
import com.calistapp.core.sync.WatchWorkout
import com.calistapp.core.sync.WearSync
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the watch's home screen supplied: saved workouts, what's planned for the next days, and the last
 * finished workout. Like the profile it goes over the DataClient, so the watch has the latest copy
 * whenever it opens — also when the phone isn't around to ask.
 *
 * Started with the process rather than with a screen, because a workout finished from the wrist changes
 * the "Done today" page while no screen is open here.
 */
@Singleton
class WatchLibrarySync @Inject constructor(
    @ApplicationContext context: Context,
    @ApplicationScope private val scope: CoroutineScope,
    private val savedWorkouts: SavedWorkoutRepository,
    private val schedule: ScheduleRepository,
    private val sessions: SessionRepository,
) {
    private val dataClient = Wearable.getDataClient(context)
    private var started = false

    @OptIn(FlowPreview::class)
    fun start() {
        if (started) return
        started = true
        val zone = ZoneId.systemDefault()
        val monday = LocalDate.now(zone).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        fun week(from: LocalDate) = schedule.weekPlan(from.atStartOfDay(zone).toInstant().toEpochMilli())
        scope.launch {
            combine(savedWorkouts.saved, week(monday), week(monday.plusWeeks(1)), sessions.observeSessions()) { saved, now, next, done ->
                val today = LocalDate.now(zone)
                val planned = listOf(monday to now, monday.plusWeeks(1) to next)
                    .flatMap { (from, days) -> days.map { (day, items) -> from.plusDays(day.value - 1L) to items.map { it.workout.id } } }
                    .filter { (date, ids) -> !date.isBefore(today) && ids.isNotEmpty() }
                    .associate { (date, ids) -> date.toEpochDay() to ids }
                WatchLibrary(
                    workouts = saved.map { w ->
                        // Named and traceable, so a start from the wrist is the same workout as one from here.
                        WatchWorkout(w.id, w.name, w.plan.copy(name = w.name, sourceWorkoutId = w.id))
                    },
                    planned = planned,
                    lastDone = done.filter { it.endMs != null }.maxByOrNull { it.startMs }?.let {
                        WatchDone(
                            epochDay = Instant.ofEpochMilli(it.startMs).atZone(zone).toLocalDate().toEpochDay(),
                            name = it.title, kcal = it.totalKcal, reps = it.totalReps, avgBpm = it.avgHr,
                        )
                    },
                )
            }.distinctUntilChanged().debounce(QUIET_MS).collect { library ->
                runCatching {
                    val request = PutDataRequest.create(WearSync.PATH_LIBRARY).apply {
                        data = library.encodeWithin(MAX_BYTES)
                        setUrgent()
                    }
                    dataClient.putDataItem(request).await()
                }
            }
        }
    }

    private companion object {
        /** Editing a workout saves several times in a row; send the result, not every step. */
        const val QUIET_MS = 1_500L

        /** The Data Layer refuses items over 100 KB. */
        const val MAX_BYTES = 90_000
    }
}
