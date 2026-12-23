package com.calistapp.core.sync

import com.calistapp.core.model.WorkoutPlan
import kotlinx.serialization.Serializable
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** One saved workout as the watch keeps it: the whole plan, so it can start with no round trip. */
@Serializable
data class WatchWorkout(val id: String, val name: String, val plan: WorkoutPlan)

/** The last finished workout, for the "Done today" page. */
@Serializable
data class WatchDone(val epochDay: Long, val name: String, val kcal: Int, val reps: Int, val avgBpm: Int)

/**
 * Phone → watch: everything the watch's home screen shows, as one last-known value (DataClient), so it's
 * there the moment the watch app opens, phone nearby or not.
 *
 * Days are epoch days rather than words like "today": the watch works out what today means when it
 * draws, so a copy sent yesterday evening is still right this morning.
 */
@Serializable
data class WatchLibrary(
    /** Saved workouts in the phone's own order. */
    val workouts: List<WatchWorkout> = emptyList(),
    /** Planned workout ids by epoch day, from today on. */
    val planned: Map<Long, List<String>> = emptyMap(),
    val lastDone: WatchDone? = null,
) {
    /** Compressed: a plan is several KB of JSON and a Data Layer item may hold 100 KB. */
    fun encode(): ByteArray {
        val json = WearJson.encodeToString(serializer(), this).toByteArray()
        return ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(json) } }.toByteArray()
    }

    /**
     * The same library cut to fit [maxBytes]: the last workouts go first, never one that's planned.
     * Losing the tail of a very long list beats the whole update silently not arriving.
     */
    fun encodeWithin(maxBytes: Int): ByteArray {
        var lib = this
        var bytes = lib.encode()
        val plannedIds = planned.values.flatten().toSet()
        while (bytes.size > maxBytes && lib.workouts.isNotEmpty()) {
            val drop = lib.workouts.indexOfLast { it.id !in plannedIds }.takeIf { it >= 0 } ?: lib.workouts.lastIndex
            lib = lib.copy(workouts = lib.workouts.filterIndexed { i, _ -> i != drop })
            bytes = lib.encode()
        }
        return bytes
    }

    companion object {
        fun decode(bytes: ByteArray): WatchLibrary =
            WearJson.decodeFromString(serializer(), GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }.decodeToString())
    }
}

/** Why a workout is on the home screen where it is. */
sealed interface WatchTag {
    data object Today : WatchTag
    /** The next planned one: 1 is tomorrow. */
    data class InDays(val days: Int) : WatchTag
    data object NothingPlanned : WatchTag
    data object Saved : WatchTag
}

/** One page of the watch's home screen: swipe up, or turn the bezel, for the next. */
sealed interface WatchHomePage {
    data class Done(val done: WatchDone) : WatchHomePage
    data class Workout(val workout: WatchWorkout, val tag: WatchTag) : WatchHomePage

    /** Train without a plan. [noWorkouts] when there's nothing else to offer, so the page can say so. */
    data class Free(val noWorkouts: Boolean) : WatchHomePage
}

/**
 * The home screen's pages for [today] (an epoch day), first page first: today's result once trained,
 * otherwise what's planned today, then the next planned workout this week, then the rest, and always a
 * way to just start.
 */
fun WatchLibrary?.homePages(today: Long): List<WatchHomePage> = buildList {
    val lib = this@homePages ?: WatchLibrary()
    val byId = lib.workouts.associateBy { it.id }
    val done = lib.lastDone?.takeIf { it.epochDay == today }
    done?.let { add(WatchHomePage.Done(it)) }

    val used = HashSet<String>()
    fun page(w: WatchWorkout, tag: WatchTag) { if (used.add(w.id)) add(WatchHomePage.Workout(w, tag)) }

    // Once trained, today's plan is no longer the thing to put forward (the phone drops it too).
    if (done == null) lib.planned[today].orEmpty().mapNotNull(byId::get).forEach { page(it, WatchTag.Today) }
    if (used.isEmpty()) {
        (1..6L).firstNotNullOfOrNull { d -> lib.planned[today + d].orEmpty().firstNotNullOfOrNull(byId::get)?.let { d to it } }
            ?.let { (d, w) -> page(w, WatchTag.InDays(d.toInt())) }
    }
    val nothingPlanned = used.isEmpty() && done == null
    lib.workouts.forEachIndexed { i, w -> page(w, if (i == 0 && nothingPlanned) WatchTag.NothingPlanned else WatchTag.Saved) }
    add(WatchHomePage.Free(noWorkouts = lib.workouts.isEmpty()))
}
