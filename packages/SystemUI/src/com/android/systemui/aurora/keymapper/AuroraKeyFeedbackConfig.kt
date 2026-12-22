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
import android.graphics.Color
import android.os.UserHandle
import android.provider.Settings
import android.view.KeyEvent
import org.json.JSONObject

/**
 * Runtime configuration model for Aurora KeyMapper visual edge deformation and staged haptics,
 * read from `Settings.Secure.aurora_keymap`.
 */
data class AuroraKeyVisualConfig(
    val enabled: Boolean = true,
    /** "bulge" (iOS Edge Bulge), "prism" (Prism Liquid Glass), "lightbar" (minimal glow bar) */
    val style: String = "bulge",
    /** "all" | "mapped_only" | "off" */
    val triggerMode: String = "mapped_only",
    val depthDp: Float = 14f,
    val lengthDp: Float = 68f,
    val cornerRadiusDp: Float = 16f,
    val color: Int = 0xCC0D0F14.toInt(),
    val alpha: Float = 0.88f,
    val stiffness: Float = 480f,
    val dampingRatio: Float = 0.68f,
    val prismRefraction: Float = 0.65f,
    val keyPositions: Map<Int, KeyPosition> = DEFAULT_POSITIONS,
) {
    data class KeyPosition(
        val side: String = "right", // "left" | "right"
        val yFraction: Float = 0.34f, // 0.05..0.95 along portrait Y axis
    )

    fun positionFor(keyCode: Int): KeyPosition =
        keyPositions[keyCode] ?: DEFAULT_POSITIONS[keyCode] ?: KeyPosition("right", 0.36f)

    companion object {
        val DEFAULT_POSITIONS = mapOf(
            KeyEvent.KEYCODE_VOLUME_UP to KeyPosition("right", 0.28f),
            KeyEvent.KEYCODE_VOLUME_DOWN to KeyPosition("right", 0.37f),
            KeyEvent.KEYCODE_POWER to KeyPosition("right", 0.47f),
            KeyEvent.KEYCODE_CAMERA to KeyPosition("right", 0.72f),
        )
    }
}

data class AuroraKeyHapticStage(
    val enabled: Boolean = true,
    /** "click" | "heavy_click" | "double_tick" | "soft_damp" | "tick" | "none" */
    val waveform: String = "click",
    val intensity: Float = 0.75f,
)

data class AuroraKeyHapticConfig(
    val enabled: Boolean = true,
    val down: AuroraKeyHapticStage = AuroraKeyHapticStage(true, "click", 0.65f),
    val up: AuroraKeyHapticStage = AuroraKeyHapticStage(true, "tick", 0.35f),
    val trigger: AuroraKeyHapticStage = AuroraKeyHapticStage(true, "double_tick", 0.90f),
)

data class AuroraKeyFeedbackConfig(
    val visual: AuroraKeyVisualConfig = AuroraKeyVisualConfig(),
    val haptics: AuroraKeyHapticConfig = AuroraKeyHapticConfig(),
) {
    companion object {
        const val SETTING_KEY = "aurora_keymap"

        fun load(context: Context): AuroraKeyFeedbackConfig {
            val raw = runCatching {
                Settings.Secure.getStringForUser(
                    context.contentResolver,
                    SETTING_KEY,
                    UserHandle.USER_CURRENT,
                )
            }.getOrNull()
            if (raw.isNullOrEmpty()) return AuroraKeyFeedbackConfig()
            return parse(raw)
        }

        fun parse(raw: String): AuroraKeyFeedbackConfig {
            return runCatching {
                val root = JSONObject(raw)
                val visual = parseVisual(root.optJSONObject("visual"), root)
                val haptics = parseHaptics(root.optJSONObject("haptics"))
                AuroraKeyFeedbackConfig(visual, haptics)
            }.getOrDefault(AuroraKeyFeedbackConfig())
        }

        private fun parseVisual(v: JSONObject?, root: JSONObject): AuroraKeyVisualConfig {
            if (v == null) {
                val legacy = root.optBoolean("feedback", false)
                val side = root.optString("feedbackSide", "right")
                return AuroraKeyVisualConfig(
                    enabled = legacy,
                    triggerMode = if (legacy) "mapped_only" else "off",
                    keyPositions = AuroraKeyVisualConfig.DEFAULT_POSITIONS.mapValues {
                        it.value.copy(side = side)
                    },
                )
            }
            val positions = AuroraKeyVisualConfig.DEFAULT_POSITIONS.toMutableMap()
            val posObj = v.optJSONObject("positions")
            if (posObj != null) {
                val it = posObj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val code = k.toIntOrNull() ?: continue
                    val item = posObj.optJSONObject(k) ?: continue
                    positions[code] = AuroraKeyVisualConfig.KeyPosition(
                        side = item.optString("side", "right"),
                        yFraction = item.optDouble("yFraction", 0.36).toFloat().coerceIn(0.05f, 0.95f),
                    )
                }
            }
            val parsedColor = runCatching {
                val rawColor = v.optString("color", "")
                if (rawColor.isNotEmpty()) Color.parseColor(rawColor) else 0xCC0D0F14.toInt()
            }.getOrDefault(0xCC0D0F14.toInt())

            return AuroraKeyVisualConfig(
                enabled = v.optBoolean("enabled", true),
                style = v.optString("style", "bulge"),
                triggerMode = v.optString("triggerMode", "mapped_only"),
                depthDp = v.optDouble("depthDp", 14.0).toFloat().coerceIn(4f, 40f),
                lengthDp = v.optDouble("lengthDp", 68.0).toFloat().coerceIn(24f, 180f),
                cornerRadiusDp = v.optDouble("cornerRadiusDp", 16.0).toFloat().coerceIn(4f, 48f),
                color = parsedColor,
                alpha = v.optDouble("alpha", 0.88).toFloat().coerceIn(0.1f, 1f),
                stiffness = v.optDouble("stiffness", 480.0).toFloat().coerceIn(120f, 1400f),
                dampingRatio = v.optDouble("dampingRatio", 0.68).toFloat().coerceIn(0.35f, 1f),
                prismRefraction = v.optDouble("prismRefraction", 0.65).toFloat().coerceIn(0f, 1f),
                keyPositions = positions,
            )
        }

        private fun parseHaptics(h: JSONObject?): AuroraKeyHapticConfig {
            if (h == null) return AuroraKeyHapticConfig()
            return AuroraKeyHapticConfig(
                enabled = h.optBoolean("enabled", true),
                down = parseStage(h.optJSONObject("down"), AuroraKeyHapticStage(true, "click", 0.65f)),
                up = parseStage(h.optJSONObject("up"), AuroraKeyHapticStage(true, "tick", 0.35f)),
                trigger = parseStage(
                    h.optJSONObject("trigger"),
                    AuroraKeyHapticStage(true, "double_tick", 0.90f),
                ),
            )
        }

        fun parseStage(obj: JSONObject?, fallback: AuroraKeyHapticStage): AuroraKeyHapticStage {
            if (obj == null) return fallback
            return AuroraKeyHapticStage(
                enabled = obj.optBoolean("enabled", fallback.enabled),
                waveform = obj.optString("waveform", fallback.waveform),
                intensity = obj.optDouble("intensity", fallback.intensity.toDouble())
                    .toFloat().coerceIn(0f, 1f),
            )
        }
    }
}
