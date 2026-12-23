// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism.lyrics

import android.graphics.Bitmap
import android.graphics.Color
import android.util.LruCache
import kotlin.math.abs

/**
 * Lightweight, zero-dependency artwork color extractor tuned for dark ambient
 * lockscreen gradients and readable lyric glow highlights.
 */
object ArtworkPaletteExtractor {

    private const val SAMPLE_SIZE = 24
    private const val HUE_BUCKETS = 24
    private val cache = LruCache<Int, NextLyricsPalette>(16)

    fun extract(bitmap: Bitmap?): NextLyricsPalette {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return NextLyricsPalette.DEFAULT
        }
        val key = computeFingerprint(bitmap)
        synchronized(cache) {
            cache.get(key)?.let { return it }
        }

        val scaled = runCatching {
            Bitmap.createScaledBitmap(bitmap, SAMPLE_SIZE, SAMPLE_SIZE, true)
        }.getOrNull() ?: return NextLyricsPalette.DEFAULT

        val palette = try {
            analyzeScaled(scaled)
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) {
                scaled.recycle()
            }
        }

        synchronized(cache) {
            cache.put(key, palette)
        }
        return palette
    }

    private fun analyzeScaled(bmp: Bitmap): NextLyricsPalette {
        val pixels = IntArray(bmp.width * bmp.height)
        bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)

        val bucketWeight = FloatArray(HUE_BUCKETS)
        val bucketR = FloatArray(HUE_BUCKETS)
        val bucketG = FloatArray(HUE_BUCKETS)
        val bucketB = FloatArray(HUE_BUCKETS)

        var fallbackR = 0L
        var fallbackG = 0L
        var fallbackB = 0L
        var fallbackCount = 0

        val hsv = FloatArray(3)
        for (px in pixels) {
            if (Color.alpha(px) < 128) continue
            val r = Color.red(px)
            val g = Color.green(px)
            val b = Color.blue(px)
            fallbackR += r
            fallbackG += g
            fallbackB += b
            fallbackCount++

            Color.RGBToHSV(r, g, b, hsv)
            val sat = hsv[1]
            val value = hsv[2]
            if (value < 0.08f || value > 0.96f) continue

            val bucket = ((hsv[0] / 360f) * HUE_BUCKETS).toInt().coerceIn(0, HUE_BUCKETS - 1)
            val weight = 0.25f + sat * sat * 2.2f + (1f - abs(value - 0.55f)) * 0.6f
            bucketWeight[bucket] += weight
            bucketR[bucket] += r * weight
            bucketG[bucket] += g * weight
            bucketB[bucket] += b * weight
        }

        var primaryIdx = -1
        var primaryMax = 0f
        for (i in 0 until HUE_BUCKETS) {
            if (bucketWeight[i] > primaryMax) {
                primaryMax = bucketWeight[i]
                primaryIdx = i
            }
        }

        if (primaryIdx < 0 || primaryMax <= 0f) {
            if (fallbackCount == 0) return NextLyricsPalette.DEFAULT
            val avgColor = Color.rgb(
                (fallbackR / fallbackCount).toInt(),
                (fallbackG / fallbackCount).toInt(),
                (fallbackB / fallbackCount).toInt(),
            )
            return buildAmbientPalette(avgColor, avgColor)
        }

        val primaryRaw = bucketColor(primaryIdx, bucketWeight, bucketR, bucketG, bucketB)

        // Pick a complementary / distinct secondary bucket at least 3 buckets (~45 deg) away.
        var secondaryIdx = -1
        var secondaryMax = 0f
        for (i in 0 until HUE_BUCKETS) {
            val dist = minOf(abs(i - primaryIdx), HUE_BUCKETS - abs(i - primaryIdx))
            if (dist >= 3 && bucketWeight[i] > secondaryMax) {
                secondaryMax = bucketWeight[i]
                secondaryIdx = i
            }
        }
        val secondaryRaw = if (secondaryIdx >= 0 && secondaryMax > primaryMax * 0.18f) {
            bucketColor(secondaryIdx, bucketWeight, bucketR, bucketG, bucketB)
        } else {
            shiftHue(primaryRaw, 28f)
        }

        return buildAmbientPalette(primaryRaw, secondaryRaw)
    }

    private fun buildAmbientPalette(primaryRaw: Int, secondaryRaw: Int): NextLyricsPalette {
        val primaryBg = tuneColor(primaryRaw, minSat = 0.22f, maxSat = 0.72f, minVal = 0.24f, maxVal = 0.44f)
        val secondaryBg = tuneColor(secondaryRaw, minSat = 0.20f, maxSat = 0.68f, minVal = 0.14f, maxVal = 0.30f)
        val accent = tuneColor(primaryRaw, minSat = 0.18f, maxSat = 0.52f, minVal = 0.88f, maxVal = 1.0f)
        val glowBase = tuneColor(primaryRaw, minSat = 0.35f, maxSat = 0.85f, minVal = 0.78f, maxVal = 0.98f)
        val glow = Color.argb(150, Color.red(glowBase), Color.green(glowBase), Color.blue(glowBase))
        return NextLyricsPalette(
            primaryColor = primaryBg,
            secondaryColor = secondaryBg,
            accentColor = accent,
            glowColor = glow,
        )
    }

    private fun bucketColor(
        idx: Int,
        weights: FloatArray,
        rs: FloatArray,
        gs: FloatArray,
        bs: FloatArray,
    ): Int {
        val w = weights[idx].coerceAtLeast(1e-4f)
        return Color.rgb(
            (rs[idx] / w).toInt().coerceIn(0, 255),
            (gs[idx] / w).toInt().coerceIn(0, 255),
            (bs[idx] / w).toInt().coerceIn(0, 255),
        )
    }

    private fun tuneColor(
        color: Int,
        minSat: Float,
        maxSat: Float,
        minVal: Float,
        maxVal: Float,
    ): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        hsv[1] = hsv[1].coerceIn(minSat, maxSat)
        hsv[2] = hsv[2].coerceIn(minVal, maxVal)
        return Color.HSVToColor(hsv)
    }

    private fun shiftHue(color: Int, degrees: Float): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        hsv[0] = (hsv[0] + degrees + 360f) % 360f
        return Color.HSVToColor(hsv)
    }

    private fun computeFingerprint(bmp: Bitmap): Int {
        val w = bmp.width
        val h = bmp.height
        var hash = 31 * w + h
        val coords = intArrayOf(
            w / 4, h / 4,
            w / 2, h / 2,
            (w * 3) / 4, (h * 3) / 4,
            w / 4, (h * 3) / 4,
            (w * 3) / 4, h / 4,
        )
        for (i in coords.indices step 2) {
            val px = runCatching {
                bmp.getPixel(coords[i].coerceIn(0, w - 1), coords[i + 1].coerceIn(0, h - 1))
            }.getOrDefault(0)
            hash = 31 * hash + px
        }
        return hash
    }
}
