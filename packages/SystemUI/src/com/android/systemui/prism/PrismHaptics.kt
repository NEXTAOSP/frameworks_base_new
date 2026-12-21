// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.os.VibrationEffect
import android.util.Log
import com.android.systemui.statusbar.VibratorHelper

/**
 * Compiles the staged `haptics.json` interaction steps into a [VibrationEffect] composition.
 *
 * Every call site keeps its native behaviour: a `null` result means "no pack declares this
 * interaction, or the motor cannot render it", and the caller falls through to AOSP/MSDL as it
 * always did. Primitive support is probed per interaction, so a device that cannot render e.g.
 * `SPIN` degrades to the native haptic instead of playing a partial, wrong-feeling effect.
 */
object PrismHaptics {
    private const val TAG = "PrismHaptics"

    /** Event keys used by SystemUI; packs may declare any subset. */
    const val SLIDER = "slider"
    const val QS_TILE = "qs_tile"
    const val BACK_GESTURE = "back_gesture"
    const val UDFPS_SUCCESS = "udfps_success"
    const val UDFPS_ERROR = "udfps_error"

    fun composition(
        key: String,
        vibratorHelper: VibratorHelper,
        scaleMultiplier: Float = 1f,
    ): VibrationEffect? {
        if (!PrismSystemTheme.isActive()) return null
        val steps = PrismSystemTheme.haptics()?.interactions?.get(key) ?: return null
        if (steps.isEmpty()) return null
        val primitives = steps.map { it.primitive }.distinct().toIntArray()
        val supported =
            runCatching { vibratorHelper.areAllPrimitivesSupported(*primitives) }
                .onFailure { Log.w(TAG, "Primitive support probe failed", it) }
                .getOrDefault(false)
        if (!supported) return null
        return runCatching {
                val builder = VibrationEffect.startComposition()
                steps.forEach { step ->
                    val scale = (step.scale * scaleMultiplier).coerceIn(0f, 1f)
                    builder.addPrimitive(step.primitive, scale, step.delayMs)
                }
                builder.compose()
            }
            .onFailure { Log.w(TAG, "Unable to build $key composition", it) }
            .getOrNull()
    }
}
