// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism.lyrics

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * High-FPS native Canvas lyric viewport for NEXTAOSP lockscreen & AOD.
 *
 * Features:
 * - Critically-damped spring scrolling between timed lines ([LyricSpringValue]).
 * - Word-by-word sweep fill with subtle character lift and cover-colored glow.
 * - Optional bilingual translation sub-lines and duet left/right alignment.
 * - Top/bottom alpha fade mask and tap-to-seek on timed lines.
 * - Power-safe: halts Choreographer ticks when paused + settled, detached, hidden, or in AOD.
 */
class NextLockscreenLyricsCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var onLineTapped: ((line: NextLyricLine) -> Unit)? = null
    var onEmptyTapped: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    private var state: NextLyricsState = NextLyricsState()
    private var config: NextLyricsConfig = NextLyricsConfig()
    private var positionProvider: (() -> Long)? = null
    private var dozing: Boolean = false
    private var compactTwoLineMode: Boolean = false

    private val scrollSpring = LyricSpringValue(0f, stiffness = 210f, dampingRatio = 0.88f)
    private var lastFrameNanos = 0L
    private var choreoScheduled = false

    private val primaryPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val activeHighlightPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val translationPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 255, 255, 255)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }

    private data class MeasuredBlock(
        val index: Int,
        val line: NextLyricLine,
        val primaryLayout: StaticLayout,
        val translationLayout: StaticLayout?,
        val topY: Float,
        val height: Float,
        val centerY: Float,
    )

    private var measuredBlocks: List<MeasuredBlock> = emptyList()
    private var measuredWidthUsed: Int = -1
    private var measuredDocKey: String = ""
    private var measuredDocHash: Int = 0
    private var measuredFontScale: Int = -1
    private var measuredTranslationFlag: Boolean = true
    private var measuredDuetFlag: Boolean = true

    private var lastRenderedLineIndex: Int = -1
    private var lastTouchDownY: Float = 0f
    private var lastTouchDownTime: Long = 0L
    private var aodBurnInStep: Int = 0

    // Cached fade shader rebuilt when height changes.
    private var fadeShaderHeight: Int = -1
    private var fadeShader: LinearGradient? = null

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        choreoScheduled = false
        val dt = if (lastFrameNanos == 0L) {
            1f / 60f
        } else {
            ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        }
        lastFrameNanos = frameTimeNanos

        val moving = scrollSpring.step(dt)
        invalidate()

        if (shouldRunChoreographer(moving)) {
            scheduleFrame()
        } else {
            lastFrameNanos = 0L
        }
    }

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun bind(
        newState: NextLyricsState,
        newConfig: NextLyricsConfig,
        clockProvider: () -> Long,
    ) {
        val docChanged = state.document !== newState.document ||
            state.track?.identityKey != newState.track?.identityKey
        state = newState
        config = newConfig
        positionProvider = clockProvider

        if (docChanged) {
            lastRenderedLineIndex = -1
            aodBurnInStep = (aodBurnInStep + 1) % 7
            rebuildLayoutsIfNeeded(force = true)
        }
        invalidate()
        maybeStartChoreographer()
    }

    fun setDozing(isDozing: Boolean) {
        if (dozing == isDozing) return
        dozing = isDozing
        if (dozing) {
            stopChoreographer()
        } else {
            maybeStartChoreographer()
        }
        invalidate()
    }

    fun setCompactTwoLineMode(compact: Boolean) {
        if (compactTwoLineMode == compact) return
        compactTwoLineMode = compact
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        maybeStartChoreographer()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopChoreographer()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) {
            maybeStartChoreographer()
        } else {
            stopChoreographer()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildLayoutsIfNeeded(force = true)
        fadeShaderHeight = -1
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (dozing || !state.hasLyrics) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchDownY = event.y
                lastTouchDownTime = SystemClock.uptimeMillis()
                return true
            }
            MotionEvent.ACTION_UP -> {
                val dy = abs(event.y - lastTouchDownY)
                val dt = SystemClock.uptimeMillis() - lastTouchDownTime
                if (dy < 16f * density && dt < 350L) {
                    val tapped = findTappedLine(event.y)
                    if (tapped != null && state.document.isTimed) {
                        onLineTapped?.invoke(tapped)
                    } else {
                        onEmptyTapped?.invoke()
                    }
                    performClick()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        if (!state.hasLyrics) return

        rebuildLayoutsIfNeeded(force = false)
        if (measuredBlocks.isEmpty()) return

        val posMs = positionProvider?.invoke() ?: state.positionMs
        val cursor = state.document.resolveCursor(posMs)

        if (dozing) {
            drawAodMinimal(canvas, w, h, cursor)
            return
        }

        if (compactTwoLineMode) {
            drawCompactTeaser(canvas, w, h, cursor)
            return
        }

        val activeIdx = (cursor?.lineIndex ?: 0).coerceIn(0, measuredBlocks.lastIndex)
        val activeBlock = measuredBlocks[activeIdx]

        // Update spring target when active line changes.
        val focusY = h * 0.40f
        val targetScroll = activeBlock.centerY - focusY
        if (lastRenderedLineIndex < 0) {
            scrollSpring.snapTo(targetScroll)
        } else if (lastRenderedLineIndex != activeIdx) {
            scrollSpring.animateTo(targetScroll)
            maybeStartChoreographer()
        }
        lastRenderedLineIndex = activeIdx

        val scrollOffset = scrollSpring.value
        val padStart = paddingStart.toFloat()

        val saveCount = canvas.saveLayer(0f, 0f, w.toFloat(), h.toFloat(), null)
        try {
            for (block in measuredBlocks) {
                val drawTop = block.topY - scrollOffset
                val drawBottom = drawTop + block.height
                if (drawBottom < -40f * density || drawTop > h + 40f * density) continue

                val isActive = block.index == activeIdx
                val distFromFocus = abs((drawTop + block.height * 0.5f) - focusY) / max(1f, h * 0.55f)
                val baseAlpha = when {
                    isActive -> 1.0f
                    block.index < activeIdx -> (0.36f - distFromFocus * 0.14f).coerceIn(0.14f, 0.38f)
                    else -> (0.50f - distFromFocus * 0.18f).coerceIn(0.18f, 0.52f)
                }
                val scale = if (isActive) 1.04f else (1.0f - (distFromFocus * 0.05f).coerceIn(0f, 0.06f))

                canvas.save()
                val pivotX = when (effectiveSide(block.line)) {
                    LyricSide.LEFT -> padStart
                    LyricSide.RIGHT -> w - paddingEnd.toFloat()
                    LyricSide.CENTER -> w * 0.5f
                }
                val pivotY = drawTop + block.height * 0.5f
                canvas.scale(scale, scale, pivotX, pivotY)
                canvas.translate(padStart, drawTop)

                if (isActive && cursor != null) {
                    drawActivePrimaryLine(canvas, block, cursor)
                } else {
                    primaryPaint.clearShadowLayer()
                    primaryPaint.color = Color.argb((baseAlpha * 255f).roundToInt(), 255, 255, 255)
                    block.primaryLayout.draw(canvas)
                }

                val transLayout = block.translationLayout
                if (transLayout != null) {
                    canvas.translate(0f, block.primaryLayout.height + 4f * density)
                    val transAlpha = if (isActive) 0.80f else baseAlpha * 0.82f
                    translationPaint.color = Color.argb((transAlpha * 255f).roundToInt(), 255, 255, 255)
                    transLayout.draw(canvas)
                }

                canvas.restore()
            }

            // Apply smooth vertical fade-out mask at top and bottom edges.
            ensureFadeShader(h)
            maskPaint.shader = fadeShader
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), maskPaint)
        } finally {
            canvas.restoreToCount(saveCount)
        }
    }

    private fun drawActivePrimaryLine(
        canvas: Canvas,
        block: MeasuredBlock,
        cursor: ActiveLyricCursor,
    ) {
        val layout = block.primaryLayout
        val accent = state.palette.accentColor
        val glow = state.palette.glowColor
        val useWordSweep = config.wordByWordEnabled &&
            (cursor.line.hasWordTiming || state.document.isTimed)

        if (!useWordSweep) {
            activeHighlightPaint.color = accent
            activeHighlightPaint.setShadowLayer(12f * density, 0f, 0f, glow)
            layout.draw(canvas)
            activeHighlightPaint.clearShadowLayer()
            return
        }

        // Compute normalized character progress across the active line.
        val lineText = cursor.line.text
        val charProgress: Float = if (cursor.line.hasWordTiming && cursor.activeWordIndex >= 0) {
            var charsBefore = 0
            val words = cursor.line.words
            for (i in 0 until minOf(cursor.activeWordIndex, words.size)) {
                charsBefore += words[i].text.length
            }
            val currentWordLen = words.getOrNull(cursor.activeWordIndex)?.text?.length ?: 0
            val totalChars = max(1, lineText.length)
            ((charsBefore + currentWordLen * cursor.activeWordProgress) / totalChars.toFloat())
                .coerceIn(0f, 1f)
        } else {
            cursor.lineProgress.coerceIn(0f, 1f)
        }

        // Base dim pass for unsung portion of the active line.
        primaryPaint.clearShadowLayer()
        primaryPaint.color = Color.argb(122, 255, 255, 255)
        layout.draw(canvas)

        // Highlight pass clipped per visual text line for crisp left-to-right karaoke fill.
        val totalLineChars = max(1, lineText.length)
        val sungCharFloat = charProgress * totalLineChars

        activeHighlightPaint.color = accent
        activeHighlightPaint.setShadowLayer(10f * density, 0f, 0f, glow)

        for (visualLine in 0 until layout.lineCount) {
            val lStart = layout.getLineStart(visualLine)
            val lEnd = layout.getLineEnd(visualLine)
            if (sungCharFloat <= lStart) break

            val top = layout.getLineTop(visualLine).toFloat() - 2f * density
            val bottom = layout.getLineBottom(visualLine).toFloat() + 4f * density
            val left = layout.getLineLeft(visualLine)
            val right = layout.getLineRight(visualLine)

            val clipRight = if (sungCharFloat >= lEnd) {
                right + 12f * density
            } else {
                val frac = ((sungCharFloat - lStart) / max(1, lEnd - lStart).toFloat()).coerceIn(0f, 1f)
                left + (right - left) * frac
            }

            canvas.save()
            // Subtle upward float (1.5dp) on the actively sung segment.
            canvas.translate(0f, -1.5f * density)
            canvas.clipRect(left - 8f * density, top, clipRight, bottom)
            // Swap paint on StaticLayout safely by redrawing the clipped line text directly.
            val textSlice = layout.text.subSequence(lStart, lEnd).toString()
            val baseline = layout.getLineBaseline(visualLine).toFloat()
            canvas.drawText(textSlice, left, baseline, activeHighlightPaint)
            canvas.restore()
        }

        activeHighlightPaint.clearShadowLayer()
    }

    private fun drawCompactTeaser(
        canvas: Canvas,
        w: Int,
        h: Int,
        cursor: ActiveLyricCursor?,
    ) {
        val activeIdx = (cursor?.lineIndex ?: 0).coerceIn(0, measuredBlocks.lastIndex)
        val activeBlock = measuredBlocks[activeIdx]
        val padStart = paddingStart.toFloat()

        canvas.save()
        val y = ((h - activeBlock.height) * 0.5f).coerceAtLeast(0f)
        canvas.translate(padStart, y)
        if (cursor != null) {
            drawActivePrimaryLine(canvas, activeBlock, cursor)
        } else {
            primaryPaint.clearShadowLayer()
            primaryPaint.color = Color.WHITE
            activeBlock.primaryLayout.draw(canvas)
        }
        activeBlock.translationLayout?.let { tl ->
            canvas.translate(0f, activeBlock.primaryLayout.height + 3f * density)
            translationPaint.color = Color.argb(180, 255, 255, 255)
            tl.draw(canvas)
        }
        canvas.restore()
    }

    private fun drawAodMinimal(
        canvas: Canvas,
        w: Int,
        h: Int,
        cursor: ActiveLyricCursor?,
    ) {
        if (config.aodMode == AodLyricsMode.HIDE) return
        val activeIdx = (cursor?.lineIndex ?: 0).coerceIn(0, measuredBlocks.lastIndex)
        val block = measuredBlocks[activeIdx]
        val burnInOffsetY = ((aodBurnInStep - 3) * 3f) * density
        val y = ((h - block.primaryLayout.height) * 0.5f + burnInOffsetY)
            .coerceIn(0f, max(0f, h - block.primaryLayout.height.toFloat()))

        canvas.save()
        canvas.translate(paddingStart.toFloat(), y)
        primaryPaint.clearShadowLayer()
        primaryPaint.color = Color.argb(175, 235, 240, 255)
        block.primaryLayout.draw(canvas)
        canvas.restore()
    }

    private fun rebuildLayoutsIfNeeded(force: Boolean) {
        val availWidth = (width - paddingStart - paddingEnd).coerceAtLeast(0)
        if (availWidth <= 0) return

        val doc = state.document
        val docHash = System.identityHashCode(doc)
        if (!force &&
            availWidth == measuredWidthUsed &&
            doc.trackKey == measuredDocKey &&
            docHash == measuredDocHash &&
            config.fontScalePercent == measuredFontScale &&
            config.translationEnabled == measuredTranslationFlag &&
            config.duetAlignmentEnabled == measuredDuetFlag
        ) {
            return
        }

        measuredWidthUsed = availWidth
        measuredDocKey = doc.trackKey
        measuredDocHash = docHash
        measuredFontScale = config.fontScalePercent
        measuredTranslationFlag = config.translationEnabled
        measuredDuetFlag = config.duetAlignmentEnabled

        val scale = config.fontScalePercent / 100f
        primaryPaint.textSize = 22f * scaledDensity * scale
        activeHighlightPaint.textSize = primaryPaint.textSize
        translationPaint.textSize = 14.5f * scaledDensity * scale

        val lineGap = 20f * density
        var y = 0f
        val blocks = ArrayList<MeasuredBlock>(doc.lines.size)

        for (i in doc.lines.indices) {
            val line = doc.lines[i]
            val alignment = when (effectiveSide(line)) {
                LyricSide.LEFT -> Layout.Alignment.ALIGN_NORMAL
                LyricSide.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
                LyricSide.CENTER -> Layout.Alignment.ALIGN_CENTER
            }
            val primaryLayout = StaticLayout.Builder.obtain(
                line.text, 0, line.text.length, primaryPaint, availWidth
            )
                .setAlignment(alignment)
                .setIncludePad(false)
                .setLineSpacing(2f * density, 1.08f)
                .build()

            val transText = if (config.translationEnabled) line.translation else null
            val transLayout = if (!transText.isNullOrBlank()) {
                StaticLayout.Builder.obtain(
                    transText, 0, transText.length, translationPaint, availWidth
                )
                    .setAlignment(alignment)
                    .setIncludePad(false)
                    .setLineSpacing(1f * density, 1.05f)
                    .build()
            } else {
                null
            }

            val totalH = primaryLayout.height +
                (if (transLayout != null) (4f * density + transLayout.height) else 0f)
            blocks.add(
                MeasuredBlock(
                    index = i,
                    line = line,
                    primaryLayout = primaryLayout,
                    translationLayout = transLayout,
                    topY = y,
                    height = totalH,
                    centerY = y + totalH * 0.5f,
                )
            )
            y += totalH + lineGap
        }
        measuredBlocks = blocks
    }

    private fun effectiveSide(line: NextLyricLine): LyricSide {
        return if (config.duetAlignmentEnabled) line.side else LyricSide.CENTER
    }

    private fun findTappedLine(touchY: Float): NextLyricLine? {
        if (measuredBlocks.isEmpty()) return null
        val contentY = touchY + scrollSpring.value
        val hitSlop = 10f * density
        for (b in measuredBlocks) {
            if (contentY >= b.topY - hitSlop && contentY <= b.topY + b.height + hitSlop) {
                return b.line
            }
        }
        return null
    }

    private fun ensureFadeShader(h: Int) {
        if (fadeShaderHeight == h && fadeShader != null) return
        fadeShaderHeight = h
        fadeShader = LinearGradient(
            0f,
            0f,
            0f,
            h.toFloat(),
            intArrayOf(
                Color.TRANSPARENT,
                Color.WHITE,
                Color.WHITE,
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.14f, 0.84f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    private fun shouldRunChoreographer(springMoving: Boolean): Boolean {
        if (!isAttachedToWindow || !isShown || dozing || !state.hasLyrics) return false
        if (springMoving) return true
        return state.isPlaying && (state.document.isTimed || state.document.hasWordTiming)
    }

    private fun maybeStartChoreographer() {
        if (choreoScheduled) return
        if (shouldRunChoreographer(!scrollSpring.isSettled)) {
            scheduleFrame()
        }
    }

    private fun scheduleFrame() {
        if (choreoScheduled) return
        choreoScheduled = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun stopChoreographer() {
        if (choreoScheduled) {
            Choreographer.getInstance().removeFrameCallback(frameCallback)
            choreoScheduled = false
        }
        lastFrameNanos = 0L
    }
}
