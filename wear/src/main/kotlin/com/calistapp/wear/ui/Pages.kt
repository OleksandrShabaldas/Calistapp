package com.calistapp.wear.ui

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/** A page that can lie over the workout (or the home screen). Each comes in from the right. */
internal enum class Page { SETTINGS, ALONE, CONTROLS, EXERCISES, SKIP, FINISH }

/** The app's springs, by feel: [response] in seconds; bounce only ever follows a drag. */
private fun motion(response: Float, dragged: Boolean): AnimationSpec<Float> {
    val w = 2f * PI.toFloat() / response
    return spring(dampingRatio = if (dragged) 0.88f else 1f, stiffness = w * w, visibilityThreshold = 0.002f)
}

@Composable
internal fun rememberReduceMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        runCatching { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }.getOrDefault(false)
    }
}

private fun elastic(raw: Float, max: Float = 1f): Float =
    if (raw < 0f) raw * 0.2f else if (raw > max) max + (raw - max) * 0.2f else raw

/**
 * Pages stacked over whatever is running underneath. Swipe left for the next one, right to go back, which
 * is also the watch's own Back gesture, so it means the same thing everywhere.
 *
 * [x] is how far the top page is pushed off to the right: 0 covers the lens, 1 is gone. The finger, a tap
 * and the first-time peek all move that one number, so any of them can take over from another half-way.
 */
@Stable
internal class PageStack(private val scope: CoroutineScope, private val reduceMotion: Boolean) {
    val pages = mutableStateListOf<Page>()
    val x = Animatable(0f)

    /** Where the top page is heading. The page you're heading *to* is the one that takes presses. */
    var goal by mutableFloatStateOf(0f)
        private set
    private var job: Job? = null
    private var raw = 0f
    private var opening = false
    private var dragging = false

    val top: Page? get() = pages.lastOrNull()

    /** The page in charge: during a slide, the one that will be left standing. */
    val current: Page? get() = if (goal > 0.5f) pages.getOrNull(pages.size - 2) else pages.lastOrNull()

    fun open(page: Page) {
        settleNow()
        if (pages.lastOrNull() == page) return
        pages.add(page)
        job = scope.launch { x.snapTo(1f); run(0f, 0f, false) }
        goal = 0f
    }

    fun back() {
        settleNow()
        if (pages.isEmpty()) return
        job = scope.launch { run(1f, 0f, false) }
    }

    /** Back to what's underneath in one slide, however many pages deep: a choice was made, or the workout moved on. */
    fun closeAll() {
        if (goal > 0.5f && pages.size <= 1) return // Already on its way.
        settleNow()
        dragging = false
        if (pages.isEmpty()) return
        while (pages.size > 1) pages.removeAt(0)
        job = scope.launch { run(1f, 0f, false) }
    }

    private suspend fun run(to: Float, velocity: Float, dragged: Boolean) {
        goal = to
        if (reduceMotion) x.snapTo(to) else x.animateTo(to, motion(0.34f, dragged), velocity)
        finish()
    }

    /** The slide is over: a page that left is taken away, and the one beneath covers the lens. */
    private suspend fun finish() {
        if (goal > 0.5f) {
            pages.removeLastOrNull()
            goal = 0f
            x.snapTo(0f)
        }
    }

    /** A new tap mid-slide: jump to where it was going and carry on from there. */
    private fun settleNow() {
        if (job?.isActive != true) return
        job?.cancel()
        if (goal > 0.5f) pages.removeLastOrNull()
        goal = 0f
    }

    /** [by] in lens widths, right positive. [next] is the page to the right of here, if there is one. */
    fun drag(by: Float, next: Page?) {
        if (!dragging) {
            val inFlight = job?.isActive == true
            when {
                inFlight -> { job?.cancel(); raw = x.value; opening = goal < 0.5f }
                by < 0 && next != null && next != top -> { pages.add(next); raw = 1f; opening = true }
                by > 0 && pages.isNotEmpty() -> { raw = 0f; opening = false }
                else -> return
            }
            dragging = true
        }
        raw += by
        val to = elastic(raw)
        job = scope.launch { x.snapTo(to) }
    }

    /** @return false when the drag had nothing to move, so the caller may treat it as Back. */
    fun release(velocity: Float, fling: Float): Boolean {
        if (!dragging) return false
        dragging = false
        val away = when {
            abs(velocity) > fling -> velocity > 0
            opening -> raw > 0.6f
            else -> raw > 0.4f
        }
        job = scope.launch { run(if (away) 1f else 0f, velocity, true) }
        return true
    }

    /** Show once that something waits to the right: it leans in and goes back. Any touch takes it over. */
    fun peek(page: Page) {
        if (reduceMotion || pages.isNotEmpty() || dragging || job?.isActive == true) return
        pages.add(page)
        goal = 1f
        job = scope.launch {
            x.snapTo(1f)
            x.animateTo(0.78f, motion(0.4f, false))
            delay(160)
            run(1f, 0f, false)
        }
    }
}

@Composable
internal fun rememberPageStack(): PageStack {
    val scope = rememberCoroutineScope()
    val reduce = rememberReduceMotion()
    return remember { PageStack(scope, reduce) }
}

/**
 * Where the finger really went, kept beside `draggable`.
 *
 * A watch drops frames, and then a quick swipe reaches the app as one or two samples: `draggable` reports
 * the distance up to the last sample before the lift, and no speed at all, so a clear swipe sprang back.
 * This watches the same touch without taking it, the lift included, and falls back to distance over time
 * when there are too few samples to measure a speed.
 */
@Stable
internal class FingerTrace {
    private var downAt = 0L
    private var from = Offset.Zero
    private var last = Offset.Zero
    private var lastAt = 0L
    private val tracker = VelocityTracker()

    /** From the touch down to now. */
    val travel: Offset get() = last - from

    fun velocity(): Offset {
        val v = tracker.calculateVelocity()
        if (v.x != 0f || v.y != 0f) return Offset(v.x, v.y)
        val ms = lastAt - downAt
        // Only for something that was over quickly: a slow drag that stopped has no speed.
        return if (ms in 1..350) travel * (1000f / ms) else Offset.Zero
    }

    val modifier = Modifier.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            tracker.resetTracking()
            from = down.position; last = from; downAt = down.uptimeMillis; lastAt = downAt
            tracker.addPointerInputChange(down)
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                tracker.addPointerInputChange(change)
                last = change.position; lastAt = change.uptimeMillis
                if (!change.pressed) break
            }
        }
    }
}

/**
 * Lays [root] and the stacked pages on the lens and routes the sideways swipe. [next] is the page to the
 * right of the current one; [onBackAtRoot] is a right swipe with nothing left to go back to.
 */
@Composable
internal fun PageLayers(
    stack: PageStack,
    next: Page?,
    onSwiped: () -> Unit,
    onBackAtRoot: () -> Unit,
    root: @Composable BoxScope.() -> Unit,
    page: @Composable BoxScope.(Page) -> Unit,
) {
    val lensPx = with(LocalDensity.current) { (LENS_R * 2).dp.toPx() }
    val flingPx = with(LocalDensity.current) { 500.dp.toPx() }
    val finger = remember { FingerTrace() }
    var travelled by remember { mutableFloatStateOf(0f) }
    val viewConfiguration = LocalViewConfiguration.current
    val dragState = rememberDraggableState { delta ->
        travelled += delta
        stack.drag(delta / lensPx, next)
    }
    Box(
        Modifier.fillMaxSize().then(finger.modifier).draggable(
            dragState, Orientation.Horizontal,
            onDragStarted = { travelled = 0f; onSwiped() },
            onDragStopped = {
                // The stretch between the last sample and the lift, which `draggable` never hands over.
                val slop = viewConfiguration.touchSlop
                val whole = finger.travel.x.let { t -> if (abs(t) > slop) t - sign(t) * slop else 0f }
                val missing = whole - travelled
                if (abs(missing) > slop) { travelled += missing; stack.drag(missing / lensPx, next) }
                val v = finger.velocity().x
                if (!stack.release(v / lensPx, flingPx / lensPx) && (travelled > lensPx * 0.4f || v > flingPx)) onBackAtRoot()
            },
        ),
    ) {
        val moving by remember { derivedStateOf { stack.x.value > 0f } }
        val n = stack.pages.size
        if (n == 0 || (n == 1 && moving)) Layer(stack, isTop = false, covered = n > 0, live = n == 0 || stack.goal > 0.5f, content = root)
        stack.pages.forEachIndexed { i, p ->
            val isTop = i == n - 1
            if (isTop || (i == n - 2 && moving)) {
                key(i, p) { Layer(stack, isTop, covered = !isTop, live = if (isTop) stack.goal < 0.5f else stack.goal > 0.5f) { page(p) } }
            }
        }
    }
}

@Composable
private fun Layer(stack: PageStack, isTop: Boolean, covered: Boolean, live: Boolean, content: @Composable BoxScope.() -> Unit) {
    CompositionLocalProvider(LocalLive provides live) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val w = (LENS_R * 2).dp.toPx()
                    if (isTop) translationX = stack.x.value * w
                    else if (covered) {
                        val f = 1f - stack.x.value.coerceIn(0f, 1f)
                        translationX = -0.3f * f * w
                        alpha = 1f - 0.8f * f
                    }
                }
                // Its own piece of glass while it travels, so the page beneath doesn't show through.
                .then(if (isTop) Modifier.drawBehind { if (stack.x.value > 0f) drawCircle(LensDark, LENS_R.dp.toPx()) } else Modifier),
            content = content,
        )
    }
}

/** The home screen's vertical pages: swipe up or turn the bezel. [at] is the position in pages. */
@Stable
internal class FlickState(private val scope: CoroutineScope, private val reduceMotion: Boolean, private val onTurn: () -> Unit) {
    val at = Animatable(0f)
    var target by mutableIntStateOf(0)
        private set
    var count by mutableIntStateOf(1)
    private var raw = 0f
    private var from = 0

    private val last get() = (count - 1).coerceAtLeast(0)

    fun turnTo(page: Int, velocity: Float = 0f, dragged: Boolean = false) {
        val to = page.coerceIn(0, last)
        if (to != target) onTurn()
        target = to
        scope.launch { if (reduceMotion) at.snapTo(to.toFloat()) else at.animateTo(to.toFloat(), motion(0.32f, dragged), velocity) }
    }

    fun turnBy(steps: Int) = turnTo(target + steps)

    fun reset() { target = 0; scope.launch { at.snapTo(0f) } }

    fun dragStart() { raw = at.value; from = at.value.roundToInt() }

    fun drag(pages: Float) {
        raw += pages
        val to = elastic(raw, last.toFloat())
        scope.launch { at.snapTo(to) }
    }

    fun release(velocity: Float, fling: Float) =
        turnTo(if (abs(velocity) > fling) from + sign(velocity).toInt() else raw.roundToInt(), velocity, dragged = true)
}
