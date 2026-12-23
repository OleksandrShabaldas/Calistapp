package com.calistapp.wear.session

import android.content.Context
import android.util.Log
import com.calistapp.core.calorie.LiveCalorieAccumulator
import com.calistapp.core.model.ExerciseMeasure
import com.calistapp.core.model.ExerciseType
import com.calistapp.core.model.HeartRateSample
import com.calistapp.core.model.NextUp
import com.calistapp.core.model.PlannedExercise
import com.calistapp.core.model.RoundOrder
import com.calistapp.core.model.SegmentType
import com.calistapp.core.model.SessionStatus
import com.calistapp.core.model.SessionSummary
import com.calistapp.core.model.SkipReason
import com.calistapp.core.model.SlotPhase
import com.calistapp.core.model.WorkoutPlan
import com.calistapp.core.model.mergeReadings
import com.calistapp.core.sync.ControlCommand
import com.calistapp.core.sync.ControlPayload
import com.calistapp.core.sync.DeviceOrigin
import com.calistapp.core.sync.HrBatchPayload
import com.calistapp.core.sync.SessionStatePayload
import com.calistapp.core.sync.WearJson
import com.calistapp.core.sync.WearSync
import com.calistapp.wear.hr.HeartRateSource
import com.calistapp.wear.hr.ResilientHeartRateSource
import com.calistapp.wear.sync.PhoneSender
import com.calistapp.wear.sync.WearProfileHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.Executors

/** A workout that has just ended, kept on screen until it's closed. */
data class FinishedWorkout(
    val name: String,
    val kcal: Int,
    val reps: Int,
    val avgBpm: Int,
    val durationMs: Long,
    /** The phone has it. False when it ran start to finish with no phone: nothing keeps it yet. */
    val saved: Boolean,
)

/** Everything the watch UI needs to render a live workout. */
data class WearSessionState(
    val running: Boolean = false,
    val sessionId: String = "",
    val exerciseType: ExerciseType = ExerciseType.CALISTHENICS,
    val status: SessionStatus = SessionStatus.COMPLETED,
    val currentSegment: SegmentType = SegmentType.ACTIVE,
    val plan: WorkoutPlan = WorkoutPlan.EMPTY,
    val currentSlotId: String? = null,
    /** Reps counted for the block in progress. */
    val currentReps: Int = 0,
    /** Which set of the current exercise this is, 1-based. */
    val setIndex: Int = 1,
    /** Sets resolved per slot — performed or skipped, the same count the phone keeps. */
    val completedSets: Map<String, Int> = emptyMap(),
    /** Slots put off with "do it later" on the phone. */
    val deferred: Set<String> = emptySet(),
    /** A circuit round the phone is running in its pre-reorder order — see [RoundOrder]. */
    val roundOrder: RoundOrder? = null,
    val lastBpm: Int = 0,
    val startMs: Long = 0,
    val elapsedMs: Long = 0,
    val summary: SessionSummary = SessionSummary.EMPTY,
    /** Whether the phone is currently reachable. */
    val phoneLinked: Boolean = false,
    /** The first look for a phone has come back; before that, "not linked" only means "not known yet". */
    val linkKnown: Boolean = false,
    /** A manual reconnect is in flight. */
    val linkRefreshing: Boolean = false,
    /** Seconds left on the lead-in before work starts, or null when not counting down. */
    val countdownSeconds: Int? = null,
    /** When the block in progress began, moved along by any pause — the rest stopwatch and a hold read it. */
    val segmentStartMs: Long = 0,
    /** Highest heart rate of the last work block, for how far it has come down since. */
    val peakBpm: Int = 0,
    /** The reps have been changed by hand this set; until then they're last time's, shown dimmed. */
    val repsTouched: Boolean = false,
    /** Reps this workout was done with last time, from the phone (slot → set → reps). */
    val previousReps: Map<String, Map<Int, Int>> = emptyMap(),
    /** An exercise chosen from the list, worked next whatever the plan would have picked. */
    val picked: NextUp? = null,
    /** The set just finished here, waiting for "How hard?". */
    val rating: NextUp? = null,
    /** The last effort given, where the dial opens next time. */
    val lastEffort: Int = DEFAULT_EFFORT,
    /** Reps logged so far, and how many work blocks: a workout with no plan has only the latter. */
    val repsLogged: Int = 0,
    val blocksDone: Int = 0,
    /** A phone knows this workout, so it's being saved there. */
    val claimed: Boolean = false,
    val finished: FinishedWorkout? = null,
) {
    val currentExercise: PlannedExercise? get() = plan.slot(currentSlotId)
    val isWorking: Boolean get() = currentSegment == SegmentType.ACTIVE
    val currentRound: Int get() = plan.roundOf(completedSets)

    /** What the next work block runs — the same rule the phone's live screen asks. */
    val upNext: NextUp?
        get() = picked ?: if (isWorking) plan.nextUp(currentSlotId, completedSets, deferred, roundOrder) else plan.upcoming(currentSlotId, completedSets, deferred, roundOrder)

    /** The set a skip acts on: the one being worked, or the one coming up while resting. */
    val focus: NextUp? get() = if (isWorking) currentSlotId?.let { NextUp(it, setIndex) } else upNext

    val focusExercise: PlannedExercise? get() = plan.slot(focus?.slotId)

    val isPaused: Boolean get() = running && status == SessionStatus.PAUSED
    val isHold: Boolean get() = currentExercise?.measure == ExerciseMeasure.SECONDS

    /** What this set aims for: last time's reps when known, else the plan's. */
    fun targetFor(slot: PlannedExercise, set: Int): Int {
        if (slot.measure == ExerciseMeasure.REPS) previousReps[slot.slotId]?.get(set)?.let { return it }
        return slot.sets().getOrNull(set - 1)?.reps
            ?: if (slot.measure == ExerciseMeasure.SECONDS) slot.targetSeconds else slot.targetReps
    }

    /** Sets settled and planned, for the ring and "Finish now?". */
    val setsDone: Int get() = if (plan.isEmpty) blocksDone else plan.exercises.sumOf { (completedSets[it.slotId] ?: 0).coerceAtMost(plan.targetSetsFor(it.slotId)) }
    val setsPlanned: Int get() = plan.exercises.sumOf { plan.targetSetsFor(it.slotId) }

    companion object { const val DEFAULT_EFFORT = 8 }
}

/**
 * Owns the live workout on the watch.
 *
 * Deliberately **application-scoped rather than held by a ViewModel**. Two things fall out of that
 * which the previous ViewModel-owned design couldn't do: a workout keeps tracking when the screen
 * turns off and the Activity is destroyed (essential — you don't stare at your wrist mid-set), and a
 * control message from the phone can start or steer a session while the watch UI isn't even open.
 *
 * All state mutation is confined to [scope], a single-threaded dispatcher, so the HR stream, the
 * tick loop, the UI and the inbound-message service can all poke at it without locks.
 *
 * **Heart rate is never dropped.** Every reading of the session is kept ([sessionLog]); the ones not
 * yet delivered wait in [pendingSamples] and go again on the next tick when a send fails (a failed
 * send used to lose them). The phone asks for a resend when it sees a gap, and once more after the
 * workout, so whatever the link lost is backfilled from here.
 */
object WearSessionManager {

    private val dispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "wear-session").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val _state = MutableStateFlow(WearSessionState())
    val state: StateFlow<WearSessionState> = _state.asStateFlow()

    private var appContext: Context? = null
    private var sender: PhoneSender? = null
    private var store: WearSessionStore? = null
    private var haptics: WatchHaptics? = null
    private var accumulator: LiveCalorieAccumulator? = null

    private var collectJob: Job? = null
    private var tickJob: Job? = null
    private var countdownJob: Job? = null

    /** Every reading of the session in progress, in measurement order — the source for any resend. */
    private val sessionLog = mutableListOf<HeartRateSample>()

    /** Readings captured but not yet delivered to the phone. */
    private val pendingSamples = mutableListOf<HeartRateSample>()

    /**
     * Guards [pendingSamples] and [sessionLog]. The collector, the tick, a resumed or replaced
     * workout and the phone's resend requests all touch them from different threads, and a flush
     * waits on the network between reading the list and trimming it — so an unguarded list was
     * cleared or trimmed underneath it, crashing the watch app (removeAt on an empty list).
     */
    private val readingsLock = Any()

    /** One delivery at a time, so two flushes can't send (and then trim) the same readings. */
    private val flushMutex = Mutex()
    private var lastHrFlushMs = 0L
    private var lastFailedSendMs = 0L
    private var lastStateSendMs = 0L

    /** The last finished session's readings, kept a while so the phone's end-of-workout resend can be answered. */
    private var lastEndedId: String? = null
    private var lastEndedLog: List<HeartRateSample> = emptyList()
    private var lastEndedAtMs = 0L

    /** Swappable so tests (and a future replay mode) can drive the manager without hardware. */
    var heartRateSourceFactory: (Context) -> HeartRateSource = { ResilientHeartRateSource(it) }

    fun attach(context: Context) {
        if (appContext != null) return
        val app = context.applicationContext
        appContext = app
        sender = PhoneSender(app)
        store = WearSessionStore(app)
        haptics = WatchHaptics(app)
        // A workout the process died in the middle of is still on disk: carry on with it.
        scope.launch { resumeSaved(app) }
        scope.launch {
            WearProfileHolder.profile.collect { profile -> accumulator?.updateProfile(profile) }
        }
        // Keep the connection indicator honest even when no workout is running.
        scope.launch {
            while (true) {
                val linked = sender?.hasPhone() == true
                _state.update { it.copy(phoneLinked = linked, linkKnown = true) }
                delay(LINK_POLL_MS)
            }
        }
    }

    /** Anything received from the phone proves the link is up. */
    private fun markPhoneHeard() = _state.update { it.copy(phoneLinked = true) }

    /** Re-resolve the phone node and announce ourselves — the watch's Reconnect button. */
    fun reconnectPhone() = scope.launch {
        _state.update { it.copy(linkRefreshing = true) }
        sender?.invalidateNow()
        send(ControlPayload(ControlCommand.PING, System.currentTimeMillis(), DeviceOrigin.WATCH))
        val linked = sender?.hasPhone() == true
        if (_state.value.running) sendState(force = true)
        _state.update { it.copy(phoneLinked = linked, linkRefreshing = false) }
    }

    /** Answer a phone's PING so its indicator can turn green. */
    private suspend fun announce() {
        send(ControlPayload(ControlCommand.HELLO, System.currentTimeMillis(), DeviceOrigin.WATCH))
        if (_state.value.running) sendState(force = true)
    }

    // ---- Local actions (user tapped the watch) — these broadcast to the phone ------------------

    fun startLocal(plan: WorkoutPlan = WorkoutPlan.EMPTY) = scope.launch {
        // The same rule the phone's setup screen uses.
        val type = if (plan.exercises.any { it.isWeighted }) ExerciseType.STRENGTH else ExerciseType.CALISTHENICS
        beginSession(UUID.randomUUID().toString(), type, plan, broadcast = true)
    }

    /** A light tick for a step of the bezel. */
    fun tick() { haptics?.tick() }

    /** Close the end-of-workout summary. */
    fun dismissFinished() = _state.update { it.copy(finished = null) }

    fun pauseLocal() = scope.launch {
        if (!pause()) return@launch
        send(ControlPayload(ControlCommand.PAUSE, System.currentTimeMillis(), DeviceOrigin.WATCH, sessionId = _state.value.sessionId))
        sendState(force = true)
    }

    fun resumeLocal() = scope.launch {
        if (!resume()) return@launch
        send(ControlPayload(ControlCommand.RESUME, System.currentTimeMillis(), DeviceOrigin.WATCH, sessionId = _state.value.sessionId))
        sendState(force = true)
    }

    private var pausedAtMs = 0L

    private fun pause(): Boolean {
        val cur = _state.value
        if (!cur.running || cur.status != SessionStatus.ACTIVE) return false
        cancelCountdown()
        pausedAtMs = System.currentTimeMillis()
        _state.update { it.copy(status = SessionStatus.PAUSED) }
        persist()
        haptics?.tick()
        return true
    }

    private fun resume(): Boolean {
        if (_state.value.status != SessionStatus.PAUSED) return false
        val gap = if (pausedAtMs > 0) System.currentTimeMillis() - pausedAtMs else 0L
        pausedAtMs = 0L
        // Stopwatches carry on from where they stood instead of jumping by the length of the pause.
        _state.update { it.copy(status = SessionStatus.ACTIVE, segmentStartMs = it.segmentStartMs + gap) }
        persist()
        haptics?.tick()
        return true
    }

    /** "How hard?" for the set just finished: saved on the phone's record of it as an RPE. */
    fun rate(effort: Int) = scope.launch {
        val cur = _state.value
        val set = cur.rating ?: return@launch
        _state.update { it.copy(rating = null, lastEffort = effort) }
        haptics?.tick()
        send(
            ControlPayload(
                ControlCommand.RATE_SET, System.currentTimeMillis(), DeviceOrigin.WATCH,
                sessionId = cur.sessionId, slotId = set.slotId, setIndex = set.setIndex, effort = effort,
            ),
        )
    }

    fun skipRating() = _state.update { it.copy(rating = null) }

    /** Put the exercise in focus off until the others are done. */
    fun deferLocal() = scope.launch {
        val cur = _state.value
        val slot = cur.focus?.slotId ?: return@launch
        val now = System.currentTimeMillis()
        abandonOpenSet(now)
        _state.update { it.copy(deferred = it.deferred + slot, picked = null, rating = null) }
        applyCurrentExerciseToAccumulator()
        send(ControlPayload(ControlCommand.DEFER, now, DeviceOrigin.WATCH, sessionId = cur.sessionId, slotId = slot))
        publish()
        sendState(force = true)
    }

    /** Drop the exercise in focus from today. The saved workout keeps it. */
    fun removeLocal() = scope.launch {
        val cur = _state.value
        val focus = cur.focus ?: return@launch
        val now = System.currentTimeMillis()
        abandonOpenSet(now)
        _state.update {
            val left = it.plan.copy(exercises = it.plan.exercises.filter { e -> e.slotId != focus.slotId })
            it.copy(
                plan = left, picked = null, rating = null, deferred = it.deferred - focus.slotId,
                currentSlotId = it.currentSlotId.takeIf { id -> id != focus.slotId } ?: left.exercises.firstOrNull()?.slotId,
            )
        }
        applyCurrentExerciseToAccumulator()
        send(
            ControlPayload(
                ControlCommand.SKIP_SET, now, DeviceOrigin.WATCH,
                sessionId = cur.sessionId, slotId = focus.slotId, setIndex = focus.setIndex, skipReason = SkipReason.REMOVED,
            ),
        )
        publish()
        sendState(force = true)
    }

    /** Turn an open set back into rest: it didn't happen, so nothing is banked for it. */
    private fun abandonOpenSet(now: Long) {
        cancelCountdown()
        if (!_state.value.isWorking) return
        accumulator?.startSegment(SegmentType.REST, now)
        _state.update { it.copy(currentSegment = SegmentType.REST, currentReps = 0, repsTouched = false, segmentStartMs = now) }
    }

    fun stopLocal() = scope.launch { endSession(broadcast = true) }

    /**
     * Work/rest toggle. Entering work runs the same short lead-in the phone uses — tapping again
     * during it cancels. Each device counts down locally and broadcasts only at the flip, so both
     * change state at the same instant without an extra protocol message.
     */
    fun toggleSegmentLocal() = scope.launch {
        val cur = _state.value
        when {
            cur.isPaused -> Unit
            cur.countdownSeconds != null -> cancelCountdown()
            cur.isWorking -> changeSegment(SegmentType.REST, broadcast = true)
            else -> startCountdownToWork()
        }
    }

    private fun startCountdownToWork() {
        countdownJob?.cancel()
        countdownJob = scope.launch {
            for (remaining in COUNTDOWN_SECONDS downTo 1) {
                _state.update { it.copy(countdownSeconds = remaining, rating = null) }
                haptics?.tick()
                delay(1_000)
            }
            _state.update { it.copy(countdownSeconds = null) }
            haptics?.go()
            changeSegment(SegmentType.ACTIVE, broadcast = true, target = _state.value.picked)
        }
    }

    private fun cancelCountdown() {
        countdownJob?.cancel()
        countdownJob = null
        _state.update { it.copy(countdownSeconds = null) }
    }

    /**
     * Do [slotId] next. Mid-set, the open set is dropped rather than banked: the counter opens on a
     * number nobody has performed yet.
     */
    fun pickLocal(slotId: String) = scope.launch {
        abandonOpenSet(System.currentTimeMillis())
        val set = (_state.value.completedSets[slotId] ?: 0) + 1
        _state.update { it.copy(picked = NextUp(slotId, set), rating = null) }
        selectSlot(slotId, broadcast = true)
        haptics?.tick()
    }

    /**
     * Skip the set in focus — what the watch's skip chip does. Resolved here at once so the watch moves
     * on; the phone applies the same skip and sends back its progress, which this then adopts. Nothing
     * is banked for a set that was open.
     */
    fun skipLocal() = scope.launch {
        val cur = _state.value
        if (!cur.running) return@launch
        val focus = cur.focus ?: return@launch
        val now = System.currentTimeMillis()
        abandonOpenSet(now)
        _state.update {
            it.copy(
                picked = null,
                rating = null,
                completedSets = it.completedSets + (focus.slotId to (it.completedSets[focus.slotId] ?: 0) + 1),
                deferred = it.deferred - focus.slotId,
                currentReps = 0,
            )
        }
        applyCurrentExerciseToAccumulator()
        send(
            ControlPayload(
                ControlCommand.SKIP_SET, now, DeviceOrigin.WATCH,
                sessionId = cur.sessionId, slotId = focus.slotId, setIndex = focus.setIndex,
                skipReason = SkipReason.SKIPPED,
            ),
        )
        publish()
        sendState(force = true)
    }

    /** Bump the rep counter for the block in progress. Synced to the phone when the set closes. */
    fun adjustReps(delta: Int) = scope.launch {
        val updated = (_state.value.currentReps + delta).coerceIn(0, 999)
        haptics?.tick()
        accumulator?.setCurrentReps(updated)
        _state.update { it.copy(currentReps = updated, repsTouched = true) }
        publish()
        // The phone shows the same number once the turning stops.
        repsJob?.cancel()
        repsJob = scope.launch {
            delay(REPS_QUIET_MS)
            val cur = _state.value
            if (!cur.running || !cur.isWorking) return@launch
            send(
                ControlPayload(
                    ControlCommand.SYNC_REPS, System.currentTimeMillis(), DeviceOrigin.WATCH,
                    sessionId = cur.sessionId, slotId = cur.currentSlotId, setIndex = cur.setIndex, reps = cur.currentReps,
                ),
            )
        }
    }

    private var repsJob: Job? = null

    // ---- Remote commands (phone drove this) — applied WITHOUT rebroadcast ---------------------

    /**
     * Apply a command that arrived from the phone. Nothing here re-broadcasts: that one rule is what
     * stops the two devices echoing each other into an infinite toggle loop.
     */
    fun applyControl(payload: ControlPayload) = scope.launch {
        Log.i("CalWear", "control ${payload.command} from ${payload.origin} session=${payload.sessionId}")
        markPhoneHeard()
        if (payload.sessionId != null && payload.sessionId == _state.value.sessionId) _state.update { it.copy(claimed = true) }
        when (payload.command) {
            ControlCommand.PING -> announce()
            ControlCommand.HELLO -> Unit // Already handled by markPhoneHeard above.
            ControlCommand.START -> beginSession(
                sessionId = payload.sessionId ?: UUID.randomUUID().toString(),
                type = payload.exerciseType ?: ExerciseType.CALISTHENICS,
                plan = payload.plan ?: WorkoutPlan.EMPTY,
                broadcast = false,
                // A rejoin (the phone's Reconnect) carries the workout's real start, so the clocks agree.
                startMs = payload.sessionStartMs,
                previousReps = payload.previousReps,
            )
            ControlCommand.STOP -> endSession(broadcast = false)
            // The phone already ran its own lead-in before sending these, so they apply at once. It
            // names the set it started; following it keeps the two from picking different exercises.
            ControlCommand.SET_ACTIVE -> {
                cancelCountdown()
                val target = payload.slotId?.takeIf { _state.value.plan.slot(it) != null }?.let { slot ->
                    NextUp(slot, payload.setIndex.takeIf { it > 0 } ?: ((_state.value.completedSets[slot] ?: 0) + 1))
                }
                changeSegment(SegmentType.ACTIVE, broadcast = false, target = target)
            }
            ControlCommand.SET_REST -> {
                cancelCountdown()
                changeSegment(SegmentType.REST, broadcast = false)
            }
            ControlCommand.SET_EXERCISE -> payload.slotId?.let { selectSlot(it, broadcast = false) }
            ControlCommand.LOG_SET -> {
                accumulator?.setCurrentReps(payload.reps)
                _state.update { it.copy(currentReps = payload.reps) }
                publish()
            }
            ControlCommand.SYNC_PLAN -> payload.plan?.let { plan -> adoptPlan(plan, payload) }
            // The phone answers its own skips with SYNC_PLAN progress; it doesn't forward these.
            ControlCommand.SKIP_SET, ControlCommand.DEFER -> Unit
            ControlCommand.REQUEST_HR -> resend(payload.sessionId, payload.sinceMs ?: 0L)
            ControlCommand.PAUSE -> pause()
            ControlCommand.RESUME -> resume()
            ControlCommand.SYNC_REPS -> {
                val cur = _state.value
                if (cur.isWorking && cur.currentSlotId == payload.slotId && cur.setIndex == payload.setIndex) {
                    repsJob?.cancel()
                    accumulator?.setCurrentReps(payload.reps)
                    _state.update { it.copy(currentReps = payload.reps, repsTouched = true) }
                    publish()
                }
            }
            // Watch → phone only.
            ControlCommand.RATE_SET -> Unit
            // Handled by WearListenerService before it reaches the session — see there.
            ControlCommand.CHECK_UPDATE -> Unit
        }
    }

    /**
     * A plan revision from the phone. With progress attached (after a skip, a deferral or an edit to
     * today's session) the watch takes the phone's whole picture — resolved sets, deferrals, where it
     * is and which block it's in — so the two can't drift a set apart.
     */
    private fun adoptPlan(plan: WorkoutPlan, payload: ControlPayload) {
        payload.previousReps?.let { last -> _state.update { it.copy(previousReps = last) } }
        val completed = payload.completed
        if (completed == null) {
            _state.update { it.copy(plan = plan, currentSlotId = it.currentSlotId ?: plan.exercises.firstOrNull()?.slotId) }
        } else {
            val segment = payload.segment ?: _state.value.currentSegment
            if (segment != _state.value.currentSegment) {
                // A skipped set ends its block without banking it — switch, don't bank.
                accumulator?.startSegment(segment, System.currentTimeMillis())
            }
            val switched = segment != _state.value.currentSegment
            _state.update {
                it.copy(
                    plan = plan,
                    segmentStartMs = if (switched) System.currentTimeMillis() else it.segmentStartMs,
                    // The phone's picture answers a skip or an edit; a pick that's gone from the plan goes too.
                    picked = it.picked?.takeIf { p -> plan.slot(p.slotId) != null },
                    completedSets = completed,
                    deferred = payload.deferred.orEmpty().toSet(),
                    roundOrder = payload.roundOrder,
                    currentSlotId = payload.slotId?.takeIf { id -> plan.slot(id) != null } ?: it.currentSlotId,
                    setIndex = payload.setIndex.takeIf { i -> i > 0 } ?: it.setIndex,
                    currentSegment = segment,
                    currentReps = if (segment == SegmentType.ACTIVE) it.currentReps else 0,
                )
            }
        }
        applyCurrentExerciseToAccumulator()
        publish()
        persist()
    }

    // ---- Session lifecycle ---------------------------------------------------------------------

    private suspend fun beginSession(
        sessionId: String,
        type: ExerciseType,
        plan: WorkoutPlan,
        broadcast: Boolean,
        startMs: Long? = null,
        previousReps: Map<String, Map<Int, Int>>? = null,
    ) {
        val running = _state.value
        if (running.running) {
            // The same workout again — a rejoin while this copy is alive — changes nothing.
            if (running.sessionId == sessionId || broadcast) return
            // The phone started a different one: this copy is stale (a workout the phone already
            // finished, resumed here after a restart). The phone's workout wins.
            endSession(broadcast = false)
        }
        val now = System.currentTimeMillis()
        val profile = WearProfileHolder.profile.value
        val firstSlot = plan.exercises.firstOrNull()

        // Opens in REST, matching the phone — the workout begins when you do, not when the app does.
        accumulator = LiveCalorieAccumulator(profile).apply { begin(now, SegmentType.REST) }
        synchronized(readingsLock) {
            sessionLog.clear()
            pendingSamples.clear()
        }
        lastHrFlushMs = now
        lastFailedSendMs = 0L
        lastStateSendMs = 0L

        _state.value = WearSessionState(
            running = true,
            sessionId = sessionId,
            exerciseType = type,
            status = SessionStatus.ACTIVE,
            currentSegment = SegmentType.REST,
            plan = plan,
            currentSlotId = firstSlot?.slotId,
            currentReps = 0,
            setIndex = 1,
            startMs = startMs ?: now,
            segmentStartMs = now,
            previousReps = previousReps.orEmpty(),
            // From the phone, it's theirs already; from here, once a phone has taken it.
            claimed = !broadcast,
            phoneLinked = running.phoneLinked,
            linkKnown = running.linkKnown,
            lastEffort = running.lastEffort,
            lastBpm = running.lastBpm,
        )
        applyCurrentExerciseToAccumulator()
        persist()

        if (broadcast) announceStart()
        haptics?.go()
        startCollecting()
        startTicking()
    }

    /** Tell the phone about a workout started here. Tried again until it's heard, as long as no set is done. */
    private suspend fun announceStart() {
        val cur = _state.value
        val heard = send(
            ControlPayload(
                ControlCommand.START, System.currentTimeMillis(), DeviceOrigin.WATCH, cur.exerciseType, cur.sessionId, cur.plan,
                sessionStartMs = cur.startMs,
            ),
        )
        if (heard) _state.update { it.copy(claimed = true) }
    }

    private suspend fun endSession(broadcast: Boolean) {
        if (!_state.value.running) return
        Log.i("CalWear", "endSession broadcast=$broadcast session=${_state.value.sessionId}")
        val now = System.currentTimeMillis()
        collectJob?.cancel()
        tickJob?.cancel()
        countdownJob?.cancel()
        accumulator?.advanceTo(now)
        flushHr(force = true)
        // Keep this session's readings a while: the phone asks for them once more after the stop.
        lastEndedId = _state.value.sessionId
        lastEndedLog = synchronized(readingsLock) { sessionLog.toList() }
        lastEndedAtMs = now

        val before = _state.value
        val told = !broadcast ||
            send(ControlPayload(ControlCommand.STOP, now, DeviceOrigin.WATCH, sessionId = before.sessionId))
        val summary = accumulator?.snapshot(now) ?: SessionSummary.EMPTY
        _state.update {
            it.copy(
                running = false,
                status = SessionStatus.COMPLETED,
                elapsedMs = now - it.startMs,
                summary = summary,
                countdownSeconds = null,
                rating = null,
                picked = null,
                finished = FinishedWorkout(
                    name = before.plan.name,
                    kcal = summary.totalKcal.toInt(),
                    reps = before.repsLogged,
                    avgBpm = summary.avgHr,
                    durationMs = now - before.startMs,
                    saved = before.claimed && told,
                ),
            )
        }
        haptics?.done()
        sendState(force = true)
    }

    /**
     * Close the current block and open the next. Switching *out* of work carries the reps just
     * performed with it, which is what feeds the mechanical-work term of the calorie estimate.
     */
    private suspend fun changeSegment(type: SegmentType, broadcast: Boolean, target: NextUp? = null) {
        val cur = _state.value
        if (!cur.running || cur.currentSegment == type) return
        val now = System.currentTimeMillis()

        if (cur.currentSegment == SegmentType.ACTIVE && broadcast) {
            // Tell the phone how many reps that set was, so its record matches ours.
            send(
                ControlPayload(
                    command = ControlCommand.LOG_SET,
                    timestampMs = now,
                    origin = DeviceOrigin.WATCH,
                    sessionId = cur.sessionId,
                    slotId = cur.currentSlotId,
                    reps = cur.currentReps,
                    setIndex = cur.setIndex,
                ),
            )
        }

        val finishedSlot = cur.currentSlotId
        val banked = cur.currentSegment == SegmentType.ACTIVE && finishedSlot != null
        val finishedExercise = cur.plan.slot(finishedSlot)
        // Asked only for a set finished here, and only where it means something: not a warm-up, not a stretch.
        val askEffort = banked && broadcast && finishedExercise != null && cur.currentReps > 0 &&
            cur.plan.phaseOf(finishedExercise) == SlotPhase.MAIN && !finishedExercise.isWarmup(cur.setIndex)
        val completed = if (banked) {
            cur.completedSets + (finishedSlot!! to (cur.completedSets[finishedSlot] ?: 0) + 1)
        } else {
            cur.completedSets
        }
        val deferred = if (banked) cur.deferred - finishedSlot!! else cur.deferred

        // Going back to work: the plan decides what's next — same function the phone calls, so a
        // circuit rotates and a split completes each exercise identically on both devices. A start
        // the phone named wins outright.
        var slotId = cur.currentSlotId
        var setIndex = cur.setIndex
        if (type == SegmentType.ACTIVE) {
            (target ?: cur.plan.upcoming(slotId, completed, deferred, cur.roundOrder))?.let { slotId = it.slotId; setIndex = it.setIndex }
        }

        accumulator?.startSegment(type, now)
        // Match the phone: a work block opens on the plan's target rather than zero, so "did the
        // target" needs no taps and both wrists show the same number.
        val openingReps = if (type == SegmentType.ACTIVE) defaultRepsFor(cur.plan.slot(slotId), setIndex) else 0
        val counted = if (banked && cur.plan.countsReps(finishedSlot)) cur.currentReps else 0
        _state.update {
            it.copy(
                currentSegment = type,
                completedSets = completed,
                deferred = deferred,
                currentSlotId = slotId,
                setIndex = setIndex,
                currentReps = openingReps,
                repsTouched = false,
                segmentStartMs = now,
                picked = if (type == SegmentType.ACTIVE) null else it.picked,
                rating = if (askEffort) NextUp(finishedSlot!!, cur.setIndex) else null,
                // Work: a new peak to find. Rest: hold on to the one just reached.
                peakBpm = if (type == SegmentType.ACTIVE) it.lastBpm else it.peakBpm,
                repsLogged = it.repsLogged + counted,
                blocksDone = it.blocksDone + if (cur.currentSegment == SegmentType.ACTIVE) 1 else 0,
            )
        }
        holdTargetTold = false
        if (cur.currentSegment == SegmentType.ACTIVE && broadcast) haptics?.tick()
        applyCurrentExerciseToAccumulator()

        if (broadcast) {
            val cmd = if (type == SegmentType.ACTIVE) ControlCommand.SET_ACTIVE else ControlCommand.SET_REST
            send(ControlPayload(cmd, now, DeviceOrigin.WATCH, sessionId = cur.sessionId, slotId = slotId, setIndex = setIndex))
        }
        publish()
        sendState(force = true)
    }

    private suspend fun selectSlot(slotId: String, broadcast: Boolean) {
        val cur = _state.value
        if (!cur.running || cur.currentSlotId == slotId) return
        val now = System.currentTimeMillis()

        // Selecting a different exercise closes the current block — it's a different movement, so it
        // must be scored separately rather than smeared into the previous one.
        accumulator?.startSegment(cur.currentSegment, now)
        _state.update {
            it.copy(
                currentSlotId = slotId,
                setIndex = (it.completedSets[slotId] ?: 0) + 1,
                currentReps = 0,
                rating = null,
            )
        }
        applyCurrentExerciseToAccumulator()

        if (broadcast) {
            send(
                ControlPayload(
                    ControlCommand.SET_EXERCISE, now, DeviceOrigin.WATCH,
                    sessionId = cur.sessionId, slotId = slotId,
                ),
            )
        }
        publish()
        sendState(force = true)
    }

    /**
     * The reps a work block opens on: the target for *this set* (per-set when the plan carries it,
     * else the uniform target), or 0 when free-form. Reads through [PlannedExercise.sets] so an older
     * watch build and a per-set plan agree on the number.
     */
    private fun defaultRepsFor(slot: PlannedExercise?, setIndex: Int): Int {
        slot ?: return 0
        // A hold counts up from zero; it used to be logged at its target however long it was held.
        if (slot.measure == ExerciseMeasure.SECONDS) return 0
        return _state.value.targetFor(slot, setIndex)
    }

    private var holdTargetTold = false

    /** A hold's count is the seconds since it began; buzz twice at the target so you needn't look. */
    private fun countHold(now: Long) {
        val cur = _state.value
        val slot = cur.currentExercise ?: return
        if (!cur.isWorking || !cur.isHold) return
        val held = ((now - cur.segmentStartMs) / 1000).toInt().coerceAtLeast(0)
        accumulator?.setCurrentReps(held)
        _state.update { it.copy(currentReps = held) }
        if (!holdTargetTold && held >= cur.targetFor(slot, cur.setIndex)) {
            holdTargetTold = true
            haptics?.target()
        }
    }

    /** Push the current exercise's physical profile into the accumulator so scoring reflects it. */
    private fun applyCurrentExerciseToAccumulator() {
        val cur = _state.value
        val exercise = cur.currentExercise
        accumulator?.setCurrentExercise(exercise?.slotId, exercise?.name, exercise?.metabolics)
        accumulator?.setCurrentReps(cur.currentReps)
    }

    // ---- Surviving a restart ------------------------------------------------------------------------

    /** Write the running workout to disk (or clear it once it's over) — see [WearSessionStore]. */
    private fun persist() {
        val st = _state.value
        val s = store ?: return
        if (!st.running) {
            s.clear()
            return
        }
        s.save(
            SavedWatchSession(
                sessionId = st.sessionId,
                exerciseType = st.exerciseType,
                plan = st.plan,
                startMs = st.startMs,
                status = st.status,
                currentSegment = st.currentSegment,
                currentSlotId = st.currentSlotId,
                setIndex = st.setIndex,
                completedSets = st.completedSets,
                deferred = st.deferred,
                roundOrder = st.roundOrder,
                segmentStartMs = st.segmentStartMs,
                previousReps = st.previousReps,
                picked = st.picked?.let { it.slotId to it.setIndex },
                repsLogged = st.repsLogged,
                peakBpm = st.peakBpm,
                currentReps = st.currentReps,
                repsTouched = st.repsTouched,
                blocksDone = st.blocksDone,
                claimed = st.claimed,
                savedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    /**
     * Pick up the workout this process died in the middle of. Heart rate starts again (a Health
     * Services exercise still running for this app is simply re-attached), the keep-alive service is
     * asked back, and the phone hears from this copy at once. If the phone has since finished that
     * workout, it answers the state report by stopping this one.
     */
    private suspend fun resumeSaved(context: Context) {
        val saved = store?.load() ?: return
        if (_state.value.running) return
        val now = System.currentTimeMillis()
        if (now - saved.savedAtMs > RESUME_WINDOW_MS) {
            store?.clear()
            return
        }
        accumulator = LiveCalorieAccumulator(WearProfileHolder.profile.value).apply { begin(now, saved.currentSegment) }
        synchronized(readingsLock) {
            sessionLog.clear()
            pendingSamples.clear()
        }
        lastHrFlushMs = now
        lastFailedSendMs = 0L
        lastStateSendMs = 0L
        _state.value = WearSessionState(
            running = true,
            sessionId = saved.sessionId,
            exerciseType = saved.exerciseType,
            status = saved.status,
            currentSegment = saved.currentSegment,
            plan = saved.plan,
            currentSlotId = saved.currentSlotId,
            setIndex = saved.setIndex,
            completedSets = saved.completedSets,
            deferred = saved.deferred,
            roundOrder = saved.roundOrder,
            startMs = saved.startMs,
            segmentStartMs = saved.segmentStartMs.takeIf { it > 0 } ?: now,
            previousReps = saved.previousReps,
            picked = saved.picked?.let { (slot, set) -> NextUp(slot, set) },
            repsLogged = saved.repsLogged,
            peakBpm = saved.peakBpm,
            currentReps = saved.currentReps,
            repsTouched = saved.repsTouched,
            blocksDone = saved.blocksDone,
            claimed = saved.claimed,
        )
        // Paused when it died: the pause goes on from the last time it was written down.
        if (saved.status == SessionStatus.PAUSED) pausedAtMs = saved.savedAtMs
        applyCurrentExerciseToAccumulator()
        WearSessionService.start(context)
        startCollecting()
        startTicking()
        publish()
        sendState(force = true)
    }

    // ---- Streams ---------------------------------------------------------------------------------

    private fun startCollecting() {
        val ctx = appContext ?: return
        collectJob?.cancel()
        collectJob = scope.launch {
            runCatching {
                heartRateSourceFactory(ctx).samples().collect { sample ->
                    if (_state.value.status != SessionStatus.ACTIVE) return@collect
                    accumulator?.addSample(sample)
                    synchronized(readingsLock) {
                        sessionLog.mergeReadings(listOf(sample))
                        pendingSamples += sample
                    }
                    _state.update { it.copy(lastBpm = sample.bpm, peakBpm = if (it.isWorking) maxOf(it.peakBpm, sample.bpm) else it.peakBpm) }
                    flushHr(force = false)
                }
            }
        }
    }

    private fun startTicking() {
        tickJob?.cancel()
        tickJob = scope.launch {
            while (true) {
                delay(TICK_MS)
                if (!_state.value.running) break
                if (_state.value.status != SessionStatus.ACTIVE) continue
                val now = System.currentTimeMillis()
                accumulator?.advanceTo(now)
                countHold(now)
                publish()
                if (!_state.value.claimed && _state.value.blocksDone == 0 && _state.value.phoneLinked) announceStart()
                flushHr(force = false)
                sendState(force = false)
            }
        }
    }

    /** Recompute the UI snapshot. O(1) now — this used to walk the whole session every tick. */
    private fun publish() {
        val now = System.currentTimeMillis()
        val snap = accumulator?.snapshot(now) ?: return
        _state.update { it.copy(elapsedMs = now - it.startMs, summary = snap) }
    }

    /**
     * Deliver what's pending. Readings go as soon as they arrive (Health Services hands them over every
     * few seconds during an exercise); after a failed send they wait a moment and go again with the
     * rest, instead of being dropped.
     */
    private suspend fun flushHr(force: Boolean) {
        if (synchronized(readingsLock) { pendingSamples.isEmpty() }) return
        flushMutex.withLock {
            val now = System.currentTimeMillis()
            if (!force && now - lastFailedSendMs < RETRY_AFTER_FAILURE_MS) return
            while (true) {
                val batch = synchronized(readingsLock) { pendingSamples.take(MAX_BATCH) }
                if (batch.isEmpty()) return
                val payload = HrBatchPayload(_state.value.sessionId, batch)
                val delivered = sender?.send(
                    WearSync.PATH_HR_BATCH,
                    WearJson.encodeToString(HrBatchPayload.serializer(), payload).toByteArray(),
                ) == true
                if (!delivered) {
                    lastFailedSendMs = now
                    return
                }
                // Drop exactly what was delivered — the list may have been cleared or have grown
                // while the send was in flight.
                synchronized(readingsLock) { pendingSamples.removeAll(batch.toSet()) }
                lastHrFlushMs = now
            }
        }
    }

    /**
     * The phone asked for everything after [sinceMs] — it saw a gap, or the workout just ended. Answered
     * from the running session's log, or the last finished one's for a while after it stops.
     */
    private suspend fun resend(sessionId: String?, sinceMs: Long) {
        val current = _state.value
        val log = when {
            current.running && sessionId == current.sessionId -> synchronized(readingsLock) { sessionLog.toList() }
            sessionId != null && sessionId == lastEndedId &&
                System.currentTimeMillis() - lastEndedAtMs < KEEP_ENDED_LOG_MS -> lastEndedLog
            else -> return
        }
        log.filter { it.timestampMs > sinceMs }.chunked(MAX_BATCH).forEach { chunk ->
            sender?.send(
                WearSync.PATH_HR_BATCH,
                WearJson.encodeToString(HrBatchPayload.serializer(), HrBatchPayload(sessionId!!, chunk)).toByteArray(),
            )
        }
    }

    private suspend fun sendState(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastStateSendMs < STATE_SEND_MS) return
        lastStateSendMs = now

        persist()
        val st = _state.value
        val payload = SessionStatePayload(
            sessionId = st.sessionId,
            exerciseType = st.exerciseType,
            status = st.status,
            currentSegment = st.currentSegment,
            startMs = st.startMs,
            elapsedActiveMs = st.summary.activeDurationMs,
            elapsedRestMs = st.summary.restDurationMs,
            liveKcal = st.summary.totalKcal,
            lastBpm = st.lastBpm,
            avgHr = st.summary.avgHr,
            slotId = st.currentSlotId,
            exerciseName = st.currentExercise?.name,
            currentReps = st.currentReps,
            setIndex = st.setIndex,
            unclaimed = !st.claimed,
        )
        sender?.send(
            WearSync.PATH_SESSION_STATE,
            WearJson.encodeToString(SessionStatePayload.serializer(), payload).toByteArray(),
        )
    }

    /** Whether it reached a phone. */
    private suspend fun send(payload: ControlPayload): Boolean =
        sender?.send(
            WearSync.PATH_CONTROL,
            WearJson.encodeToString(ControlPayload.serializer(), payload).toByteArray(),
        ) == true

    private const val TICK_MS = 1_000L

    /** How long the rep counter must sit still before its number goes to the phone. */
    private const val REPS_QUIET_MS = 350L

    /** A saved workout older than this when the app comes back isn't resumed — it ended without us. */
    private const val RESUME_WINDOW_MS = 3 * 60 * 60_000L

    /** Readings per message — well under the Data Layer's message size limit. */
    private const val MAX_BATCH = 500

    /** After a failed send, wait this long before trying the pending readings again. */
    private const val RETRY_AFTER_FAILURE_MS = 2_000L

    /** How long a finished session's readings are kept for the phone's end-of-workout resend. */
    private const val KEEP_ENDED_LOG_MS = 15 * 60_000L

    /** Session state follows heart rate closely enough that the phone's other figures stay live. */
    private const val STATE_SEND_MS = 1_000L
    private const val LINK_POLL_MS = 10_000L
    private const val COUNTDOWN_SECONDS = 3
}
