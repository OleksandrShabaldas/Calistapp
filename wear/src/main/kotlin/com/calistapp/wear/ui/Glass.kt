package com.calistapp.wear.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.Text
import kotlin.math.abs

/*
 * The Glass look: the phone dashboard's gauge, grown to fill the watch. A progress ring at the edge, a
 * dark lens sitting in its light, and one pool of orange at the bottom of the lens, which is always the
 * next step. Everything is drawn (gradients and layered strokes, no blur), so it costs the same on
 * every watch.
 */

internal val EaseOut = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)

/** False for a page that's on its way out: it's still visible, but presses go to where you're heading. */
internal val LocalLive = compositionLocalOf { true }

private const val RING_R = 103f
private const val RING_W = 10f
internal const val LENS_R = 88f

/** The lens as a clip: pages slide and are cut by the glass, not by the edge of the screen. */
internal val LensShape = GenericShape { size, _ ->
    val r = size.width / FACE * LENS_R
    addOval(Rect(Offset(size.width / 2, size.height / 2), r))
}

// ---- The ring ----------------------------------------------------------------------------------------

/** What the ring is saying. */
internal sealed interface Ring {
    /** How far along: the workout, a hold, the countdown. */
    data class Bar(val fraction: Float) : Ring
    /** One mark per page of the home screen; [at] moves between them with the finger. */
    data class Marks(val count: Int, val at: () -> Float) : Ring
    /** Effort, 1 to 10. */
    data class Dial(val value: Int) : Ring
}

@Composable
internal fun RingLayer(ring: Ring, accent: Color, modifier: Modifier = Modifier) {
    val tint by animateColorAsState(accent, tween(450), label = "ring")
    val fill by animateFloatAsState((ring as? Ring.Bar)?.fraction?.coerceIn(0f, 1f) ?: 0f, tween(500, easing = EaseOut), label = "fill")
    Canvas(modifier.fillMaxSize()) {
        when (ring) {
            is Ring.Bar -> {
                arc(Color.White.copy(alpha = 0.1f), 0f, 360f)
                if (fill > 0.004f) glowArc(tint, 0f, 360f * fill)
            }
            is Ring.Marks -> {
                val n = ring.count
                val step = 360f / n
                val gap = minOf(3.6f, step * 0.18f)
                for (i in 0 until n) {
                    // A single page needs no place marker.
                    val lit = if (n < 2) 0f else (1f - abs(i - ring.at())).coerceAtLeast(0f)
                    val from = i * step + gap
                    val sweep = step - gap * 2
                    arc(Color.White.copy(alpha = 0.1f), from, sweep)
                    if (lit > 0.02f) glowArc(tint, from, sweep, lit)
                }
            }
            is Ring.Dial -> {
                val color = when { ring.value >= 9 -> Coral; ring.value >= 6 -> FlameHot; else -> Amber }
                val open = 22f
                val step = (360f - open * 2) / 10
                for (i in 0 until 10) {
                    val from = open + i * step + 3.4f
                    if (i < ring.value) glowArc(color, from, step - 6.8f) else arc(Color.White.copy(alpha = 0.12f), from, step - 6.8f)
                }
            }
        }
    }
}

/** Angles are clock-style: 0 is 12 o'clock, clockwise. */
private fun DrawScope.arc(color: Color, from: Float, sweep: Float, width: Float = RING_W) {
    val r = RING_R.dp.toPx()
    drawArc(color, from - 90f, sweep, false, center - Offset(r, r), Size(r * 2, r * 2), style = Stroke(width.dp.toPx(), cap = StrokeCap.Round))
}

/** The lit part of the ring glows in the ring's own shape. */
private fun DrawScope.glowArc(color: Color, from: Float, sweep: Float, strength: Float = 1f) {
    for (i in 4 downTo 1) arc(color.copy(alpha = 0.10f * strength), from, sweep, RING_W + 2.6f * i)
    arc(color.copy(alpha = strength), from, sweep)
}

// ---- The lens ----------------------------------------------------------------------------------------

/** The glass behind the pages: a cool haze where the light falls, the accent pooling low and at the edge. */
@Composable
internal fun LensGround(accent: Color) {
    val tint by animateColorAsState(accent, tween(450), label = "lens")
    Canvas(Modifier.fillMaxSize()) {
        val r = LENS_R.dp.toPx()
        drawCircle(LensDark, r)
        drawCircle(
            Brush.radialGradient(listOf(Color.White.copy(alpha = 0.21f), Color.Transparent), center + Offset(-r * 0.36f, -r * 0.68f), r * 1.15f),
            r,
        )
        drawCircle(Brush.radialGradient(listOf(tint.copy(alpha = 0.32f), Color.Transparent), center + Offset(r * 0.42f, r * 0.9f), r * 1.05f), r)
        drawCircle(Brush.radialGradient(0.76f to Color.Transparent, 1f to tint.copy(alpha = 0.24f), center = center, radius = r), r)
    }
}

/** What lies on top of the glass: the lit rim and the streak of light. Drawn over the pages, touches nothing. */
@Composable
internal fun LensRim(accent: Color) {
    val tint by animateColorAsState(accent, tween(450), label = "rim")
    Canvas(Modifier.fillMaxSize()) {
        val r = LENS_R.dp.toPx()
        drawCircle(
            Brush.linearGradient(
                0f to Color.White.copy(alpha = 0.9f), 0.45f to Color.White.copy(alpha = 0.1f), 1f to tint,
                start = center - Offset(r, r), end = center + Offset(r, r),
            ),
            radius = r - 0.9.dp.toPx(), style = Stroke(1.8.dp.toPx()),
        )
        val s = 80.dp.toPx()
        drawArc(
            Color.White.copy(alpha = 0.5f), 200f, 22f, false, center - Offset(s, s), Size(s * 2, s * 2),
            style = Stroke(3.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}

// ---- Things to press ----------------------------------------------------------------------------------

/** A press that answers at once: the element gives under the finger. Dead on a page that's leaving. */
internal fun Modifier.pressable(description: String, scaleTo: Float = 0.94f, onClick: () -> Unit): Modifier = composed {
    val live = LocalLive.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val s by animateFloatAsState(if (pressed) scaleTo else 1f, spring(dampingRatio = 0.8f, stiffness = 1400f), label = "press")
    graphicsLayer { scaleX = s; scaleY = s }
        .clickable(interaction, indication = null, enabled = live, role = Role.Button, onClick = onClick)
        .semantics { contentDescription = description }
}

/** Centre a [size] box on a point of the 225 dp face. */
internal fun Modifier.centredAt(x: Float, y: Float, size: Float): Modifier =
    absoluteOffset((x - size / 2).dp, (y - size / 2).dp).size(size.dp)

/** A glass bead. 44 dp to see, 50 dp to hit. */
@Composable
internal fun Bead(x: Float, y: Float, description: String, onClick: () -> Unit, content: @Composable BoxScope.() -> Unit) {
    Box(Modifier.centredAt(x, y, 50f).pressable(description, onClick = onClick), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(44.dp).drawBehind {
                val r = size.minDimension / 2
                drawCircle(Color.Black.copy(alpha = 0.35f), r + 1.5.dp.toPx(), center + Offset(0f, 2.dp.toPx()))
                drawCircle(Color(0xFF1E1C1D), r)
                drawCircle(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.3f), Color.White.copy(alpha = 0.06f)), Offset(r * 0.64f, r * 0.4f), r * 1.5f), r)
                drawCircle(Color.White.copy(alpha = 0.2f), r - 0.5.dp.toPx(), style = Stroke(1.dp.toPx()))
            },
            contentAlignment = Alignment.Center,
            content = content,
        )
    }
}

/** The pool's shape: a shallow meniscus on top, the lens itself below. */
private val PoolShape = GenericShape { size, _ ->
    val k = size.width / 176f
    val rim = 9f * k
    moveTo(0f, rim)
    quadraticTo(size.width / 2, -rim * 0.9f, size.width, rim)
    lineTo(size.width, size.height)
    lineTo(0f, size.height)
    close()
}

/**
 * The one button that is always the next step: Done, Save, Start, Resume. A pool of light at the bottom of
 * the lens, wide enough to hit without looking. [calm] when what it offers isn't what you came for.
 */
@Composable
internal fun BoxScope.Pool(text: String, calm: Boolean = false, onClick: () -> Unit) {
    val live = LocalLive.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val lift by animateFloatAsState(if (pressed) 1f else 0f, tween(130, easing = EaseOut), label = "pool")
    Box(
        Modifier
            .align(Alignment.TopCenter)
            .offset(y = 152.dp)
            .width(176.dp)
            .height(50.dp)
            // Light spilling up the glass, in the pool's own shape.
            .drawBehind {
                if (!calm) {
                    for (i in 5 downTo 1) translate(top = -i * 1.7.dp.toPx()) {
                        drawPath(poolPath(size), FlameHot.copy(alpha = 0.075f))
                    }
                }
            }
            .graphicsLayer { translationY = lift * 1.5.dp.toPx() }
            .clip(PoolShape)
            .drawBehind {
                if (calm) {
                    drawRect(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.17f), Color.White.copy(alpha = 0.09f))))
                } else {
                    drawRect(
                        Brush.radialGradient(
                            0f to Color(0xFFFF9A52), 0.55f to FlameHot, 1f to Color(0xFFE85A10),
                            center = Offset(size.width / 2, size.height * 1.3f), radius = size.width * 0.75f,
                        ),
                    )
                    if (lift > 0f) drawRect(Color.White.copy(alpha = 0.14f * lift))
                }
                drawPath(meniscus(size), Color.White.copy(alpha = if (calm) 0.3f else 0.55f), style = Stroke(1.6.dp.toPx()))
            }
            .clickable(interaction, indication = null, enabled = live, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.TopCenter,
    ) {
        Text(text, style = display(19f, if (calm) Chalk else Ember, tracking = -0.01f), maxLines = 1, modifier = Modifier.padding(top = 13.dp))
    }
}

private fun poolPath(size: Size) = Path().apply {
    val rim = 9f * size.width / 176f
    moveTo(0f, rim); quadraticTo(size.width / 2, -rim * 0.9f, size.width, rim); lineTo(size.width, size.height); lineTo(0f, size.height); close()
}

private fun meniscus(size: Size) = Path().apply {
    val rim = 9f * size.width / 176f
    moveTo(0f, rim); quadraticTo(size.width / 2, -rim * 0.9f, size.width, rim)
}

/** The small bead on the ring that closes a page (or skips the question). */
@Composable
internal fun BoxScope.Crown(glyph: Glyph, description: String, onClick: () -> Unit) {
    Box(
        Modifier.align(Alignment.TopCenter).offset(y = (-2).dp).size(56.dp, 40.dp).pressable(description, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(32.dp, 24.dp).drawBehind {
                val pad = 4.dp.toPx()
                val rr = androidx.compose.ui.geometry.CornerRadius(size.height)
                drawRoundRect(Color.Black, Offset(-pad, -pad), Size(size.width + pad * 2, size.height + pad * 2), rr)
                drawRoundRect(Brush.verticalGradient(listOf(Color(0xFF4A4A50), Color(0xFF26262A))), cornerRadius = rr)
                drawRoundRect(Color.White.copy(alpha = 0.26f), cornerRadius = rr, style = Stroke(1.dp.toPx()))
            },
            contentAlignment = Alignment.Center,
        ) { GlyphIcon(glyph, 15f) }
    }
}

// ---- Glyphs --------------------------------------------------------------------------------------------

internal enum class Glyph { MINUS, PLUS, PAUSE, LIST, SKIP, STOP, CLOSE, BACK, CHECK, CHEVRON }

/** Line glyphs on a 24 grid, drawn rather than bundled: ten shapes don't need an icon library. */
@Composable
internal fun GlyphIcon(glyph: Glyph, size: Float = 19f, color: Color = Color.White) {
    Canvas(Modifier.size(size.dp)) {
        val u = this.size.minDimension / 24f
        val p = Path()
        fun line(vararg xy: Float) { p.moveTo(xy[0] * u, xy[1] * u); for (i in 2 until xy.size step 2) p.lineTo(xy[i] * u, xy[i + 1] * u) }
        var weight = 2.7f
        when (glyph) {
            Glyph.MINUS -> line(5f, 12f, 19f, 12f)
            Glyph.PLUS -> { line(5f, 12f, 19f, 12f); line(12f, 5f, 12f, 19f) }
            Glyph.PAUSE -> { line(8f, 5f, 8f, 19f); line(16f, 5f, 16f, 19f); weight = 4f }
            Glyph.LIST -> { line(4f, 6f, 20f, 6f); line(4f, 12f, 20f, 12f); line(4f, 18f, 14f, 18f) }
            Glyph.SKIP -> { line(5f, 5f, 14f, 12f, 5f, 19f, 5f, 5f); line(19f, 5f, 19f, 19f) }
            Glyph.STOP -> line(6f, 6f, 18f, 6f, 18f, 18f, 6f, 18f, 6f, 6f)
            Glyph.CLOSE -> { line(6f, 6f, 18f, 18f); line(18f, 6f, 6f, 18f) }
            Glyph.BACK -> line(14.5f, 5.5f, 8f, 12f, 14.5f, 18.5f)
            Glyph.CHECK -> line(4f, 12.5f, 9.5f, 18f, 20f, 6.5f)
            Glyph.CHEVRON -> line(9f, 5.5f, 15.5f, 12f, 9f, 18.5f)
        }
        drawPath(p, color, style = Stroke(weight * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
internal fun HeartGlyph(size: Float = 12f, color: Color = Coral) {
    Canvas(Modifier.size(size.dp)) {
        val u = this.size.minDimension / 24f
        drawPath(
            Path().apply {
                moveTo(12f * u, 21f * u)
                cubicTo(4f * u, 15f * u, 1.6f * u, 11.4f * u, 1.6f * u, 7.9f * u)
                cubicTo(1.6f * u, 2.2f * u, 9.2f * u, 0.6f * u, 12f * u, 5.4f * u)
                cubicTo(14.8f * u, 0.6f * u, 22.4f * u, 2.2f * u, 22.4f * u, 7.9f * u)
                cubicTo(22.4f * u, 11.4f * u, 20f * u, 15f * u, 12f * u, 21f * u)
                close()
            },
            color,
        )
    }
}

/** The dashboard's raised glass check. Draws itself on, once. */
@Composable
internal fun GlassCheck(width: Float, modifier: Modifier = Modifier, animate: Boolean = true) {
    val drawn = remember { Animatable(if (animate) 0f else 1f) }
    LaunchedEffect(Unit) { drawn.animateTo(1f, tween(520, delayMillis = 120, easing = EaseOut)) }
    Canvas(modifier.size(width.dp, (width * 66f / 90f).dp).clip(androidx.compose.ui.graphics.RectangleShape)) {
        val u = size.width / 90f
        val full = Path().apply { moveTo(15f * u, 35f * u); lineTo(35f * u, 53f * u); lineTo(75f * u, 13f * u) }
        val check = Path()
        androidx.compose.ui.graphics.PathMeasure().apply { setPath(full, false) }.let { it.getSegment(0f, it.length * drawn.value, check, true) }
        if (drawn.value <= 0f) return@Canvas
        fun stroke(w: Float) = Stroke(w * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawPath(check, Brush.linearGradient(listOf(Color.White, FlameGlow), Offset.Zero, Offset(size.width, size.height)), style = stroke(20f))
        drawPath(check, Brush.linearGradient(listOf(Color(0xFFE9C2AE), Color(0xFFA4553A), Color(0xFFE8601C)), Offset.Zero, Offset(size.width, size.height)), style = stroke(17.4f))
        translate(-2f * u, -4f * u) { drawPath(check, Color.White.copy(alpha = 0.6f), style = stroke(2.6f)) }
    }
}
