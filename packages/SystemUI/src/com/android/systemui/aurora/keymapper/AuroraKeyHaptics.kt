/*
 * Copyright (C) 2026 The AuroraAOSP Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.aurora.keymapper

import android.content.Context
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import kotlin.math.roundToInt
import org.json.JSONObject

/**
 * Multi-stage linear-motor haptics engine for Aurora KeyMapper.
 *
 * Uses hardware composition primitives (`PRIMITIVE_CLICK`, `PRIMITIVE_THUD`, `PRIMITIVE_TICK`,
 * `PRIMITIVE_LOW_TICK`) with automatic graceful fallback when a device motor lacks a primitive.
 */
class AuroraKeyHaptics(context: Context) {
    private val vibrator: Vibrator? =
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            ?: context.getSystemService(Vibrator::class.java)

    private val attrs = VibrationAttributes.Builder()
        .setUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK)
        .build()

    fun playPhase(
        config: AuroraKeyHapticConfig,
        phase: String,
        overrideJson: String? = null,
    ) {
        if (!config.enabled && overrideJson.isNullOrEmpty()) return
        val baseStage = when (phase) {
            "down" -> config.down
            "up" -> config.up
            "trigger", "repeat" -> config.trigger
            else -> return
        }
        val effective = applyOverride(baseStage, phase, overrideJson)
        if (!effective.enabled || effective.waveform == "none" || effective.intensity <= 0.01f) {
            return
        }
        playWaveform(effective.waveform, effective.intensity)
    }

    fun playWaveform(waveform: String, intensity: Float) {
        val vib = vibrator ?: return
        if (!vib.hasVibrator()) return
        val scale = intensity.coerceIn(0.05f, 1f)
        val effect = buildEffect(vib, waveform, scale) ?: return
        runCatching { vib.vibrate(effect, attrs) }
            .onFailure { Log.w(TAG, "Haptic playback failed for $waveform", it) }
    }

    private fun applyOverride(
        base: AuroraKeyHapticStage,
        phase: String,
        overrideJson: String?,
    ): AuroraKeyHapticStage {
        if (overrideJson.isNullOrEmpty()) return base
        return runCatching {
            val ov = JSONObject(overrideJson)
            val stageObj = ov.optJSONObject(phase)
            if (stageObj != null) {
                AuroraKeyFeedbackConfig.parseStage(stageObj, base)
            } else if (phase == "trigger" && ov.has("waveform")) {
                AuroraKeyFeedbackConfig.parseStage(ov, base)
            } else {
                base
            }
        }.getOrDefault(base)
    }

    private fun buildEffect(vib: Vibrator, waveform: String, scale: Float): VibrationEffect? {
        return when (waveform) {
            "click" -> composeOrFallback(
                vib,
                intArrayOf(VibrationEffect.Composition.PRIMITIVE_CLICK),
                floatArrayOf(scale),
                intArrayOf(0),
                fallbackMs = 14L,
                scale = scale,
            )
            "heavy_click" -> composeOrFallback(
                vib,
                intArrayOf(VibrationEffect.Composition.PRIMITIVE_THUD),
                floatArrayOf(scale),
                intArrayOf(0),
                fallbackMs = 28L,
                scale = scale,
            )
            "double_tick" -> composeOrFallback(
                vib,
                intArrayOf(
                    VibrationEffect.Composition.PRIMITIVE_CLICK,
                    VibrationEffect.Composition.PRIMITIVE_TICK,
                ),
                floatArrayOf(scale, (scale * 0.85f).coerceIn(0.1f, 1f)),
                intArrayOf(0, 42),
                fallbackMs = 24L,
                scale = scale,
            )
            "soft_damp" -> composeOrFallback(
                vib,
                intArrayOf(VibrationEffect.Composition.PRIMITIVE_LOW_TICK),
                floatArrayOf((scale * 0.8f).coerceIn(0.1f, 1f)),
                intArrayOf(0),
                fallbackMs = 18L,
                scale = scale * 0.7f,
            )
            "tick" -> composeOrFallback(
                vib,
                intArrayOf(VibrationEffect.Composition.PRIMITIVE_TICK),
                floatArrayOf(scale),
                intArrayOf(0),
                fallbackMs = 10L,
                scale = scale * 0.8f,
            )
            else -> null
        }
    }

    private fun composeOrFallback(
        vib: Vibrator,
        primitives: IntArray,
        scales: FloatArray,
        delays: IntArray,
        fallbackMs: Long,
        scale: Float,
    ): VibrationEffect {
        val supported = runCatching { vib.areAllPrimitivesSupported(*primitives) }.getOrDefault(false)
        if (supported) {
            val comp = VibrationEffect.startComposition()
            for (i in primitives.indices) {
                comp.addPrimitive(primitives[i], scales[i].coerceIn(0.05f, 1f), delays[i])
            }
            return comp.compose()
        }
        val amp = (scale * 255f).roundToInt().coerceIn(1, 255)
        return VibrationEffect.createOneShot(fallbackMs, amp)
    }

    companion object {
        private const val TAG = "AuroraKeyHaptics"
    }
}
