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
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Handler
import android.os.IBinder
import android.util.Log
import android.view.Surface
import android.view.SurfaceControl
import android.view.View
import android.view.WindowManager
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen non-touchable edge-deformation overlay for physical hardware keys.
 *
 * Supports three visual styles:
 * - `bulge`: iOS-style physical concave edge indentation pushing inward from the screen edge.
 * - `prism`: Real-scene Prism Liquid Glass optical refraction via `SurfaceControl.setPostProcess`
 *   (`SAMPLE_BEHIND`) with specular highlight rim, gracefully degrading to AGSL canvas glass if
 *   post-process shaders are unavailable.
 * - `lightbar`: Minimal glowing edge capsule / breathing light bar.
 */
class AuroraKeyFeedbackOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val mainHandler: Handler,
) {
    private var overlayView: EdgeFeedbackView? = null
    private var attached = false
    private var isKeyHeld = false
    private var lastConfig = AuroraKeyVisualConfig()
    private var lastPos = AuroraKeyVisualConfig.KeyPosition()
    private var detachRetries = 0
    private val autoHideRunnable = Runnable { detachIfIdle() }
    private val autoReleaseRunnable = Runnable {
        isKeyHeld = false
        val view = overlayView ?: return@Runnable
        view.releaseOut(lastConfig)
        detachRetries = 0
        mainHandler.removeCallbacks(autoHideRunnable)
        mainHandler.postDelayed(autoHideRunnable, DETACH_DELAY_MS)
    }
    private val holdSettleRunnable = Runnable {
        val view = overlayView ?: return@Runnable
        if (isKeyHeld) {
            view.pressIn(lastPos, lastConfig, boost = 1.0f)
        }
    }
    private val previewReleaseRunnable = Runnable {
        val view = overlayView ?: return@Runnable
        view.releaseOut(lastConfig)
        detachRetries = 0
        mainHandler.removeCallbacks(autoHideRunnable)
        mainHandler.postDelayed(autoHideRunnable, DETACH_DELAY_MS)
    }

    fun onKeyPhase(keyCode: Int, phase: String, config: AuroraKeyVisualConfig) {
        if (!config.enabled || config.triggerMode == "off") {
            isKeyHeld = false
            detachImmediate()
            return
        }
        mainHandler.post {
            val view = ensureAttached() ?: return@post
            val pos = config.positionFor(keyCode)
            lastConfig = config
            lastPos = pos
            when (phase) {
                "down" -> {
                    isKeyHeld = true
                    detachRetries = 0
                    mainHandler.removeCallbacks(autoHideRunnable)
                    mainHandler.removeCallbacks(autoReleaseRunnable)
                    mainHandler.removeCallbacks(holdSettleRunnable)
                    mainHandler.removeCallbacks(previewReleaseRunnable)
                    view.pressIn(pos, config, boost = 1.0f)
                    mainHandler.postDelayed(autoReleaseRunnable, MAX_HOLD_SAFETY_MS)
                }
                "trigger", "repeat" -> {
                    detachRetries = 0
                    mainHandler.removeCallbacks(autoHideRunnable)
                    mainHandler.removeCallbacks(autoReleaseRunnable)
                    mainHandler.removeCallbacks(holdSettleRunnable)
                    mainHandler.removeCallbacks(previewReleaseRunnable)
                    view.pulseTrigger(pos, config)
                    if (isKeyHeld) {
                        mainHandler.postDelayed(holdSettleRunnable, HOLD_PULSE_SETTLE_MS)
                        mainHandler.postDelayed(autoReleaseRunnable, MAX_HOLD_SAFETY_MS)
                    } else {
                        mainHandler.postDelayed(autoReleaseRunnable, TRIGGER_RELEASE_MS)
                    }
                }
                "up" -> {
                    isKeyHeld = false
                    detachRetries = 0
                    mainHandler.removeCallbacks(autoReleaseRunnable)
                    mainHandler.removeCallbacks(holdSettleRunnable)
                    mainHandler.removeCallbacks(previewReleaseRunnable)
                    view.releaseOut(config)
                    mainHandler.removeCallbacks(autoHideRunnable)
                    mainHandler.postDelayed(autoHideRunnable, DETACH_DELAY_MS)
                }
            }
        }
    }

    fun showPreview(keyCode: Int, config: AuroraKeyVisualConfig) {
        mainHandler.post {
            val view = ensureAttached() ?: return@post
            val pos = config.positionFor(keyCode)
            isKeyHeld = false
            lastConfig = config
            lastPos = pos
            detachRetries = 0
            mainHandler.removeCallbacks(autoHideRunnable)
            mainHandler.removeCallbacks(autoReleaseRunnable)
            mainHandler.removeCallbacks(holdSettleRunnable)
            mainHandler.removeCallbacks(previewReleaseRunnable)
            view.pressIn(pos, config, boost = 1.0f)
            mainHandler.postDelayed(previewReleaseRunnable, PREVIEW_HOLD_MS)
        }
    }

    fun detachImmediate() {
        isKeyHeld = false
        detachRetries = 0
        mainHandler.removeCallbacks(autoHideRunnable)
        mainHandler.removeCallbacks(autoReleaseRunnable)
        mainHandler.removeCallbacks(holdSettleRunnable)
        mainHandler.removeCallbacks(previewReleaseRunnable)
        val view = overlayView ?: return
        overlayView = null
        view.cancelAnimations()
        view.releasePrismLens()
        if (attached) {
            attached = false
            runCatching { windowManager.removeViewImmediate(view) }
        }
    }

    private fun detachIfIdle() {
        val view = overlayView ?: return
        if (view.isIdle || detachRetries >= MAX_DETACH_RETRIES) {
            detachImmediate()
        } else {
            detachRetries++
            mainHandler.postDelayed(autoHideRunnable, DETACH_DELAY_MS)
        }
    }

    private fun ensureAttached(): EdgeFeedbackView? {
        overlayView?.let { return it }
        val view = EdgeFeedbackView(context)
        val lp = WindowManager.LayoutParams().apply {
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            type = WindowManager.LayoutParams.TYPE_DISPLAY_OVERLAY
            format = PixelFormat.TRANSLUCENT
            title = "AuroraKeyFeedbackOverlay"
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            setTrustedOverlay()
            packageName = context.opPackageName
        }
        return runCatching {
            windowManager.addView(view, lp)
            overlayView = view
            attached = true
            view
        }.onFailure {
            Log.w(TAG, "Failed to attach key feedback overlay", it)
        }.getOrNull()
    }

    private class EdgeFeedbackView(context: Context) : View(context) {
        private var config = AuroraKeyVisualConfig()
        private var position = AuroraKeyVisualConfig.KeyPosition()

        private val progressHolder = FloatValueHolder(0f)
        private var springAnim: SpringAnimation? = null
        private var progress = 0f

        private val path = Path()
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var prismCanvasShader: RuntimeShader? = null

        // Real-scene SurfaceControl SAMPLE_BEHIND lens for Prism style
        private var lensLayer: SurfaceControl? = null
        private var lensParent: SurfaceControl? = null
        private var sfShaderToken: IBinder? = null
        private var sfShaderFailed = false

        val isIdle: Boolean
            get() = progress <= 0.005f && (springAnim?.isRunning != true)

        fun pressIn(
            pos: AuroraKeyVisualConfig.KeyPosition,
            cfg: AuroraKeyVisualConfig,
            boost: Float,
        ) {
            position = pos
            config = cfg
            animateTo(boost.coerceIn(0.2f, 1.35f), cfg.stiffness, cfg.dampingRatio)
        }

        fun pulseTrigger(pos: AuroraKeyVisualConfig.KeyPosition, cfg: AuroraKeyVisualConfig) {
            position = pos
            config = cfg
            animateTo(1.22f, cfg.stiffness * 1.15f, (cfg.dampingRatio * 0.85f).coerceIn(0.35f, 1f))
        }

        fun releaseOut(cfg: AuroraKeyVisualConfig) {
            config = cfg
            animateTo(0f, cfg.stiffness * 0.9f, cfg.dampingRatio)
        }

        fun cancelAnimations() {
            springAnim?.cancel()
            springAnim = null
            progress = 0f
        }

        fun releasePrismLens() {
            lensLayer?.let { sc ->
                runCatching {
                    if (sc.isValid) {
                        SurfaceControl.Transaction().use { it.remove(sc).apply() }
                    }
                }
                sc.release()
            }
            lensLayer = null
            lensParent = null
            sfShaderToken?.let { token ->
                runCatching { SurfaceControl.unregisterShader(token) }
            }
            sfShaderToken = null
        }

        private fun hidePrismLens() {
            lensLayer?.let { sc ->
                if (sc.isValid) {
                    runCatching { SurfaceControl.Transaction().use { it.hide(sc).apply() } }
                }
            }
        }

        override fun onDetachedFromWindow() {
            releasePrismLens()
            super.onDetachedFromWindow()
        }

        private fun animateTo(target: Float, stiffness: Float, damping: Float) {
            springAnim?.cancel()
            progressHolder.value = progress
            val force = SpringForce(target).apply {
                this.stiffness = stiffness.coerceIn(120f, 1600f)
                this.dampingRatio = damping.coerceIn(0.35f, 1f)
            }
            springAnim = SpringAnimation(progressHolder).apply {
                spring = force
                setMinimumVisibleChange(0.003f)
                addUpdateListener { _, value, _ ->
                    progress = value.coerceAtLeast(0f)
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            if (progress <= 0.005f || width <= 0 || height <= 0) {
                hidePrismLens()
                return
            }
            val density = resources.displayMetrics.density
            val depthPx = config.depthDp * density * progress
            val lengthPx = config.lengthDp * density
            val cornerPx = config.cornerRadiusDp * density
            val rotation = display?.rotation ?: Surface.ROTATION_0
            val edge = resolveRotatedEdge(position, rotation)

            when (config.style) {
                "prism" -> drawPrismGlassBulge(canvas, edge, depthPx, lengthPx, cornerPx, density)
                "lightbar" -> {
                    hidePrismLens()
                    drawLightBar(canvas, edge, depthPx, lengthPx, cornerPx, density)
                }
                else -> {
                    hidePrismLens()
                    drawEdgeBulge(canvas, edge, depthPx, lengthPx, density)
                }
            }
        }

        private enum class PhysicalEdge { LEFT, RIGHT, TOP, BOTTOM }

        private data class ResolvedEdge(val edge: PhysicalEdge, val fraction: Float)

        private fun resolveRotatedEdge(
            pos: AuroraKeyVisualConfig.KeyPosition,
            rotation: Int,
        ): ResolvedEdge {
            val isRight = !pos.side.equals("left", ignoreCase = true)
            val y = pos.yFraction.coerceIn(0.05f, 0.95f)
            return when (rotation) {
                Surface.ROTATION_90 -> if (isRight) {
                    ResolvedEdge(PhysicalEdge.TOP, y)
                } else {
                    ResolvedEdge(PhysicalEdge.BOTTOM, y)
                }
                Surface.ROTATION_180 -> if (isRight) {
                    ResolvedEdge(PhysicalEdge.LEFT, 1f - y)
                } else {
                    ResolvedEdge(PhysicalEdge.RIGHT, 1f - y)
                }
                Surface.ROTATION_270 -> if (isRight) {
                    ResolvedEdge(PhysicalEdge.BOTTOM, 1f - y)
                } else {
                    ResolvedEdge(PhysicalEdge.TOP, 1f - y)
                }
                else -> ResolvedEdge(if (isRight) PhysicalEdge.RIGHT else PhysicalEdge.LEFT, y)
            }
        }

        private fun buildBulgePath(edge: ResolvedEdge, depth: Float, length: Float) {
            path.reset()
            val halfLen = length * 0.5f
            val shoulder = length * 0.32f
            val w = width.toFloat()
            val h = height.toFloat()
            when (edge.edge) {
                PhysicalEdge.RIGHT -> {
                    val cy = h * edge.fraction
                    val top = cy - halfLen
                    val bot = cy + halfLen
                    path.moveTo(w, top - shoulder)
                    path.cubicTo(w, top, w - depth, cy - halfLen * 0.55f, w - depth, cy)
                    path.cubicTo(w - depth, cy + halfLen * 0.55f, w, bot, w, bot + shoulder)
                    path.close()
                }
                PhysicalEdge.LEFT -> {
                    val cy = h * edge.fraction
                    val top = cy - halfLen
                    val bot = cy + halfLen
                    path.moveTo(0f, top - shoulder)
                    path.cubicTo(0f, top, depth, cy - halfLen * 0.55f, depth, cy)
                    path.cubicTo(depth, cy + halfLen * 0.55f, 0f, bot, 0f, bot + shoulder)
                    path.close()
                }
                PhysicalEdge.TOP -> {
                    val cx = w * edge.fraction
                    val l = cx - halfLen
                    val r = cx + halfLen
                    path.moveTo(l - shoulder, 0f)
                    path.cubicTo(l, 0f, cx - halfLen * 0.55f, depth, cx, depth)
                    path.cubicTo(cx + halfLen * 0.55f, depth, r, 0f, r + shoulder, 0f)
                    path.close()
                }
                PhysicalEdge.BOTTOM -> {
                    val cx = w * edge.fraction
                    val l = cx - halfLen
                    val r = cx + halfLen
                    path.moveTo(l - shoulder, h)
                    path.cubicTo(l, h, cx - halfLen * 0.55f, h - depth, cx, h - depth)
                    path.cubicTo(cx + halfLen * 0.55f, h - depth, r, h, r + shoulder, h)
                    path.close()
                }
            }
        }

        private fun computeLensRect(edge: ResolvedEdge, depth: Float, length: Float): Rect {
            val halfLen = (length * 0.62f).roundToInt()
            val d = depth.roundToInt().coerceAtLeast(4)
            return when (edge.edge) {
                PhysicalEdge.RIGHT -> {
                    val cy = (height * edge.fraction).roundToInt()
                    Rect(
                        (width - d).coerceAtLeast(0),
                        (cy - halfLen).coerceAtLeast(0),
                        width,
                        (cy + halfLen).coerceAtMost(height),
                    )
                }
                PhysicalEdge.LEFT -> {
                    val cy = (height * edge.fraction).roundToInt()
                    Rect(
                        0,
                        (cy - halfLen).coerceAtLeast(0),
                        d.coerceAtMost(width),
                        (cy + halfLen).coerceAtMost(height),
                    )
                }
                PhysicalEdge.TOP -> {
                    val cx = (width * edge.fraction).roundToInt()
                    Rect(
                        (cx - halfLen).coerceAtLeast(0),
                        0,
                        (cx + halfLen).coerceAtMost(width),
                        d.coerceAtMost(height),
                    )
                }
                PhysicalEdge.BOTTOM -> {
                    val cx = (width * edge.fraction).roundToInt()
                    Rect(
                        (cx - halfLen).coerceAtLeast(0),
                        (height - d).coerceAtLeast(0),
                        (cx + halfLen).coerceAtMost(width),
                        height,
                    )
                }
            }
        }

        private fun applySurfacePrismLens(
            edge: ResolvedEdge,
            depth: Float,
            length: Float,
            cornerRadius: Float,
            density: Float,
            effAlpha: Float,
        ): Boolean {
            if (sfShaderFailed) return false
            val parentSc = viewRootImpl?.surfaceControl ?: return false
            if (!parentSc.isValid) return false
            val rect = computeLensRect(edge, depth, length)
            if (rect.width() < 4 || rect.height() < 4) return false

            return runCatching {
                val token = sfShaderToken ?: SurfaceControl.registerShader(
                    "AuroraKeyEdgePrism",
                    SF_PRISM_EDGE_SHADER,
                )?.also { sfShaderToken = it } ?: run {
                    sfShaderFailed = true
                    return false
                }
                if (lensParent !== parentSc || lensLayer == null || lensLayer?.isValid != true) {
                    lensLayer?.release()
                    lensLayer = SurfaceControl.Builder()
                        .setName("AuroraKeyEdgePrism")
                        .setParent(parentSc)
                        .setEffectLayer()
                        .setHidden(true)
                        .build()
                    lensParent = parentSc
                }
                val sc = lensLayer ?: return false
                val radius = min(cornerRadius, min(rect.width(), rect.height()) * 0.5f)
                val refractionPx = -(18f * density * config.prismRefraction * min(progress, 1.2f))
                val blurPx = (8f * density * min(progress, 1f)).roundToInt().coerceIn(1, 32)
                val uniforms = ByteBuffer.allocate(32).order(ByteOrder.nativeOrder())
                    .putFloat(rect.width().toFloat())
                    .putFloat(rect.height().toFloat())
                    .putFloat(radius)
                    .putFloat(refractionPx)
                    .putFloat(Color.red(config.color) / 255f)
                    .putFloat(Color.green(config.color) / 255f)
                    .putFloat(Color.blue(config.color) / 255f)
                    .putFloat(effAlpha)
                    .array()
                SurfaceControl.Transaction().use { tx ->
                    tx.setLayer(sc, -1)
                        .setPosition(sc, rect.left.toFloat(), rect.top.toFloat())
                        .setWindowCrop(sc, rect.width(), rect.height())
                        .setCornerRadius(sc, radius)
                        .setBackgroundBlurRadius(sc, blurPx)
                        .setPostProcess(sc, token, uniforms, SurfaceControl.Transaction.SAMPLE_BEHIND)
                        .setAlpha(sc, effAlpha)
                        .show(sc)
                        .apply()
                }
                true
            }.onFailure {
                Log.w(TAG, "SurfaceControl Prism edge lens unavailable, using canvas fallback", it)
                sfShaderFailed = true
                hidePrismLens()
            }.getOrDefault(false)
        }

        private fun drawEdgeBulge(
            canvas: Canvas,
            edge: ResolvedEdge,
            depth: Float,
            length: Float,
            density: Float,
        ) {
            buildBulgePath(edge, depth, length)
            val baseAlpha = (Color.alpha(config.color) / 255f * config.alpha * min(progress, 1f))
                .coerceIn(0f, 1f)
            fillPaint.shader = null
            fillPaint.color = Color.argb(
                (baseAlpha * 255f).toInt(),
                Color.red(config.color),
                Color.green(config.color),
                Color.blue(config.color),
            )
            canvas.drawPath(path, fillPaint)

            rimPaint.strokeWidth = 1.0f * density
            rimPaint.color = Color.argb((baseAlpha * 72f).toInt(), 255, 255, 255)
            canvas.drawPath(path, rimPaint)
        }

        private fun drawPrismGlassBulge(
            canvas: Canvas,
            edge: ResolvedEdge,
            depth: Float,
            length: Float,
            cornerRadius: Float,
            density: Float,
        ) {
            buildBulgePath(edge, depth, length)
            val effAlpha = (config.alpha * min(progress, 1f)).coerceIn(0f, 1f)
            val hasRealBackdrop = applySurfacePrismLens(edge, depth, length, cornerRadius, density, effAlpha)
            if (!hasRealBackdrop) {
                val sh = obtainPrismCanvasShader()
                if (sh != null) {
                    sh.setFloatUniform("uSize", width.toFloat(), height.toFloat())
                    sh.setFloatUniform("uRefraction", config.prismRefraction)
                    sh.setFloatUniform("uAlpha", effAlpha)
                    fillPaint.shader = sh
                    fillPaint.alpha = 255
                    canvas.drawPath(path, fillPaint)
                    fillPaint.shader = null
                } else {
                    drawEdgeBulge(canvas, edge, depth, length, density)
                    return
                }
            }

            // Crisp specular optical rim drawn on top of real refracted glass
            rimPaint.strokeWidth = 1.5f * density
            rimPaint.color = Color.argb((effAlpha * 185f).toInt(), 255, 255, 255)
            canvas.drawPath(path, rimPaint)
        }

        private fun drawLightBar(
            canvas: Canvas,
            edge: ResolvedEdge,
            depth: Float,
            length: Float,
            cornerRadius: Float,
            density: Float,
        ) {
            val thickness = max(3f * density, depth * 0.42f)
            val inset = 3f * density
            val halfLen = length * 0.5f
            val w = width.toFloat()
            val h = height.toFloat()
            val rect = when (edge.edge) {
                PhysicalEdge.RIGHT -> RectF(
                    w - inset - thickness, h * edge.fraction - halfLen,
                    w - inset, h * edge.fraction + halfLen,
                )
                PhysicalEdge.LEFT -> RectF(
                    inset, h * edge.fraction - halfLen,
                    inset + thickness, h * edge.fraction + halfLen,
                )
                PhysicalEdge.TOP -> RectF(
                    w * edge.fraction - halfLen, inset,
                    w * edge.fraction + halfLen, inset + thickness,
                )
                PhysicalEdge.BOTTOM -> RectF(
                    w * edge.fraction - halfLen, h - inset - thickness,
                    w * edge.fraction + halfLen, h - inset,
                )
            }
            val effAlpha = (config.alpha * min(progress, 1f)).coerceIn(0f, 1f)
            val r = Color.red(config.color)
            val g = Color.green(config.color)
            val b = Color.blue(config.color)
            val glowColor = if (r + g + b < 90) Color.rgb(180, 215, 255) else config.color

            glowPaint.color = Color.argb(
                (effAlpha * 140f).toInt(),
                Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor),
            )
            glowPaint.maskFilter = BlurMaskFilter(thickness * 1.8f, BlurMaskFilter.Blur.NORMAL)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, glowPaint)

            fillPaint.shader = LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                Color.argb((effAlpha * 235f).toInt(), 255, 255, 255),
                Color.argb(
                    (effAlpha * 220f).toInt(),
                    Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor),
                ),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, fillPaint)
            fillPaint.shader = null
        }

        private fun obtainPrismCanvasShader(): RuntimeShader? =
            prismCanvasShader ?: runCatching {
                RuntimeShader(CANVAS_PRISM_EDGE_SHADER).also { prismCanvasShader = it }
            }.getOrNull()
    }

    companion object {
        private const val TAG = "AuroraKeyFeedbackOverlay"
        private const val DETACH_DELAY_MS = 450L
        private const val TRIGGER_RELEASE_MS = 220L
        private const val HOLD_PULSE_SETTLE_MS = 220L
        private const val MAX_HOLD_SAFETY_MS = 3500L
        private const val MAX_DETACH_RETRIES = 4
        private const val PREVIEW_HOLD_MS = 380L

        // Real-scene SAMPLE_BEHIND optical refraction shader for SurfaceControl.setPostProcess
        private val SF_PRISM_EDGE_SHADER = """
            uniform shader inLayer;
            uniform float4 geometry; // (w, h, radius, refractionPx NEGATIVE)
            uniform float4 tint;     // (r, g, b, alpha)

            half4 main(float2 coord) {
                float2 size = max(geometry.xy, float2(2.0));
                float2 halfSize = size * 0.5;
                float2 centered = coord - halfSize;
                float2 norm = centered / max(halfSize, float2(1.0));
                float dist = length(norm);
                float2 dir = dist > 0.001 ? (norm / dist) : float2(0.0, -1.0);
                float bend = smoothstep(0.2, 1.0, dist) * geometry.w;
                float2 samplePt = clamp(coord + dir * bend, float2(0.0), size - 1.0);
                half4 bg = inLayer.eval(samplePt);
                half lum = dot(bg.rgb, half3(0.213, 0.715, 0.072));
                half3 c = clamp(mix(half3(lum), bg.rgb, half(1.35)), half3(0.0), half3(1.0));
                c = mix(c, half3(tint.rgb), half(0.18));
                float rim = smoothstep(0.75, 1.0, dist);
                c = clamp(c + half3(rim * 0.28), half3(0.0), half3(1.0));
                return half4(c, half(1.0));
            }
        """.trimIndent()

        private val CANVAS_PRISM_EDGE_SHADER = """
            uniform float2 uSize;
            uniform float uRefraction;
            uniform float uAlpha;

            half4 main(float2 coord) {
                float2 uv = coord / max(uSize, float2(1.0));
                float wave = sin(uv.y * 18.0 + uv.x * 12.0) * 0.5 + 0.5;
                half3 tintA = half3(0.82, 0.90, 1.00);
                half3 tintB = half3(0.95, 0.86, 1.00);
                half3 glass = mix(tintA, tintB, half(wave * uRefraction));
                half a = half(uAlpha * (0.48 + 0.22 * uRefraction));
                return half4(glass * a, a);
            }
        """.trimIndent()
    }
}
