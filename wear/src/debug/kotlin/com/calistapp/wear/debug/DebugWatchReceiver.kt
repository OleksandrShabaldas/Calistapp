package com.calistapp.wear.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import com.calistapp.core.model.ExerciseMeasure
import com.calistapp.core.model.ExerciseMetabolics
import com.calistapp.core.model.PlannedExercise
import com.calistapp.core.model.SlotPhase
import com.calistapp.core.model.WorkoutPlan
import com.calistapp.core.model.WorkoutStyle
import com.calistapp.core.sync.ControlPayload
import com.calistapp.core.sync.WatchDone
import com.calistapp.core.sync.WatchLibrary
import com.calistapp.core.sync.WatchWorkout
import com.calistapp.core.sync.WearJson
import com.calistapp.wear.session.WearSessionManager
import com.calistapp.wear.sync.WearLibraryHolder
import java.time.LocalDate

/**
 * Debug builds only: plays the phone's part on a watch emulator that has none paired.
 *
 *     adb shell am broadcast -n com.calistapp/com.calistapp.wear.debug.DebugWatchReceiver --es library planned
 *     adb shell am broadcast -n com.calistapp/com.calistapp.wear.debug.DebugWatchReceiver --es control <base64 ControlPayload>
 *
 * Libraries: `planned`, `open` (nothing planned), `trained`, `empty`, `worst` (the longest names, many
 * workouts, a circuit, a warm-up).
 */
class DebugWatchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        WearSessionManager.attach(context)
        intent.getStringExtra("library")?.let { WearLibraryHolder.update(library(it).encode()) }
        intent.getStringExtra("control")?.let { b64 ->
            runCatching { WearJson.decodeFromString(ControlPayload.serializer(), Base64.decode(b64, Base64.DEFAULT).decodeToString()) }
                .onSuccess { WearSessionManager.applyControl(it) }
                .onFailure { Log.e("CalWear", "bad debug control", it) }
        }
    }

    private fun e(slot: String, name: String, sets: Int, reps: Int, kg: Double = 0.0, hold: Boolean = false) = PlannedExercise(
        slotId = slot, exerciseId = slot, name = name, targetSets = sets, targetReps = reps, targetSeconds = reps,
        measure = if (hold) ExerciseMeasure.SECONDS else ExerciseMeasure.REPS, metabolics = ExerciseMetabolics(externalLoadKg = kg),
    )

    private fun library(kind: String): WatchLibrary {
        val today = LocalDate.now().toEpochDay()
        val full = WatchWorkout("full", "Full-body Calisthenics", WorkoutPlan("full", exercises = listOf(
            e("pull", "Pull-Up", 3, 6, 5.0), e("split", "Bulgarian Split Squat", 3, 16, 15.0), e("push", "Push-Up", 3, 14), e("dip", "Dip", 3, 8), e("plank", "Plank", 3, 5, hold = true),
        )))
        val pull = WatchWorkout("upper", "Upper Pull", WorkoutPlan("upper", exercises = listOf(e("row", "Inverted Row", 4, 12), e("chin", "Chin-Up", 4, 8))))
        val legs = WatchWorkout("legs", "Legs and Core", WorkoutPlan("legs", exercises = listOf(e("squat", "Pistol Squat", 3, 6), e("raise", "Hanging Leg Raise", 3, 12))))
        val base = WatchLibrary(listOf(full, pull, legs), planned = mapOf(today to listOf("full")))
        return when (kind) {
            "open" -> base.copy(planned = emptyMap())
            "trained" -> base.copy(lastDone = WatchDone(today, "Full-body Calisthenics", 94, 68, 127))
            "empty" -> WatchLibrary()
            "worst" -> WatchLibrary(
                listOf(
                    WatchWorkout("w0", "Full-Body Calisthenics with Weighted Pull-Ups and Long Rests", WorkoutPlan("w0", exercises = listOf(
                        e("w", "Hip Extension with External Rotation Pulses, 4-Point Position", 1, 600, hold = true).copy(phase = SlotPhase.WARM_UP, runsOnce = true, warmupSets = 1),
                        e("a", "Cross-Lateral Limb Raise into Knee-Elbow Tuck (Push-Up Position)", 12, 100),
                        e("b", "Standing Alternating Internally-Rotated Incline Cable Chest Fly", 12, 188, 102.5),
                        e("c", "Підтягування широким хватом", 12, 1, 7.5),
                    ), style = WorkoutStyle.CIRCUIT, rounds = 12)),
                    WatchWorkout("w1", "Повна програма тренувань для верху тіла", WorkoutPlan("w1", exercises = listOf(e("d", "Dip", 1, 1)))),
                    WatchWorkout("w2", "A", WorkoutPlan("w2", exercises = listOf(e("d", "Dip", 1, 1)))),
                ) + List(12) { legs.copy(id = "x$it", name = "Workout ${it + 4}") },
                planned = mapOf(today to listOf("w0")),
            )
            else -> base
        }
    }
}
