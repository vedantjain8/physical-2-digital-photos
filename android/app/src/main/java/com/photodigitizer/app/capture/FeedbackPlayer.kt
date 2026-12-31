package com.photodigitizer.app.capture

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Distinct acoustic and haptic cues so the user never has to touch or look at the phone.
 */
class FeedbackPlayer(context: Context) {

    private val toneGenerator: ToneGenerator? = try {
        ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
    } catch (_: RuntimeException) {
        null
    }

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val mgr = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        mgr?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    fun onCaptured(sound: Boolean, vibrate: Boolean) {
        if (sound) toneGenerator?.startTone(ToneGenerator.TONE_PROP_ACK, 160)
        if (vibrate) vibratePulse(80L)
    }

    fun onCalibrationStep(sound: Boolean, vibrate: Boolean) {
        if (sound) toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
        if (vibrate) vibratePulse(50L)
    }

    fun onStuckWarning(sound: Boolean, vibrate: Boolean) {
        if (sound) toneGenerator?.startTone(ToneGenerator.TONE_SUP_ERROR, 300)
        if (vibrate) vibratePulse(150L)
    }

    fun onDuplicateWarning(sound: Boolean, vibrate: Boolean) {
        if (sound) toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP2, 350)
        if (vibrate) vibrateDouble()
    }

    fun onError(sound: Boolean, vibrate: Boolean) {
        if (sound) toneGenerator?.startTone(ToneGenerator.TONE_CDMA_SOFT_ERROR_LITE, 350)
        if (vibrate) vibrateDouble()
    }

    private fun vibratePulse(ms: Long) {
        vibrator?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun vibrateDouble() {
        vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 80, 70, 80), -1))
    }

    fun release() {
        toneGenerator?.release()
    }
}
