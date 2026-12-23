// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism.lyrics

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import com.android.systemui.plugins.DarkIconDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lightweight, hook-free native Status Bar single-line live lyric view for NEXTAOSP.
 *
 * Implements [DarkIconDispatcher.DarkReceiver] so icon tint automatically adapts to
 * light/dark status bar backgrounds without extra boilerplate.
 *
 * Features:
 * - Smooth vertical cross-slide when switching lines.
 * - Gentle marquee scrolling with leading pause and soft edge fade when a line exceeds max width.
 * - Auto-collapses to [View.GONE] when paused/stopped, disabled, or no lyrics are active.
 */
class NextStatusBarLyricView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr), DarkIconDispatcher.DarkReceiver {

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    private var repository: NextLyricsRepository? = null
    private var scope: CoroutineScope? = null
    private var collectorJob: Job? = null

    private var state = NextLyricsState()
    private var config = NextLyricsConfig()
    private var tintColor: Int = Color.WHITE

    private var currentText: String = ""
    private var previousText: String = ""
    private var currentTextWidth: Float = 0f

    // Vertical line transition progress (0 -> 1)
    private var transitionProgress: Float = 1f
    // Horizontal marquee scroll state
    private var marqueeOffsetPx: Float = 0f
    private var marqueePauseRemainingSec: Float = MARQUEE_HOLD_SEC

    private var lastFrameNanos: Long = 0L
    private var choreoScheduled: Boolean = false

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * scaledDensity
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val edgeFadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private var edgeFadeWidth: Int = -1
    private var edgeFadeShader: LinearGradient? = null

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        choreoScheduled = false
        val dt = if (lastFrameNanos == 0L) {
            1f / 60f
        } else {
            ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        }
        lastFrameNanos = frameTimeNanos

        syncActiveLineFromClock()

        var needsMore = false
        if (transitionProgress < 1f) {
            transitionProgress = (transitionProgress + dt / TRANSITION_DURATION_SEC).coerceAtMost(1f)
            needsMore = true
        }

        val availWidth = (width - paddingStart - paddingEnd).toFloat()
        val overflow = (currentTextWidth - availWidth).coerceAtLeast(0f)
        if (overflow > 1f && state.isPlaying) {
            if (marqueePauseRemainingSec > 0f) {
                marqueePauseRemainingSec = (marqueePauseRemainingSec - dt).coerceAtLeast(0f)
            } else {
                marqueeOffsetPx += MARQUEE_SPEED_DP_PER_SEC * density * dt
                if (marqueeOffsetPx >= overflow) {
                    marqueeOffsetPx = overflow
                }
            }
            if (marqueeOffsetPx < overflow || marqueePauseRemainingSec > 0f) {
                needsMore = true
            }
        }

        invalidate()

        if (shouldRunTicks(needsMore)) {
            scheduleFrame()
        } else {
            lastFrameNanos = 0L
        }
    }

    init {
        visibility = GONE
        setPadding((4f * density).roundToInt(), 0, (4f * density).roundToInt(), 0)
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun attachRepository(repo: NextLyricsRepository) {
        if (repository === repo && collectorJob != null) return
        repository = repo
        if (isAttachedToWindow) {
            startCollecting(repo)
        }
    }

    override fun onDarkChanged(areas: ArrayList<Rect>, darkIntensity: Float, tint: Int) {
        val resolved = DarkIconDispatcher.getTint(areas, this, tint)
        if (tintColor != resolved) {
            tintColor = resolved
            textPaint.color = resolved
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val repo = repository ?: NextLyricsRuntime.get()
        if (repo != null) {
            repository = repo
            startCollecting(repo)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopTicks()
        collectorJob?.cancel()
        collectorJob = null
        scope?.cancel()
        scope = null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxPx = (config.statusBarMaxWidthDp * density).roundToInt()
        val desiredW = if (currentText.isEmpty()) {
            0
        } else {
            min(maxPx, ceil(currentTextWidth).toInt() + paddingStart + paddingEnd)
        }
        val fm = textPaint.fontMetrics
        val desiredH = ceil(fm.descent - fm.ascent).toInt() + paddingTop + paddingBottom

        val w = resolveSize(desiredW, widthMeasureSpec)
        val h = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (currentText.isEmpty() || width <= 0 || height <= 0) return

        val fm = textPaint.fontMetrics
        val centerBaseline = (height - fm.bottom - fm.top) * 0.5f
        val slideDist = height * 0.45f
        val availWidth = (width - paddingStart - paddingEnd).toFloat()

        val needsFade = currentTextWidth > availWidth + 1f
        val save = if (needsFade) {
            canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        } else {
            canvas.save()
        }

        try {
            // Outgoing line fading upward during transition
            if (transitionProgress < 1f && previousText.isNotEmpty()) {
                val outAlpha = ((1f - transitionProgress) * 255f).roundToInt().coerceIn(0, 255)
                textPaint.color = withAlpha(tintColor, outAlpha)
                canvas.drawText(
                    previousText,
                    paddingStart.toFloat(),
                    centerBaseline - slideDist * transitionProgress,
                    textPaint,
                )
            }

            // Active line
            val inAlpha = (transitionProgress * 255f).roundToInt().coerceIn(0, 255)
            textPaint.color = withAlpha(tintColor, inAlpha)
            val drawX = paddingStart.toFloat() - marqueeOffsetPx
            val drawY = centerBaseline + slideDist * (1f - transitionProgress)
            canvas.drawText(currentText, drawX, drawY, textPaint)

            if (needsFade) {
                ensureEdgeFadeShader(width)
                edgeFadePaint.shader = edgeFadeShader
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), edgeFadePaint)
            }
        } finally {
            canvas.restoreToCount(save)
        }
    }

    private fun startCollecting(repo: NextLyricsRepository) {
        collectorJob?.cancel()
        scope?.cancel()
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = newScope
        collectorJob = newScope.launch {
            combine(repo.state, repo.config) { st, cfg -> st to cfg }.collect { (st, cfg) ->
                applyState(st, cfg)
            }
        }
    }

    private fun applyState(st: NextLyricsState, cfg: NextLyricsConfig) {
        state = st
        config = cfg

        val shouldShow = cfg.effectiveStatusBarEnabled && st.hasLyrics && st.isPlaying
        if (!shouldShow) {
            if (visibility != GONE) {
                visibility = GONE
                currentText = ""
                previousText = ""
                stopTicks()
                requestLayout()
            }
            return
        }

        syncActiveLineFromClock()
        visibility = if (currentText.isNotEmpty()) VISIBLE else GONE
        if (visibility == VISIBLE) {
            maybeStartTicks()
        } else {
            stopTicks()
        }
    }

    private fun syncActiveLineFromClock() {
        val posMs = repository?.currentPositionMs() ?: state.positionMs
        val resolved = state.document.resolveCursor(posMs)?.line?.text?.trim().orEmpty()
        if (resolved == currentText) return

        previousText = currentText
        currentText = resolved
        currentTextWidth = if (resolved.isEmpty()) 0f else textPaint.measureText(resolved)
        transitionProgress = if (previousText.isEmpty()) 1f else 0f
        marqueeOffsetPx = 0f
        marqueePauseRemainingSec = MARQUEE_HOLD_SEC
        requestLayout()
        invalidate()
    }

    private fun ensureEdgeFadeShader(w: Int) {
        if (edgeFadeWidth == w && edgeFadeShader != null) return
        edgeFadeWidth = w
        val edgeFrac = ((10f * density) / w.coerceAtLeast(1)).coerceIn(0.04f, 0.18f)
        edgeFadeShader = LinearGradient(
            0f,
            0f,
            w.toFloat(),
            0f,
            intArrayOf(Color.TRANSPARENT, Color.WHITE, Color.WHITE, Color.TRANSPARENT),
            floatArrayOf(0f, edgeFrac, 1f - edgeFrac, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    private fun shouldRunTicks(animating: Boolean): Boolean {
        if (!isAttachedToWindow || visibility != VISIBLE) return false
        if (animating) return true
        return state.isPlaying && state.document.isTimed
    }

    private fun maybeStartTicks() {
        if (!choreoScheduled && shouldRunTicks(transitionProgress < 1f)) {
            scheduleFrame()
        }
    }

    private fun scheduleFrame() {
        if (choreoScheduled) return
        choreoScheduled = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun stopTicks() {
        if (choreoScheduled) {
            Choreographer.getInstance().removeFrameCallback(frameCallback)
            choreoScheduled = false
        }
        lastFrameNanos = 0L
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
    }

    companion object {
        private const val TRANSITION_DURATION_SEC = 0.24f
        private const val MARQUEE_HOLD_SEC = 0.85f
        private const val MARQUEE_SPEED_DP_PER_SEC = 28f
    }
}
