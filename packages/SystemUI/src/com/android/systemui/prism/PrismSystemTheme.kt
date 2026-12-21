// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.os.SystemClock
import android.os.VibrationEffect
import android.util.Log
import java.io.File
import org.json.JSONObject

/**
 * Readers for the system channels that the Prism bridge stages under `/data/system/prism/active`.
 *
 * The bridge (AuroraPrismStudio) unpacks a `.prism` pack into a world-readable snapshot and bumps
 * `generation.txt`; SystemUI deliberately does not link the Prism runtime, so every consumer here
 * parses the small staged JSON documents directly. All values are clamped again on this side and a
 * missing or malformed document simply yields `null` (native behaviour). Nothing here runs when
 * the snapshot is absent or `safe_mode.flag` is present.
 */
object PrismSystemTheme {
    private const val TAG = "PrismSystemTheme"

    const val ROOT = "/data/system/prism"
    const val ACTIVE = "$ROOT/active"

    private val safeModeFlag = File(ROOT, "safe_mode.flag")
    private val generationFile = File(ROOT, "generation.txt")

    data class QsHeader(
        val image: File? = null,
        val daylight: Map<String, File> = emptyMap(),
        val heightDp: Int = 148,
        val scrimAlpha: Float = 0.28f,
        val blurRadiusDp: Float = 0f,
    ) {
        /** Picks the image for [hour] (0-23) honouring the `daylight` buckets. */
        fun imageForHour(hour: Int): File? {
            val bucket =
                when (hour) {
                    in 6..11 -> "morning"
                    in 12..17 -> "afternoon"
                    in 18..21 -> "evening"
                    else -> "night"
                }
            return daylight[bucket] ?: image
        }
    }

    data class Udfps(
        val icon: File? = null,
        val frames: List<File> = emptyList(),
        val frameDurationMs: Int = 33,
        val sizeDp: Int = 64,
    )

    data class HapticStep(val primitive: Int, val scale: Float, val delayMs: Int)

    data class Haptics(val interactions: Map<String, List<HapticStep>> = emptyMap())

    /** Upper bound on how often the hot paths re-stat `generation.txt`. */
    private const val GENERATION_POLL_MS = 500L

    private var cachedGeneration = Long.MIN_VALUE
    private var lastGenerationCheck = 0L
    private var cachedQsHeader: QsHeader? = null
    private var cachedUdfps: Udfps? = null
    private var cachedHaptics: Haptics? = null

    /** True when a Prism snapshot is staged and no safety fallback is armed. */
    fun isActive(): Boolean = !safeModeFlag.exists() && generationFile.isFile

    fun generation(): Long =
        runCatching { generationFile.readText().trim().toLongOrNull() ?: Long.MIN_VALUE }
            .getOrDefault(Long.MIN_VALUE)

    @Synchronized
    fun qsHeader(): QsHeader? {
        refreshIfNeeded()
        return cachedQsHeader
    }

    @Synchronized
    fun udfps(): Udfps? {
        refreshIfNeeded()
        return cachedUdfps
    }

    @Synchronized
    fun haptics(): Haptics? {
        refreshIfNeeded()
        return cachedHaptics
    }

    private fun refreshIfNeeded() {
        val now = SystemClock.uptimeMillis()
        if (cachedGeneration != Long.MIN_VALUE && now - lastGenerationCheck < GENERATION_POLL_MS) {
            return
        }
        lastGenerationCheck = now
        val generation = generation()
        if (generation == cachedGeneration) return
        cachedGeneration = generation
        cachedQsHeader = readQsHeader()
        cachedUdfps = readUdfps()
        cachedHaptics = readHaptics()
    }

    /** The bridge stores pack-relative paths; the staged file keeps only the basename. */
    private fun stagedFile(dir: File, packPath: String?): File? {
        if (packPath.isNullOrBlank()) return null
        val name = packPath.substringAfterLast('/')
        if (name.isBlank()) return null
        val file = File(dir, name)
        return file.takeIf { it.isFile }
    }

    private fun readJson(dir: File, name: String): JSONObject? {
        val file = File(dir, name)
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText()) }.getOrElse {
            Log.w(TAG, "Unreadable $name", it)
            null
        }
    }

    private fun readQsHeader(): QsHeader? {
        val dir = File(ACTIVE, "qs_header")
        val root = readJson(dir, "config.json") ?: return null
        val daylight = linkedMapOf<String, File>()
        root.optJSONObject("daylight")?.let { obj ->
            for (bucket in listOf("morning", "afternoon", "evening", "night")) {
                val value = obj.optString(bucket)
                stagedFile(dir, value)?.let { daylight[bucket] = it }
            }
        }
        val image = stagedFile(dir, root.optString("image"))
        if (image == null && daylight.isEmpty()) return null
        return QsHeader(
            image = image,
            daylight = daylight,
            heightDp = root.optInt("heightDp", 148).coerceIn(64, 320),
            scrimAlpha = root.optDouble("scrimAlpha", 0.28).toFloat().coerceIn(0f, 0.9f),
            blurRadiusDp = root.optDouble("blurRadiusDp", 0.0).toFloat().coerceIn(0f, 48f),
        )
    }

    private fun readUdfps(): Udfps? {
        val dir = File(ACTIVE, "udfps")
        val root = readJson(dir, "config.json") ?: return null
        val frames =
            root.optJSONArray("animationFrames")?.let { array ->
                (0 until array.length()).mapNotNull { index ->
                    stagedFile(dir, array.optString(index))
                }
            } ?: emptyList()
        val icon = stagedFile(dir, root.optString("icon"))
        if (icon == null && frames.isEmpty()) return null
        return Udfps(
            icon = icon,
            frames = frames.take(48),
            frameDurationMs = root.optInt("frameDurationMs", 33).coerceIn(16, 250),
            sizeDp = root.optInt("sizeDp", 64).coerceIn(36, 128),
        )
    }

    private fun primitiveFor(name: String): Int? =
        when (name) {
            "CLICK" -> VibrationEffect.Composition.PRIMITIVE_CLICK
            "TICK" -> VibrationEffect.Composition.PRIMITIVE_TICK
            "LOW_TICK" -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK
            "THUD" -> VibrationEffect.Composition.PRIMITIVE_THUD
            "SPIN" -> VibrationEffect.Composition.PRIMITIVE_SPIN
            "QUICK_RISE" -> VibrationEffect.Composition.PRIMITIVE_QUICK_RISE
            "QUICK_FALL" -> VibrationEffect.Composition.PRIMITIVE_QUICK_FALL
            "SLOW_RISE" -> VibrationEffect.Composition.PRIMITIVE_SLOW_RISE
            else -> null
        }

    private fun readHaptics(): Haptics? {
        val root = readJson(File(ACTIVE), "haptics.json") ?: return null
        val interactions = linkedMapOf<String, List<HapticStep>>()
        root.optJSONObject("interactions")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val array = obj.optJSONArray(key) ?: continue
                val steps = mutableListOf<HapticStep>()
                for (index in 0 until array.length()) {
                    val step = array.optJSONObject(index) ?: continue
                    val primitive = primitiveFor(step.optString("primitive")) ?: continue
                    steps +=
                        HapticStep(
                            primitive = primitive,
                            scale = step.optDouble("scale", 1.0).toFloat().coerceIn(0f, 1f),
                            delayMs = step.optInt("delayMs", 0).coerceIn(0, 2000),
                        )
                }
                if (steps.isNotEmpty()) interactions[key] = steps
            }
        }
        return if (interactions.isEmpty()) null else Haptics(interactions)
    }
}
