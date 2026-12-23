package com.calistapp.app.ui.detail

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.calistapp.app.data.ai.AiResult
import com.calistapp.app.data.ai.InsightsRepository
import com.calistapp.app.data.profile.ProfileRepository
import com.calistapp.app.data.session.SessionRepository
import com.calistapp.core.calorie.CalorieAudit
import com.calistapp.core.calorie.CalorieEngine
import com.calistapp.core.model.Segment
import com.calistapp.core.model.SegmentType
import com.calistapp.core.model.SetLog
import com.calistapp.core.model.SlotPhase
import com.calistapp.core.model.UserProfile
import com.calistapp.core.model.WorkoutPlan
import com.calistapp.core.model.WorkoutSession
import com.calistapp.core.progress.ExerciseProgress
import com.calistapp.core.progress.ExerciseSessionEntry
import com.calistapp.core.progress.PerformedSession
import com.calistapp.core.progress.PhaseSummary
import com.calistapp.core.progress.PersonalRecord
import com.calistapp.core.progress.ProgressPoint
import com.calistapp.core.progress.RecordKind
import com.calistapp.core.progress.TimelineExercise
import com.calistapp.core.progress.bestProgression
import com.calistapp.core.progress.exerciseHistory
import com.calistapp.core.progress.exerciseProgressFor
import com.calistapp.core.progress.lastSessionDeltas
import com.calistapp.core.progress.personalRecords
import com.calistapp.core.progress.phaseSummary
import com.calistapp.core.progress.sessionTimeline
import com.calistapp.core.progress.trainingRhythm
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import javax.inject.Inject

sealed interface AiUiState {
    data object Idle : AiUiState
    data object Loading : AiUiState
    data class Error(val message: String) : AiUiState
}

/** Everything the personal-best popup shows about the beaten movement, beyond the record itself. */
data class PbDetail(
    val progress: ExerciseProgress?,
    val history: List<ExerciseSessionEntry>,
    val chart: List<ProgressPoint>,
    val chartLabel: String,
)

private fun chartLabel(kind: RecordKind): String = when (kind) {
    RecordKind.REPS -> "reps"
    RecordKind.WEIGHT -> "weight"
    RecordKind.VOLUME -> "volume"
}

/** The coach's planning limit as the sheet shows it. */
data class CoachDays(
    /** Days a week the athlete chose, or null while the coach goes by their history. */
    val chosen: Int? = null,
    /** How often they really train ("about once a week"), once there's enough history to say. */
    val rhythm: String? = null,
    /** Put the question up front: never answered, or real weeks have moved away from the answer. */
    val ask: Boolean = false,
)

private const val ASK_AGAIN_MS = 28L * 24 * 60 * 60 * 1000

@HiltViewModel
class SessionDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val sessionRepository: SessionRepository,
    private val insightsRepository: InsightsRepository,
    private val engine: CalorieEngine,
    private val profileRepository: ProfileRepository,
) : ViewModel() {

    private val sessionId: String = checkNotNull(savedStateHandle["sessionId"])

    val session: StateFlow<WorkoutSession?> = sessionRepository.observeSession(sessionId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val profile: StateFlow<UserProfile> = profileRepository.profile
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UserProfile())

    /**
     * The derivation behind this session's calorie figure.
     *
     * Re-run rather than stored: the raw heart-rate samples and segments are all persisted, so the
     * engine can reproduce its own working on demand, and there's no risk of a saved explanation
     * describing a computation the code no longer does. The screen cross-checks the recomputed total
     * against the one recorded at the time and says so if the profile has changed since.
     */
    val audit: StateFlow<CalorieAudit?> = combine(session, profile) { s, p ->
        s?.let { engine.explain(it, p) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The whole performance history — shared by records, deltas and the recovery trend. */
    private val performed: StateFlow<List<PerformedSession>> = sessionRepository.observePerformed()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Records this session beat, judged against everything performed before it. */
    val records: StateFlow<List<PersonalRecord>> = performed
        .map { personalRecords(it, sessionId) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * The beaten movement's own history, for the personal-best popup — its all-time records, a
     * progression chart, and a session list. Keyed by exercise. A first-time weighted PB has no prior
     * weight to chart, so the chart falls back to whichever metric actually has a trend (usually reps),
     * rather than showing an empty popup.
     */
    val pbDetails: StateFlow<Map<String, PbDetail>> = combine(performed, records) { hist, recs ->
        recs.associate { rec ->
            val key = rec.exerciseKey
            // Prefer charting the record's own metric when it actually has a trend; otherwise fall back
            // to whichever metric has the most points (a first weighted PB has only one weight point).
            val own = bestProgression(hist, key, rec.kind)
            val (chart, kind) = if (own.size >= 2) {
                own to rec.kind
            } else {
                val best = listOf(RecordKind.WEIGHT, RecordKind.REPS, RecordKind.VOLUME)
                    .map { it to bestProgression(hist, key, it) }
                    .maxByOrNull { it.second.size }
                if (best != null && best.second.size >= 2) best.second to best.first else emptyList<ProgressPoint>() to rec.kind
            }
            key to PbDetail(
                progress = exerciseProgressFor(hist, key),
                history = exerciseHistory(hist, key),
                chart = chart,
                chartLabel = if (chart.size >= 2) chartLabel(kind) else "",
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Per-exercise reps change vs the most recent earlier session containing it. Keyed by name. */
    val deltas: StateFlow<Map<String, Int>> = performed
        .map { lastSessionDeltas(sessionId, it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** The athlete's recent mean HR-recovery, for the "vs your recent average" line in the popup. */
    val recentRecoveryMeanDrop: StateFlow<Int?> = performed
        .map { hist ->
            val drops = hist.asSequence()
                .filter { it.id != sessionId }
                .sortedByDescending { it.startMs }
                .take(10)
                .mapNotNull { it.hrRecoveryMeanDrop }
                .toList()
            if (drops.isEmpty()) null else drops.average().roundToInt()
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * The session's exercises in the order performed, with rest-between and per-exercise timing. The
     * workout proper only: the warm-up and cool-down are their own blocks ([phases]), not exercises.
     */
    val timeline: StateFlow<List<TimelineExercise>> = session
        .map { s ->
            s?.summary?.let { summary ->
                sessionTimeline(s.segments.filter { s.plan.phaseOf(it.slotId) == SlotPhase.MAIN }, summary.perExercise)
            } ?: emptyList()
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The warm-up and cool-down this session had, each as one block. */
    val phases: StateFlow<List<PhaseSummary>> = session
        .map { s -> s?.let { listOfNotNull(it.phaseSummary(SlotPhase.WARM_UP), it.phaseSummary(SlotPhase.COOL_DOWN)) }.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Max HR the zone colouring on the HR graph is scaled against. */
    val maxHr: StateFlow<Int> = profile
        .map { it.effectiveMaxHr }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 190)

    private val _aiState = MutableStateFlow<AiUiState>(AiUiState.Idle)
    val aiState: StateFlow<AiUiState> = _aiState.asStateFlow()

    /** What the coach plans around, and whether it should (still) be asking — see [CoachDays]. */
    val coachDays: StateFlow<CoachDays> = combine(
        profileRepository.goals, profileRepository.trainingDaysSetAtMs, performed,
    ) { goals, setAt, history ->
        val now = System.currentTimeMillis()
        val rhythm = trainingRhythm(history, now)?.takeIf { it.isKnown }
        val chosen = goals.trainingDays
        // Asked until answered (a skip counts), then only when real weeks have clearly moved, and never
        // within a month of the last answer.
        val rested = now - (setAt ?: 0L) > ASK_AGAIN_MS
        val ask = rested && (chosen == null || rhythm?.disagreesWith(chosen) == true)
        CoachDays(chosen = chosen, rhythm = rhythm?.phrase, ask = ask)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CoachDays())

    /** The athlete's answer to "how many days fit your life?" — saved, then the plan is written to it. */
    fun setTrainingDays(days: Int) {
        if (_aiState.value is AiUiState.Loading) return
        viewModelScope.launch {
            profileRepository.saveTrainingDays(days)
            generateInsight()
        }
    }

    /** "Go by my history" — no number; the coach reads the rhythm instead. */
    fun skipTrainingDays() {
        if (_aiState.value is AiUiState.Loading) return
        viewModelScope.launch {
            profileRepository.skipTrainingDays()
            if (session.value?.aiInsight == null) generateInsight()
        }
    }

    fun generateInsight() {
        val current = session.value ?: return
        val summary = current.summary ?: return
        if (_aiState.value is AiUiState.Loading) return
        _aiState.value = AiUiState.Loading
        viewModelScope.launch {
            val days = profileRepository.goals.first().trainingDays
            when (val result = insightsRepository.analyzeSession(current, summary, profile.value, performed.value, days)) {
                is AiResult.Success -> {
                    sessionRepository.updateInsight(sessionId, result.text)
                    _aiState.value = AiUiState.Idle
                }
                is AiResult.Failure -> _aiState.value = AiUiState.Error(result.message)
            }
        }
    }

    /**
     * How the session felt, in the athlete's own words.
     *
     * Written straight through on every edit rather than behind a Save button: there is nothing to
     * validate, and a note lost because you navigated away without pressing something is a worse
     * outcome than a few extra writes. Already carried into the AI prompt, which is what makes it
     * worth capturing at all.
     */
    fun setNotes(notes: String) {
        viewModelScope.launch { sessionRepository.updateNotes(sessionId, notes) }
    }

    /** Rating of perceived exertion, 1–10. Null clears it. */
    fun setRpe(rpe: Int?) {
        viewModelScope.launch { sessionRepository.updateRpe(sessionId, rpe) }
    }

    /** Trained outside (true) or inside (false): the cold-day medal reads it with the weather. */
    fun setOutdoor(outdoor: Boolean) {
        viewModelScope.launch { sessionRepository.updateOutdoor(sessionId, outdoor) }
    }

    /**
     * Correct the reps recorded against performed sets, keyed by when each set began.
     *
     * Two things go wrong often enough to need this: a miscount, and forgetting to log a set at all
     * — the second leaves a block of real work sitting at zero reps, which costs it the mechanical
     * floor the engine would otherwise apply. Editing writes through to the *segments*, not just the
     * set logs, because the segments are what the engine scores; the logs are rebuilt from them so
     * the two can't disagree afterwards.
     *
     * The session is then rescored and restored. Note this rescores against your profile as it is
     * now — if your weight has changed since, the figure moves for that reason too.
     */
    fun applySetEdits(repsBySetStart: Map<Long, Int>) {
        if (repsBySetStart.isEmpty()) return
        viewModelScope.launch {
            val session = sessionRepository.getSession(sessionId) ?: return@launch

            val segments = session.segments.map { segment ->
                if (segment.type != SegmentType.ACTIVE) return@map segment
                val reps = repsBySetStart[segment.startMs] ?: return@map segment
                segment.copy(reps = reps.coerceAtLeast(0))
            }

            val summary = engine.compute(
                samples = session.samples,
                segments = segments,
                profile = profile.value,
                endMs = session.endMs,
                plan = session.plan,
            )
            sessionRepository.saveSession(
                session.copy(
                    segments = segments,
                    setLogs = rebuildSetLogs(segments, session.plan),
                    summary = summary,
                ),
            )
        }
    }

    /**
     * Derive the set log from the segments, so an edited session's "what I performed" matches what
     * was actually scored. Blocks left at zero reps produce no log — they happened, but there is
     * nothing to record about them beyond the time, which the segment already holds.
     */
    private fun rebuildSetLogs(segments: List<Segment>, plan: WorkoutPlan): List<SetLog> {
        val setCounts = mutableMapOf<String, Int>()
        return segments.mapNotNull { segment ->
            if (segment.type != SegmentType.ACTIVE) return@mapNotNull null
            val slotId = segment.slotId ?: return@mapNotNull null
            val index = (setCounts[slotId] ?: 0) + 1
            setCounts[slotId] = index
            if (segment.reps <= 0) return@mapNotNull null
            SetLog(
                slotId = slotId,
                exerciseId = plan.slot(slotId)?.exerciseId.orEmpty(),
                exerciseName = segment.exerciseName.orEmpty(),
                setIndex = index,
                reps = segment.reps,
                startMs = segment.startMs,
                endMs = segment.endMs ?: segment.startMs,
            )
        }
    }

    fun deleteSession(onDone: () -> Unit) {
        viewModelScope.launch {
            sessionRepository.deleteSession(sessionId)
            onDone()
        }
    }
}
