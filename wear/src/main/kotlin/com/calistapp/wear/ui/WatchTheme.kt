package com.calistapp.wear.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.calistapp.wear.R

/*
 * The phone's onyx-and-orange language on a round face. Colours are the phone's own tokens (`Color.kt`);
 * the ground is true black, which costs an OLED watch nothing and hides the edge of the screen.
 */
internal val FlameHot = Color(0xFFFF6A1A)
internal val FlameGlow = Color(0xFFFF8A3D)
internal val Chalk = Color(0xFFF4F4F5)
/** Secondary text: a step lighter than the phone's Ash, for a small screen at arm's length. */
internal val Ash = Color(0xFFA6A6AC)
internal val Sky = Color(0xFF57B7E6)
internal val Coral = Color(0xFFFF6B6B)
internal val Amber = Color(0xFFF5C242)
internal val Steel = Color(0xFF8E8E94)
/** Text on the orange button. */
internal val Ember = Color(0xFF1A0B03)
/** The glass with no light in it. */
internal val LensDark = Color(0xFF0D0A09)

@OptIn(ExperimentalTextApi::class)
private fun grotesk(weight: Int) = Font(R.font.space_grotesk, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)))

@OptIn(ExperimentalTextApi::class)
private fun archivo(weight: Int) = Font(R.font.archivo, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)))

/** Space Grotesk — names and numerals. */
internal val Display = FontFamily(grotesk(500), grotesk(700))
/** Archivo — everything read rather than glanced at. */
internal val Body = FontFamily(archivo(500), archivo(600), archivo(700))

internal fun display(size: Float, color: Color = Chalk, tracking: Float = -0.02f) = TextStyle(
    fontFamily = Display, fontWeight = FontWeight.Bold, fontSize = size.sp, lineHeight = (size * 1.08f).sp,
    letterSpacing = (size * tracking).sp, color = color, textAlign = TextAlign.Center, fontFeatureSettings = "tnum",
)

internal fun label(size: Float = 12.5f, color: Color = Ash, weight: FontWeight = FontWeight.Medium) = TextStyle(
    fontFamily = Body, fontWeight = weight, fontSize = size.sp, lineHeight = (size * 1.25f).sp, color = color, textAlign = TextAlign.Center,
)

/** Every layout here is drawn on a face this wide; the real screen scales it. */
internal const val FACE = 225f

/**
 * The watch face as a fixed 225 dp canvas, scaled to whatever this watch really is (roughly 190 to 240 dp
 * across). One set of positions then fits every size, and nothing drifts away from the curve of the glass.
 * Larger system text is honoured up to a point: past it, words would leave the circle.
 */
@Composable
internal fun Face(content: @Composable BoxScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        val scale = minOf(constraints.maxWidth, constraints.maxHeight) / FACE
        val density = Density(scale, LocalDensity.current.fontScale.coerceIn(0.9f, 1.12f))
        CompositionLocalProvider(LocalDensity provides density) {
            Box(Modifier.size(FACE.dp), content = content)
        }
    }
}
