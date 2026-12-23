package com.calistapp.wear.session

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * The watch's vibrations. Few and distinct, so each can be told apart without looking: a tick for "got
 * it", one firm buzz for "go", two for "you've reached the hold's target", a longer pattern at the end.
 * Fired from the session rather than from the screen, so they come with the display off too.
 */
class WatchHaptics(context: Context) {
    private val vibrator: Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }

    fun tick() = play(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
    fun go() = play(VibrationEffect.createOneShot(140, VibrationEffect.DEFAULT_AMPLITUDE))
    fun target() = play(VibrationEffect.createWaveform(longArrayOf(0, 120, 90, 120), -1))
    fun done() = play(VibrationEffect.createWaveform(longArrayOf(0, 60, 80, 60, 80, 240), -1))

    /** A buzz is never worth a crash: some watches refuse while in a do-not-disturb or theatre mode. */
    private fun play(effect: VibrationEffect) {
        runCatching { vibrator?.vibrate(effect) }
    }
}
