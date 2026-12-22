// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.constraintlayout.motion.widget.MotionLayout
import androidx.constraintlayout.widget.ConstraintLayout
import java.io.File
import java.util.Calendar

/**
 * Renders the optional `system/qs_header.json` image behind the QS header.
 *
 * Two unconstrained-in-scene children are added at the bottom of the [MotionLayout] z-order: the
 * bitmap itself and a scrim on top of it. When no pack declares a QS header, both stay `GONE`, so
 * the stock header draws exactly as before and no bitmap is ever decoded.
 */
class PrismQsHeader(private val header: MotionLayout) {
    private val context = header.context
    private val imageView =
        ImageView(context).apply {
            id = View.generateViewId()
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
    private val scrimView =
        View(context).apply {
            id = View.generateViewId()
            visibility = View.GONE
            background = ColorDrawable(Color.TRANSPARENT)
        }
    private var attached = false
    private var lastKey: String? = null

    fun attach() {
        if (attached) return
        attached = true
        try {
            header.addView(imageView, 0, paramsFor(0))
            header.addView(scrimView, 1, paramsFor(0))
        } catch (e: RuntimeException) {
            Log.w(TAG, "Unable to attach QS header image", e)
        }
        refresh()
    }

    private fun paramsFor(heightPx: Int): ConstraintLayout.LayoutParams =
        ConstraintLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                heightPx,
            )
            .apply {
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
            }

    /** Re-reads the staged snapshot; cheap when the generation did not change. */
    fun refresh() {
        if (!attached) return
        val config = if (PrismSystemTheme.isActive()) PrismSystemTheme.qsHeader() else null
        if (config == null) {
            hide()
            return
        }
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val file = config.imageForHour(hour) ?: run { hide(); return }
        val key = "${file.absolutePath}@${file.lastModified()}#${PrismSystemTheme.generation()}"
        if (key == lastKey) {
            show(config)
            return
        }
        val bitmap = decode(file)
        if (bitmap == null) {
            hide()
            return
        }
        imageView.setImageBitmap(bitmap)
        lastKey = key
        show(config)
    }

    private fun decode(file: File): Bitmap? =
        runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                val sample = sampleSize(bounds.outWidth)
                val options = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeFile(file.absolutePath, options)
            }
            .onFailure { Log.w(TAG, "Unable to decode QS header image", it) }
            .getOrNull()

    private fun sampleSize(width: Int): Int {
        val target = context.resources.displayMetrics.widthPixels.coerceAtLeast(1) * 2
        var sample = 1
        var current = width.coerceAtLeast(1)
        while (current > target && sample < 8) {
            current /= 2
            sample *= 2
        }
        return sample
    }

    private fun show(config: PrismSystemTheme.QsHeader) {
        val heightPx = dpToPx(config.heightDp)
        updateHeight(heightPx)
        scrimView.background = ColorDrawable(scrimColor(config.scrimAlpha))
        scrimView.visibility = if (config.scrimAlpha > 0f) View.VISIBLE else View.GONE
        if (config.blurRadiusDp > 0f) {
            val radius = dpToPx(config.blurRadiusDp.toInt()).toFloat().coerceAtLeast(1f)
            imageView.setRenderEffect(
                RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
            )
        } else {
            imageView.setRenderEffect(null)
        }
        imageView.visibility = View.VISIBLE
    }

    private fun hide() {
        imageView.visibility = View.GONE
        scrimView.visibility = View.GONE
        imageView.setImageDrawable(null)
        imageView.setRenderEffect(null)
        lastKey = null
    }

    private fun updateHeight(heightPx: Int) {
        listOf<View>(imageView, scrimView).forEach { view ->
            val lp = view.layoutParams
            if (lp == null || lp.height != heightPx) {
                view.layoutParams = paramsFor(heightPx)
            }
        }
    }

    private fun scrimColor(alpha: Float): Int =
        Color.argb((alpha * 255f).toInt().coerceIn(0, 255), 0, 0, 0)

    private fun dpToPx(dp: Int): Int =
        (dp * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private companion object {
        const val TAG = "PrismQsHeader"
    }
}
