package com.calistapp.wear.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Text
import com.calistapp.core.model.PlannedExercise
import com.calistapp.core.model.SlotPhase
import com.calistapp.core.model.formatKg
import com.calistapp.core.sync.WatchHomePage
import com.calistapp.core.sync.WatchTag
import com.calistapp.updater.UpdateState
import com.calistapp.wear.session.FinishedWorkout
import com.calistapp.wear.session.WearSessionState
import java.time.LocalDate
import java.time.format.TextStyle as DayStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/* Every position below is on the 225 dp face (see [Face]); `at(y)` is a line centred that far down. */

private fun BoxScope.at(y: Float): Modifier = Modifier.align(Alignment.TopCenter).offset(y = y.dp)

internal fun stopwatch(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    return if (h > 0) "%d:%02d:%02d".format(h, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

private fun count(n: Int, one: String, many: String) = "$n ${if (n == 1) one else many}"

/**
 * A name in at most two lines: as large as fits, down to a size still readable at arm's length, and only
 * then cut. The catalogue's longest exercise name is 64 characters.
 *
 * Finding the size has to be cheap: it runs as a page slides in, and a stalled frame there swallows the
 * swipe that caused it. So the longest word is measured once (widths scale with size), and the two-line
 * fit is a handful of halvings instead of a walk through every size.
 */
@Composable
private fun Name(
    text: String,
    largest: Float,
    smallest: Float = 10.5f,
    modifier: Modifier = Modifier,
    color: Color = Chalk,
    align: TextAlign = TextAlign.Center,
) {
    val measurer = rememberTextMeasurer(cacheSize = 0)
    BoxWithConstraints(modifier, contentAlignment = if (align == TextAlign.Start) Alignment.CenterStart else Alignment.Center) {
        val w = constraints.maxWidth
        val h = if (constraints.hasBoundedHeight) constraints.maxHeight else Constraints.Infinity
        val density = LocalDensity.current
        val size = remember(text, w, h, density) {
            // A word broken in the middle reads worse than a smaller name.
            val longest = text.split(' ').maxByOrNull { it.length }.orEmpty()
            val wordWidth = measurer.measure(longest, display(largest), maxLines = 1, softWrap = false).size.width.coerceAtLeast(1)
            var high = (largest * w / wordWidth * 0.98f).coerceIn(smallest, largest)
            fun fits(size: Float) = measurer.measure(text, display(size), maxLines = 2, constraints = Constraints(maxWidth = w))
                .let { !it.hasVisualOverflow && it.size.height <= h }
            if (fits(high)) return@remember high
            var low = smallest
            repeat(4) { val mid = (low + high) / 2; if (fits(mid)) low = mid else high = mid }
            low
        }
        Text(text, style = display(size, color).copy(textAlign = align), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** A number that lands on each change with a small, quick pop. */
@Composable
private fun BigNumber(value: String, dim: Boolean = false, color: Color = Chalk, size: Float = if (value.length > 2) 40f else 54f) {
    val pop = remember { Animatable(1f) }
    var shown by remember { mutableStateOf(value) }
    LaunchedEffect(value) {
        if (value != shown) {
            shown = value
            pop.snapTo(0.88f)
            pop.animateTo(1f, tween(110, easing = EaseOut))
        }
    }
    Text(
        value, style = display(size, color, tracking = -0.04f), maxLines = 1,
        modifier = Modifier.graphicsLayer { scaleX = pop.value; scaleY = pop.value; alpha = if (dim) 0.45f else 1f },
    )
}

@Composable
private fun HeartRate(bpm: Int, drop: Int = 0, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        HeartGlyph()
        // A dash until the sensor has found a pulse, rather than a zero.
        Text(if (bpm > 0) "$bpm" else "–", style = display(14f))
        if (drop > 0) Text("−$drop", style = display(12.5f, Sky))
    }
}

// ---- Home ------------------------------------------------------------------------------------------------

/**
 * One page per workout: swipe up or turn the bezel. The first is what today is for: the planned workout, or
 * today's result once it's done. The last always lets you just start.
 */
@Composable
internal fun BoxScope.HomeScreen(
    pages: List<WatchHomePage>,
    flick: FlickState,
    time: String,
    phoneAway: Boolean,
    onStart: (WatchHomePage) -> Unit,
) {
    val live = LocalLive.current
    val cardPx = with(LocalDensity.current) { 98.dp.toPx() }
    val flingPx = with(LocalDensity.current) { 215.dp.toPx() }
    val finger = remember { FingerTrace() }
    var travelled by remember { mutableFloatStateOf(0f) }
    val slop = LocalViewConfiguration.current.touchSlop
    val drag = rememberDraggableState { delta -> travelled += delta; flick.drag(-delta / cardPx) }
    Box(
        Modifier.fillMaxSize().then(finger.modifier).draggable(
            drag, Orientation.Vertical, enabled = live,
            onDragStarted = { travelled = 0f; flick.dragStart() },
            onDragStopped = {
                val whole = finger.travel.y.let { t -> if (abs(t) > slop) t - sign(t) * slop else 0f }
                if (abs(whole - travelled) > slop) flick.drag(-(whole - travelled) / cardPx)
                flick.release(-finger.velocity().y / cardPx, flingPx / cardPx)
            },
        ),
    )
    Text(time, style = label(weight = FontWeight.SemiBold), modifier = at(35f))
    Box(
        at(50f).size(176.dp, 98.dp)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                // Pages dissolve into the time above and the button below instead of being cut.
                drawRect(
                    Brush.verticalGradient(0f to Color.Transparent, 0.1f to Color.Black, 0.92f to Color.Black, 1f to Color.Transparent),
                    blendMode = BlendMode.DstIn,
                )
            },
    ) {
        // The neighbours stay ready just outside, so a swipe finds them already laid out. Read as a whole
        // number: the pages move in the draw phase, and nothing here is rebuilt while they do.
        val near by remember(flick) { derivedStateOf { flick.at.value.roundToInt() } }
        pages.forEachIndexed { i, page ->
            if (i in near - 1..near + 1) {
                Column(
                    Modifier.fillMaxSize().graphicsLayer {
                        val away = i - flick.at.value
                        translationY = away * size.height
                        alpha = 1f - 0.6f * abs(away).coerceAtMost(1f)
                    },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                ) { HomeCard(page, phoneAway) }
            }
        }
    }
    val page = pages.getOrNull(flick.target) ?: pages.last()
    Pool(
        when (page) { is WatchHomePage.Done -> "Train again"; is WatchHomePage.Workout -> "Start"; is WatchHomePage.Free -> "Just start" },
        calm = page is WatchHomePage.Done,
    ) { onStart(page) }
}

@Composable
private fun HomeCard(page: WatchHomePage, phoneAway: Boolean) {
    when (page) {
        is WatchHomePage.Done -> {
            GlassCheck(52f)
            Text("Done today", style = display(20f))
            Text("${page.done.kcal} kcal · ${count(page.done.reps, "rep", "reps")}", style = label())
        }
        is WatchHomePage.Workout -> {
            val today = page.tag == WatchTag.Today && !phoneAway
            Text(if (phoneAway) "No phone nearby" else tagText(page.tag), style = label(13f, if (today) FlameGlow else Ash, FontWeight.Bold), maxLines = 1)
            Name(page.workout.name.ifBlank { "Workout" }, largest = 22f, modifier = Modifier.size(142.dp, 47.dp))
            val plan = page.workout.plan
            Text("${count(plan.exercises.size, "exercise", "exercises")} · ${plan.estimatedMinutes} min", style = label(), maxLines = 1)
        }
        is WatchHomePage.Free -> {
            if (page.noWorkouts) {
                Text("No workouts yet", style = display(17.5f))
                Text("Build one on your phone, or just start", style = label(), modifier = Modifier.width(138.dp))
            } else {
                Text(if (phoneAway) "No phone nearby" else "No plan needed", style = label(13f, Ash, FontWeight.Bold))
                Name("Just start", largest = 22f, modifier = Modifier.size(142.dp, 47.dp))
                Text("Time and heart rate", style = label(), maxLines = 1)
            }
        }
    }
}

private fun tagText(tag: WatchTag): String = when (tag) {
    WatchTag.Today -> "Today"
    is WatchTag.InDays -> if (tag.days == 1) "Tomorrow" else LocalDate.now().plusDays(tag.days.toLong()).dayOfWeek.getDisplayName(DayStyle.FULL, Locale.getDefault())
    WatchTag.NothingPlanned -> "Nothing planned"
    WatchTag.Saved -> "Saved"
}

/** Heart rate needs asking for once; without it there's still a workout to run, so it can be skipped. */
@Composable
internal fun BoxScope.PermissionScreen(onAllow: () -> Unit) {
    Box(at(46f)) { HeartGlyph(30f) }
    Text("Heart rate", style = display(20f), modifier = at(82f))
    Text("Your calories are counted from it", style = label(), modifier = at(110f).width(140.dp))
    Pool("Allow", onClick = onAllow)
}

/** Said before the workout rather than after it. */
@Composable
internal fun BoxScope.AloneScreen(onStart: () -> Unit) {
    Text("No phone nearby", style = display(18f), modifier = at(56f))
    Text("You can still train, but this workout won’t be saved", style = label(13f), modifier = at(86f).width(138.dp))
    Pool("Start", calm = true, onClick = onStart)
}

// ---- The workout ---------------------------------------------------------------------------------------

@Composable
internal fun BoxScope.WorkScreen(state: WearSessionState, now: Long, onReps: (Int) -> Unit, onDone: () -> Unit) {
    val exercise = state.currentExercise
    if (exercise == null) {
        // No plan: nothing to count, so the set's own time is the number.
        Text("Set ${state.blocksDone + 1}", style = display(17f), modifier = at(48f))
        Box(at(82f)) { BigNumber(stopwatch(now - state.segmentStartMs), size = 44f) }
        HeartRate(state.lastBpm, modifier = at(134f))
        Pool("Done", onClick = onDone)
        return
    }
    Name(exercise.name, largest = 17f, modifier = at(40f).size(112.dp, 27.dp))
    Text(setLine(state, exercise), style = label(), maxLines = 1, modifier = at(69f))
    if (state.isHold) {
        Box(at(78f).height(54.dp), contentAlignment = Alignment.Center) { BigNumber("${state.currentReps}") }
        Text(if (state.currentReps == 1) "second held" else "seconds held", style = label(), modifier = at(132f))
    } else {
        Bead(52f, 110f, "One rep fewer", { onReps(-1) }) { GlyphIcon(Glyph.MINUS) }
        Bead(173f, 110f, "One rep more", { onReps(1) }) { GlyphIcon(Glyph.PLUS) }
        // Dimmed while it's still last time's number; lit once it's yours.
        Box(at(78f).height(54.dp), contentAlignment = Alignment.Center) { BigNumber("${state.currentReps}", dim = !state.repsTouched) }
        HeartRate(state.lastBpm, modifier = at(132f))
    }
    Pool("Done", onClick = onDone)
}

/** "Set 2 of 3 · +5 kg", or the round in a circuit, or the phase during a warm-up or cool-down. */
private fun setLine(state: WearSessionState, exercise: PlannedExercise): String {
    val plan = state.plan
    val phase = plan.phaseOf(exercise)
    val where = when {
        phase != SlotPhase.MAIN -> phase.label
        plan.isCircuit -> "Round ${state.setIndex}/${plan.rounds.coerceAtLeast(1)}"
        else -> "Set ${state.setIndex} of ${plan.targetSetsFor(exercise.slotId)}"
    }
    val kg = exercise.sets().getOrNull(state.setIndex - 1)?.weightKg ?: exercise.addedWeightKg
    val what = when {
        state.isHold -> "hold ${state.targetFor(exercise, state.setIndex)}s"
        kg > 0 -> "+${formatKg(kg)} kg"
        plan.isCircuit -> return where
        else -> "bodyweight"
    }
    return "$where · $what"
}

@Composable
internal fun BoxScope.EffortScreen(value: Int, wasHold: Boolean, restMs: Long, onChange: (Int) -> Unit, onSave: () -> Unit) {
    Text("How hard?", style = display(17f), modifier = at(43f))
    Text("Rest ${stopwatch(restMs)}", style = label(), modifier = at(65f))
    Bead(52f, 110f, "Easier", { onChange(value - 1) }) { GlyphIcon(Glyph.MINUS) }
    Bead(173f, 110f, "Harder", { onChange(value + 1) }) { GlyphIcon(Glyph.PLUS) }
    Box(at(78f).height(54.dp), contentAlignment = Alignment.Center) { BigNumber("$value") }
    Text((if (wasHold) HOLD_WORDS else EFFORT_WORDS)[value], style = label(), modifier = at(132f))
    Pool("Save", onClick = onSave)
}

private val EFFORT_WORDS = listOf(
    "", "very easy", "very easy", "easy", "easy", "5 reps left", "4 reps left", "3 reps left", "2 reps left", "1 rep left", "nothing left",
)

/** "Reps left" says nothing about a plank. */
private val HOLD_WORDS = listOf(
    "", "very easy", "very easy", "easy", "easy", "steady", "steady", "hard", "very hard", "nearly all out", "nothing left",
)

@Composable
internal fun BoxScope.RestScreen(state: WearSessionState, now: Long, onExercises: () -> Unit, onStart: () -> Unit, onFinish: () -> Unit) {
    val opening = state.blocksDone == 0
    val nextUp = state.upNext
    val next = state.plan.slot(nextUp?.slotId)
    val allDone = !state.plan.isEmpty && next == null
    Text(if (allDone) "All sets done" else if (opening) "Warm up" else "Rest", style = label(), modifier = at(39f))
    Box(at(52f)) { Text(stopwatch(now - state.segmentStartMs), style = display(44f, tracking = -0.04f), maxLines = 1) }
    HeartRate(state.lastBpm, drop = if (opening || state.lastBpm == 0) 0 else state.peakBpm - state.lastBpm, modifier = at(97f))
    if (allDone) {
        Text("Nice work", style = label(13f), modifier = at(123f))
        Pool("Finish", onClick = onFinish)
        return
    }
    Row(
        at(114f)
            .size(146.dp, 35.dp)
            .then(if (next != null) Modifier.pressable("Next: ${next.name}. Change exercise", 0.96f, onExercises) else Modifier)
            .background(Color.White.copy(alpha = 0.1f), RoundedCornerShape(50))
            .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(50))
            .padding(start = 14.dp, end = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(next?.name ?: "Next set", style = display(13.5f).copy(textAlign = TextAlign.Start), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (next != null && nextUp != null) nextLine(state, next, nextUp.setIndex) else "Set ${state.blocksDone + 1}",
                style = label(11.5f).copy(textAlign = TextAlign.Start, lineHeight = 13.sp), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (next != null) GlyphIcon(Glyph.CHEVRON, 14f, Ash)
    }
    Pool("Start", onClick = onStart)
}

private fun nextLine(state: WearSessionState, next: PlannedExercise, set: Int): String {
    val phase = state.plan.phaseOf(next)
    val aim = state.targetFor(next, set)
    val amount = if (next.measure == com.calistapp.core.model.ExerciseMeasure.SECONDS) "${aim}s" else count(aim, "rep", "reps")
    return when {
        phase != SlotPhase.MAIN -> "${phase.label} · $amount"
        state.plan.isCircuit -> "Round $set/${state.plan.rounds.coerceAtLeast(1)} · $amount"
        else -> "Set $set of ${state.plan.targetSetsFor(next.slotId)} · $amount"
    }
}

@Composable
internal fun BoxScope.CountScreen(seconds: Int, onCancel: () -> Unit) {
    Text("Get ready", style = label(13f), modifier = at(48f))
    Box(at(64f)) { BigNumber("$seconds", size = 78f) }
    Pool("Cancel", calm = true, onClick = onCancel)
}

@Composable
internal fun BoxScope.PausedScreen(elapsedMs: Long, hasPlan: Boolean, onExercises: () -> Unit, onFinish: () -> Unit, onResume: () -> Unit) {
    Text("Paused", style = label(13f), modifier = at(43f))
    val clock = stopwatch(elapsedMs)
    Box(at(58f).height(48.dp), contentAlignment = Alignment.Center) { Text(clock, style = display(if (clock.length > 5) 33f else 44f, tracking = -0.04f), maxLines = 1) }
    Row(at(108f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (hasPlan) SmallPill("Exercises", 80f, onExercises)
        SmallPill("Finish", 68f, onFinish)
    }
    Pool("Resume", onClick = onResume)
}

@Composable
private fun SmallPill(text: String, width: Float, onClick: () -> Unit) {
    Box(
        Modifier.size(width.dp, 38.dp).pressable(text, 0.96f, onClick)
            .background(Color.White.copy(alpha = 0.1f), RoundedCornerShape(50))
            .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(50)),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = label(13f, Chalk, FontWeight.SemiBold), maxLines = 1) }
}

@Composable
internal fun BoxScope.ControlsScreen(hasPlan: Boolean, onPause: () -> Unit, onExercises: () -> Unit, onSkip: () -> Unit, onFinish: () -> Unit) {
    @Composable
    fun control(x: Float, y: Float, name: String, glyph: Glyph, onClick: () -> Unit) {
        Bead(x, y, name, onClick) { GlyphIcon(glyph) }
        Text(name, style = label(12f, Chalk, FontWeight.SemiBold), maxLines = 1, modifier = Modifier.offset((x - 40f).dp, (y + 24f).dp).width(80.dp))
    }
    if (hasPlan) {
        control(77f, 77f, "Pause", Glyph.PAUSE, onPause)
        control(148f, 77f, "Exercises", Glyph.LIST, onExercises)
        control(77f, 144f, "Skip", Glyph.SKIP, onSkip)
        control(148f, 144f, "Finish", Glyph.STOP, onFinish)
    } else {
        control(77f, 108f, "Pause", Glyph.PAUSE, onPause)
        control(148f, 108f, "Finish", Glyph.STOP, onFinish)
    }
}

/** The body every list shares: scrolls inside the glass and fades at its edges. */
@Composable
private fun BoxScope.LensList(title: String, scroll: ScrollState, content: @Composable () -> Unit) {
    Box(
        Modifier.align(Alignment.Center).size((LENS_R * 2).dp)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(
                    Brush.verticalGradient(0f to Color.Transparent, 0.14f to Color.Black, 0.8f to Color.Black, 1f to Color.Transparent),
                    blendMode = BlendMode.DstIn,
                )
            },
    ) {
        Column(
            Modifier.fillMaxSize().verticalScroll(scroll, enabled = LocalLive.current).padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Spacer(Modifier.height(16.dp))
            Text(title, style = label(13f, weight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 120.dp))
            content()
            Spacer(Modifier.height(48.dp))
        }
    }
}

@Composable
private fun ListRow(
    title: String,
    description: String = title,
    detail: String? = null,
    current: Boolean = false,
    tint: Color = Chalk,
    end: @Composable (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(17.dp)
    Row(
        Modifier.fillMaxWidth().pressable(description, 0.96f, onClick)
            .background(if (current) FlameHot.copy(alpha = 0.2f) else Color.White.copy(alpha = 0.085f), shape)
            .border(1.dp, if (current) FlameGlow.copy(alpha = 0.7f) else Color.White.copy(alpha = 0.1f), shape)
            .heightIn(min = 46.dp)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Name(title, largest = 13.5f, color = tint, align = TextAlign.Start)
            if (detail != null) Text(detail, style = label(11.5f).copy(textAlign = TextAlign.Start), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        end?.invoke()
    }
}

@Composable
internal fun BoxScope.ExercisesScreen(state: WearSessionState, scroll: ScrollState, onPick: (String) -> Unit) {
    val current = state.focus?.slotId
    val density = LocalDensity.current
    // Open on the one you're at: in a long workout it's rarely the first.
    LaunchedEffect(Unit) {
        val i = state.plan.exercises.indexOfFirst { it.slotId == current }
        if (i > 1) scroll.scrollTo(with(density) { ((i - 1) * 51).dp.roundToPx() })
    }
    LensList("Go to", scroll) {
        state.plan.exercises.forEach { e ->
            val planned = state.plan.targetSetsFor(e.slotId)
            val done = (state.completedSets[e.slotId] ?: 0).coerceAtMost(planned)
            ListRow(
                e.name, "${e.name}, $done of $planned done", current = e.slotId == current,
                end = {
                    if (done >= planned) GlyphIcon(Glyph.CHECK, 15f, FlameGlow)
                    else Text("$done/$planned", style = label(12f, if (e.slotId == current) FlameGlow else Ash, FontWeight.SemiBold), maxLines = 1)
                },
            ) { onPick(e.slotId) }
        }
    }
}

@Composable
internal fun BoxScope.SkipScreen(name: String, scroll: ScrollState, onSkip: () -> Unit, onLater: () -> Unit, onRemove: () -> Unit) {
    LensList("Skip ${if (name.length > 14) "this one" else name}?", scroll) {
        ListRow("Skip this set", onClick = onSkip)
        ListRow("Do it later", onClick = onLater)
        ListRow("Remove today", tint = Color(0xFFFF9A9A), onClick = onRemove)
    }
}

@Composable
internal fun BoxScope.FinishScreen(state: WearSessionState, onFinish: () -> Unit) {
    Text("Finish now?", style = display(17f), modifier = at(51f))
    Row(at(76f), verticalAlignment = Alignment.Bottom) {
        Text("${state.setsDone}", style = display(38f))
        if (!state.plan.isEmpty) Text(" / ${state.setsPlanned}", style = display(22f, Ash), modifier = Modifier.padding(bottom = 4.dp))
    }
    val of = if (state.plan.isEmpty) state.setsDone else state.setsPlanned
    Text(if (of == 1) "set done" else "sets done", style = label(), modifier = at(121f))
    Pool("Finish", onClick = onFinish)
}

@Composable
internal fun BoxScope.DoneScreen(done: FinishedWorkout, onClose: () -> Unit) {
    GlassCheck(70f, at(38f))
    Text("%,d kcal".format(done.kcal), style = display(23f), maxLines = 1, modifier = at(93f))
    val figures = listOfNotNull(
        if (done.reps > 0) count(done.reps, "rep", "reps") else stopwatch(done.durationMs),
        done.avgBpm.takeIf { it > 0 }?.let { "$it avg bpm" },
    ).joinToString(" · ")
    Text(figures, style = label(), maxLines = 1, modifier = at(120f))
    Text(
        if (done.saved) "Saved to your phone" else "No phone, not saved",
        style = label(11.5f, if (done.saved) Ash else Coral), maxLines = 1, modifier = at(135f),
    )
    Pool("Close", calm = true, onClick = onClose)
}

// ---- To the right of home: the phone link and updates --------------------------------------------------

@Composable
internal fun BoxScope.SettingsScreen(
    state: WearSessionState,
    update: UpdateState,
    scroll: ScrollState,
    backgroundMissing: Boolean,
    onReconnect: () -> Unit,
    onAllowAlways: () -> Unit,
    onCheckUpdate: () -> Unit,
    onInstallUpdate: () -> Unit,
    onDismissUpdate: () -> Unit,
) {
    LensList("Settings", scroll) {
        ListRow(
            "Phone",
            detail = when { state.linkRefreshing -> "Looking for it…"; state.phoneLinked -> "Connected"; else -> "Not connected. Press to retry" },
            tint = if (state.phoneLinked) Chalk else Color(0xFFFF9A9A),
            onClick = onReconnect,
        )
        if (backgroundMissing) ListRow("Heart rate", detail = "Allow with the screen off too", onClick = onAllowAlways)
        when (update) {
            is UpdateState.Idle -> ListRow("Check for update", onClick = onCheckUpdate)
            is UpdateState.UpToDate -> ListRow("Up to date", detail = "Version ${update.current.name}", onClick = onCheckUpdate)
            is UpdateState.Checking -> ListRow("Checking…", onClick = {})
            is UpdateState.Available -> ListRow("Download ${update.update.version.name}", onClick = onCheckUpdate)
            is UpdateState.Downloading -> ListRow(
                if (update.reconnecting) "Reconnecting…" else "Downloading ${update.version.name}",
                // A dropped connection picks up where it stopped, and the screen can sleep through it.
                detail = update.progress?.let { "${(it * 100).toInt()}%" } ?: "Starting", onClick = {},
            )
            is UpdateState.ReadyToInstall -> ListRow("Install ${update.version.name}", detail = "Confirm on the watch", current = true, onClick = onInstallUpdate)
            is UpdateState.Failed -> ListRow("Update failed", detail = update.message, tint = Color(0xFFFF9A9A), onClick = onDismissUpdate)
        }
    }
}
