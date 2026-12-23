package com.calistapp.wear.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.ViewConfiguration
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.calistapp.core.model.ExerciseMeasure
import com.calistapp.core.sync.WatchHomePage
import com.calistapp.core.sync.homePages
import com.calistapp.updater.UpdateState
import com.calistapp.wear.session.WearSessionState
import com.calistapp.wear.session.WearSessionViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Background sensor access, gated behind its own permission from Android 13 onwards. Named as a
 * literal because the constant doesn't exist in older compile targets.
 */
private const val BACKGROUND_SENSORS = "android.permission.BODY_SENSORS_BACKGROUND"

private fun needsBackgroundSensors(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

private fun Context.holds(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

/** Below API 33 the foreground grant already covers background reads, so treat it as held. */
private fun hasBackgroundSensors(context: Context): Boolean = !needsBackgroundSensors() || context.holds(BACKGROUND_SENSORS)

/** Same story: a literal, because the constant arrived with API 33. */
private const val POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"

private fun hasNotifications(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || context.holds(POST_NOTIFICATIONS)

/**
 * Hold the display on while [active].
 *
 * A window flag rather than a wake lock, deliberately: it applies only while this window is in
 * front and the platform clears it when the window goes away, so there is nothing here that can be
 * left holding the screen on after the app is gone.
 */
@Composable
private fun KeepScreenOn(active: Boolean) {
    val view = LocalView.current
    DisposableEffect(active) {
        view.keepScreenOn = active
        onDispose { view.keepScreenOn = false }
    }
}

/** What's underneath the pages: decided by the workout, never by navigation. */
private enum class Root { PERMISSION, HOME, WORK, EFFORT, REST, COUNT, PAUSED, DONE }

private fun rootOf(s: WearSessionState, askPermission: Boolean): Root = when {
    s.running && s.isPaused -> Root.PAUSED
    s.running && s.countdownSeconds != null -> Root.COUNT
    s.running && s.rating != null -> Root.EFFORT
    s.running && s.isWorking -> Root.WORK
    s.running -> Root.REST
    s.finished != null -> Root.DONE
    askPermission -> Root.PERMISSION
    else -> Root.HOME
}

/** Orange is work, blue is recovery, grey is everything that stands still. */
private fun accentOf(root: Root, page: Page?): Color = when {
    page == Page.FINISH -> FlameHot
    page != null || root == Root.PAUSED -> Steel
    root == Root.REST -> Sky
    else -> FlameHot
}

@Composable
fun WearApp(viewModel: WearSessionViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val update by viewModel.updateState.collectAsStateWithLifecycle()
    val library by viewModel.library.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val reduceMotion = rememberReduceMotion()

    // While a workout runs, hold the screen on. Letting the watch doze mid-set suspends the
    // Activity, and with it the heart-rate collection and the phone sync — so the set you did
    // with the screen off never reaches the phone. Battery is the trade, and for the length
    // of a workout it's the right one. Also held through an update download for the same
    // "don't look like you crashed" reason.
    KeepScreenOn(state.running || update is UpdateState.Checking || update is UpdateState.Downloading)

    // ---- Permissions -------------------------------------------------------------------------------
    var sensors by remember { mutableStateOf(context.holds(Manifest.permission.BODY_SENSORS)) }
    var background by remember { mutableStateOf(hasBackgroundSensors(context)) }
    var skipped by rememberSaveable { mutableStateOf(false) }
    val backgroundLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { background = it }
    val sensorLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        sensors = granted
        // Refused twice, the system stops showing the question; don't hold the app hostage to it.
        if (!granted) skipped = true
        // Android 13+ wants background access asked for separately, and only once this one is held.
        if (granted && !hasBackgroundSensors(context)) backgroundLauncher.launch(BACKGROUND_SENSORS)
    }
    // An update downloads behind a notification, which needs its own grant on Android 13+. Asked for
    // when it starts to matter rather than at launch alongside the sensor question.
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    // ---- Time ------------------------------------------------------------------------------------------
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            // On the second, so the stopwatch doesn't skip one now and then.
            delay(1_000 - now % 1_000)
        }
    }

    // ---- Pages -----------------------------------------------------------------------------------------
    val stack = rememberPageStack()
    val root = rootOf(state, askPermission = !sensors && !skipped)
    var pauseHeldAt by remember { mutableLongStateOf(0L) }
    val today = LocalDate.now().toEpochDay()
    val pages = remember(library, today) { library.homePages(today) }
    val flick = remember { FlickState(scope, reduceMotion, onTurn = viewModel::tick) }
    LaunchedEffect(pages) {
        flick.count = pages.size
        if (flick.target > pages.lastIndex) flick.turnTo(pages.lastIndex)
    }
    var effort by remember { mutableIntStateOf(WearSessionState.DEFAULT_EFFORT) }
    LaunchedEffect(state.rating) { if (state.rating != null) effort = state.lastEffort }

    // The workout moved on underneath (the phone ended a set, or the workout itself): what was open on
    // top belongs to a moment that has passed.
    LaunchedEffect(root) {
        if (root == Root.PAUSED && pauseHeldAt == 0L) pauseHeldAt = now else if (root != Root.PAUSED) pauseHeldAt = 0L
        stack.closeAll()
        if (root == Root.HOME) flick.reset()
    }

    val next: Page? = when {
        stack.current != null -> null
        root == Root.HOME -> Page.SETTINGS
        root == Root.WORK || root == Root.REST -> Page.CONTROLS
        else -> null
    }

    // Until it has been swiped once, the page on the right leans in now and then to show it's there.
    val hints = remember { context.getSharedPreferences("hints", Context.MODE_PRIVATE) }
    var swiped by remember { mutableStateOf(hints.getBoolean("swiped", false)) }
    LaunchedEffect(root) {
        if (!swiped && (root == Root.REST || root == Root.HOME)) {
            delay(1_400)
            if (!swiped && stack.current == null) stack.peek(if (root == Root.HOME) Page.SETTINGS else Page.CONTROLS)
        }
    }

    fun close() { stack.back() }
    fun leave() { (context as? Activity)?.moveTaskToBack(true) }

    // Back means one page back. On the workout itself it does nothing: a brushed edge must not drop you
    // out of a set.
    BackHandler(enabled = stack.pages.isNotEmpty() || state.running || root == Root.DONE) {
        when {
            stack.current != null -> close()
            root == Root.EFFORT -> viewModel.skipRating()
            root == Root.DONE -> viewModel.closeSummary()
        }
    }

    // ---- The bezel --------------------------------------------------------------------------------------
    val settingsScroll = rememberScrollState()
    val exercisesScroll = rememberScrollState()
    val skipScroll = rememberScrollState()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    var turned by remember { mutableFloatStateOf(0f) }
    val click = remember(context) { ViewConfiguration.get(context).scaledVerticalScrollFactor }
    val smoothStep = remember(context) { 36f * context.resources.displayMetrics.density }
    fun changeEffort(to: Int) {
        val v = to.coerceIn(1, 10)
        if (v != effort) { effort = v; viewModel.tick() }
    }
    fun turn(pixels: Float) {
        val scroll = when (stack.current) { Page.SETTINGS -> settingsScroll; Page.EXERCISES -> exercisesScroll; Page.SKIP -> skipScroll; else -> null }
        if (scroll != null) { scope.launch { scroll.scrollTo((scroll.value + pixels).toInt()) }; return }
        if (stack.current != null) return
        // A bezel with clicks sends each one whole, and one click is one rep. A smooth crown sends a
        // stream of small amounts instead, which add up to a step.
        val steps = if (abs(pixels) >= click * 0.5f) {
            turned = 0f
            (pixels / click).roundToInt().let { if (it == 0) sign(pixels).toInt() else it }
        } else {
            turned += pixels
            (turned / smoothStep).toInt().also { turned -= it * smoothStep }
        }
        if (steps == 0) return
        when (root) {
            Root.HOME -> flick.turnBy(steps)
            Root.WORK -> if (!state.isHold && state.currentExercise != null) viewModel.adjustReps(steps)
            Root.EFFORT -> changeEffort(effort + steps)
            else -> Unit
        }
    }

    fun begin(page: WatchHomePage) = when (page) {
        is WatchHomePage.Workout -> viewModel.start(page.workout.plan.copy(name = page.workout.name, sourceWorkoutId = page.workout.id))
        else -> viewModel.start()
    }
    val alone = state.linkKnown && !state.phoneLinked

    Face {
        Box(
            Modifier.fillMaxSize()
                .onRotaryScrollEvent { turn(it.verticalScrollPixels); true }
                .focusRequester(focus)
                .focusable(),
        ) {
            val shown = stack.current
            val accent = accentOf(root, shown)
            RingLayer(ringOf(root, state, effort, pages.size, flick), accent)
            Box(Modifier.fillMaxSize().clip(LensShape)) {
                LensGround(accent)
                PageLayers(
                    stack, next,
                    onSwiped = { if (!swiped) { swiped = true; hints.edit().putBoolean("swiped", true).apply() } },
                    onBackAtRoot = { if (root == Root.HOME || root == Root.PERMISSION) leave() },
                    root = {
                        AnimatedContent(
                            targetState = root to state,
                            contentKey = { it.first },
                            transitionSpec = {
                                (fadeIn(tween(220, easing = EaseOut)) + scaleIn(tween(260, easing = EaseOut), initialScale = 0.95f)) togetherWith
                                    (fadeOut(tween(150)) + scaleOut(tween(160), targetScale = 1.04f)) using null
                            },
                            label = "root",
                        ) { (kind, s) ->
                            Box(Modifier.fillMaxSize()) {
                                when (kind) {
                                    Root.PERMISSION -> PermissionScreen { sensorLauncher.launch(Manifest.permission.BODY_SENSORS) }
                                    Root.HOME -> HomeScreen(pages, flick, clockText(now), alone) { page ->
                                        when {
                                            page is WatchHomePage.Done -> flick.turnTo(1)
                                            alone -> stack.open(Page.ALONE)
                                            else -> begin(page)
                                        }
                                    }
                                    Root.WORK -> WorkScreen(s, now, viewModel::adjustReps, viewModel::toggleSegment)
                                    Root.EFFORT -> EffortScreen(effort, s.plan.slot(s.rating?.slotId)?.measure == ExerciseMeasure.SECONDS, now - s.segmentStartMs, ::changeEffort) { viewModel.rate(effort) }
                                    Root.REST -> RestScreen(s, now, { stack.open(Page.EXERCISES) }, viewModel::toggleSegment, viewModel::stop)
                                    Root.COUNT -> CountScreen(s.countdownSeconds ?: 1, viewModel::toggleSegment)
                                    Root.PAUSED -> PausedScreen(
                                        (if (pauseHeldAt > 0) pauseHeldAt else now) - s.startMs, !s.plan.isEmpty,
                                        { stack.open(Page.EXERCISES) }, { stack.open(Page.FINISH) }, viewModel::resume,
                                    )
                                    Root.DONE -> s.finished?.let { DoneScreen(it, viewModel::closeSummary) }
                                }
                            }
                        }
                    },
                ) { page ->
                    when (page) {
                        Page.SETTINGS -> SettingsScreen(
                            state, update, settingsScroll, backgroundMissing = sensors && !background,
                            onReconnect = viewModel::reconnect,
                            onAllowAlways = { backgroundLauncher.launch(BACKGROUND_SENSORS) },
                            onCheckUpdate = {
                                if (!hasNotifications(context)) notificationLauncher.launch(POST_NOTIFICATIONS)
                                viewModel.checkForUpdate()
                            },
                            onInstallUpdate = viewModel::installUpdate,
                            onDismissUpdate = viewModel::dismissUpdate,
                        )
                        Page.ALONE -> AloneScreen { begin(pages.getOrNull(flick.target) ?: pages.last()) }
                        Page.CONTROLS -> ControlsScreen(
                            hasPlan = !state.plan.isEmpty,
                            onPause = viewModel::pause,
                            onExercises = { stack.open(Page.EXERCISES) },
                            onSkip = { stack.open(Page.SKIP) },
                            onFinish = {
                                // Everything done, nothing to ask about.
                                if (!state.plan.isEmpty && state.setsDone >= state.setsPlanned) viewModel.stop() else stack.open(Page.FINISH)
                            },
                        )
                        Page.EXERCISES -> ExercisesScreen(state, exercisesScroll) { slot ->
                            if (state.isPaused) viewModel.resume()
                            // The one you're on, mid-set: that's just "back to my set".
                            if (!(state.isWorking && slot == state.currentSlotId)) viewModel.pick(slot)
                            stack.closeAll()
                        }
                        Page.SKIP -> SkipScreen(
                            state.focusExercise?.name.orEmpty(), skipScroll,
                            onSkip = { viewModel.skip(); stack.closeAll() },
                            onLater = { viewModel.later(); stack.closeAll() },
                            onRemove = { viewModel.remove(); stack.closeAll() },
                        )
                        Page.FINISH -> FinishScreen(state, viewModel::stop)
                    }
                }
            }
            LensRim(accent)
            // Where you are between this page and the one to its right.
            val dots by animateFloatAsState(if (next != null && root != Root.HOME || root == Root.HOME && shown == null) 1f else 0f, tween(200), label = "dots")
            Canvas(Modifier.align(Alignment.TopCenter).offset(y = 28.dp).size(16.dp, 5.dp).alpha(dots)) {
                drawCircle(Color.White, 2.4.dp.toPx(), center.copy(x = 3.dp.toPx()))
                drawCircle(Color.White.copy(alpha = 0.35f), 2.4.dp.toPx(), center.copy(x = 13.dp.toPx()))
            }
            when {
                shown == Page.CONTROLS || shown == Page.FINISH || shown == Page.ALONE -> Crown(Glyph.CLOSE, "Close", ::close)
                shown != null -> Crown(Glyph.BACK, "Back", ::close)
                root == Root.EFFORT -> Crown(Glyph.CLOSE, "Skip rating", viewModel::skipRating)
                root == Root.PERMISSION -> Crown(Glyph.CLOSE, "Not now") { skipped = true }
            }
        }
    }
}

private val CLOCK = DateTimeFormatter.ofPattern("H:mm")
private fun clockText(@Suppress("UNUSED_PARAMETER") now: Long): String = LocalTime.now().format(CLOCK)

private fun ringOf(root: Root, s: WearSessionState, effort: Int, pages: Int, flick: FlickState): Ring = when (root) {
    Root.HOME -> Ring.Marks(pages) { flick.at.value }
    Root.EFFORT -> Ring.Dial(effort)
    Root.DONE -> Ring.Bar(1f)
    Root.COUNT -> Ring.Bar(1f - (s.countdownSeconds ?: 0) / 4f)
    Root.WORK -> {
        val e = s.currentExercise
        if (e != null && s.isHold) Ring.Bar(s.currentReps / s.targetFor(e, s.setIndex).coerceAtLeast(1).toFloat()) else Ring.Bar(progress(s))
    }
    Root.PERMISSION -> Ring.Bar(0f)
    else -> Ring.Bar(progress(s))
}

private fun progress(s: WearSessionState): Float = if (s.setsPlanned == 0) 0f else s.setsDone / s.setsPlanned.toFloat()
