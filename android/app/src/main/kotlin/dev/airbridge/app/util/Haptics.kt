package dev.airbridge.app.util

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/** Crash-safe tactile feedback helpers honoring device vibrator availability. */
object Haptics {
    fun tick(context: Context) {
        vibrate(context) {
            if (Build.VERSION.SDK_INT >= 29) {
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
            } else {
                VibrationEffect.createOneShot(15L, 100)
            }
        }
    }

    fun confirm(context: Context) {
        vibrate(context) {
            if (Build.VERSION.SDK_INT >= 29) {
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
            } else {
                VibrationEffect.createOneShot(25L, 160)
            }
        }
    }

    fun success(context: Context) {
        vibrate(context) {
            if (Build.VERSION.SDK_INT >= 29) {
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK)
            } else {
                VibrationEffect.createWaveform(longArrayOf(0L, 20L, 45L, 28L), intArrayOf(0, 180, 0, 220), -1)
            }
        }
    }

    fun error(context: Context) {
        vibrate(context) {
            if (Build.VERSION.SDK_INT >= 29) {
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
            } else {
                VibrationEffect.createWaveform(longArrayOf(0L, 35L, 50L, 35L), intArrayOf(0, 220, 0, 220), -1)
            }
        }
    }

    private fun vibrate(context: Context, effectProvider: () -> VibrationEffect) {
        runCatching {
            val vibrator = vibrator(context) ?: return@runCatching
            if (!vibrator.hasVibrator()) return@runCatching
            vibrator.vibrate(effectProvider())
        }
    }

    private fun vibrator(context: Context): Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }
}
