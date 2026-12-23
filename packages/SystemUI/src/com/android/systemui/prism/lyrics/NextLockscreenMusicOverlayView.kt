// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism.lyrics

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Complete, hook-free native Lockscreen Music & Live Lyrics overlay for NEXTAOSP.
 *
 * Delivers an immersive music-lockscreen visual experience:
 * - Soft dual-tone album-art ambient glow backdrop (auto-disabled on AOD).
 * - Seamless switching between Full Synced Lyrics mode, Large Artwork Hero mode,
 *   and Notification-Safe Compact Pill mode (prevents overlap with notifications & UDFPS).
 * - Adjustable top/bottom vertical layout margins via `Settings.Secure`.
 * - Integrated track header, translation/mode toggle, scrubber, and media transport controls.
 */
class NextLockscreenMusicOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private var repository: NextLyricsRepository? = null
    private var scope: CoroutineScope? = null
    private var collectorJob: Job? = null

    private var currentState = NextLyricsState()
    private var currentConfig = NextLyricsConfig()
    private var keyguardShowing = false
    private var dozing = false
    private var shadeExpansion = 0f
    private var compactForNotifications = false
    private var userExpandedLyrics = true
    private var scrubbing = false

    // Ambient background paint
    private val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var ambientShaderW = -1
    private var ambientShaderH = -1
    private var ambientPrimary = NextLyricsPalette.DEFAULT.primaryColor
    private var ambientSecondary = NextLyricsPalette.DEFAULT.secondaryColor

    // Main immersive container
    private val immersiveContainer: LinearLayout
    private val headerRow: LinearLayout
    private val smallArtworkView: ImageView
    private val titleView: TextView
    private val artistView: TextView
    private val modeToggleChip: TextView

    // Hero artwork section (shown in ARTWORK_FIRST or when user taps artwork toggle)
    private val heroArtworkCard: FrameLayout
    private val heroArtworkView: ImageView

    // Synced lyrics canvas
    private val lyricsCanvas: NextLockscreenLyricsCanvasView

    // Playback progress & controls bar
    private val controlsContainer: LinearLayout
    private val progressBar: SeekBar
    private val prevButton: TextView
    private val playPauseButton: TextView
    private val nextButton: TextView

    // Compact notification-safe pill
    private val compactPill: LinearLayout
    private val compactArtView: ImageView
    private val compactLyricText: TextView
    private val compactPlayButton: TextView

    private val progressTicker = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || !isShown || dozing || !currentState.isPlaying) return
            updateProgressBar()
            postDelayed(this, 500L)
        }
    }

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false

        // --- Immersive container ---
        immersiveContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(12), dp(24), dp(12))
        }

        // Header row: [Artwork 48dp] [Title / Artist] [Mode chip]
        headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(14))
        }
        smallArtworkView = createRoundedArtworkView(dp(48), dp(12)).apply {
            setOnClickListener { toggleLyricsArtworkMode() }
        }
        val titleColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(10), 0)
        }
        titleView = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        artistView = TextView(context).apply {
            setTextColor(Color.argb(185, 255, 255, 255))
            textSize = 12.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleColumn.addView(titleView)
        titleColumn.addView(artistView)

        modeToggleChip = TextView(context).apply {
            text = "词"
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = pillBackground(Color.argb(46, 255, 255, 255), dp(16).toFloat())
            setOnClickListener { toggleLyricsArtworkMode() }
        }

        headerRow.addView(smallArtworkView, LinearLayout.LayoutParams(dp(48), dp(48)))
        headerRow.addView(titleColumn, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(modeToggleChip, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        // Large hero artwork
        heroArtworkCard = FrameLayout(context).apply {
            visibility = GONE
            setPadding(0, dp(6), 0, dp(14))
        }
        heroArtworkView = createRoundedArtworkView(dp(220), dp(24)).apply {
            setOnClickListener { toggleLyricsArtworkMode() }
        }
        heroArtworkCard.addView(
            heroArtworkView,
            LayoutParams(dp(220), dp(220), Gravity.CENTER),
        )

        // Multi-line Canvas lyrics
        lyricsCanvas = NextLockscreenLyricsCanvasView(context).apply {
            setPadding(dp(8), dp(4), dp(8), dp(4))
            onLineTapped = { line ->
                repository?.seekTo(line.startMs)
            }
            onEmptyTapped = {
                toggleLyricsArtworkMode()
            }
        }

        // Scrubber + minimal playback transport controls
        controlsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        progressBar = SeekBar(context).apply {
            max = 1000
            splitTrack = false
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = Unit
                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    scrubbing = true
                }
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    scrubbing = false
                    val dur = currentState.track?.durationMs ?: 0L
                    if (dur > 0L && seekBar != null) {
                        val targetMs = (dur * seekBar.progress) / 1000L
                        repository?.seekTo(targetMs)
                    }
                }
            })
        }

        val transportRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        prevButton = createTransportButton("⏮", 18f) { repository?.skipToPrevious() }
        playPauseButton = createTransportButton("▶", 20f, isPrimary = true) { repository?.togglePlayPause() }
        nextButton = createTransportButton("⏭", 18f) { repository?.skipToNext() }

        transportRow.addView(prevButton, LinearLayout.LayoutParams(dp(44), dp(44)))
        transportRow.addView(
            playPauseButton,
            LinearLayout.LayoutParams(dp(52), dp(52)).apply {
                marginStart = dp(24)
                marginEnd = dp(24)
            },
        )
        transportRow.addView(nextButton, LinearLayout.LayoutParams(dp(44), dp(44)))

        controlsContainer.addView(
            progressBar,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        controlsContainer.addView(
            transportRow,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
        )

        immersiveContainer.addView(
            headerRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        immersiveContainer.addView(
            heroArtworkCard,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        immersiveContainer.addView(
            lyricsCanvas,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f),
        )
        immersiveContainer.addView(
            controlsContainer,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )

        // --- Compact notification-safe pill ---
        compactPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = pillBackground(Color.argb(120, 20, 24, 34), dp(22).toFloat())
            visibility = GONE
            setOnClickListener {
                compactForNotifications = false
                userExpandedLyrics = true
                updateLayoutState()
            }
        }
        compactArtView = createRoundedArtworkView(dp(30), dp(8))
        compactLyricText = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), 0, dp(10), 0)
        }
        compactPlayButton = TextView(context).apply {
            text = "▶"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            setOnClickListener { repository?.togglePlayPause() }
        }
        compactPill.addView(compactArtView, LinearLayout.LayoutParams(dp(30), dp(30)))
        compactPill.addView(compactLyricText, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        compactPill.addView(compactPlayButton, LinearLayout.LayoutParams(dp(32), dp(32)))

        addView(
            immersiveContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        addView(
            compactPill,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
                marginStart = dp(20)
                marginEnd = dp(20)
            },
        )

        visibility = GONE
    }

    fun attachRepository(repo: NextLyricsRepository) {
        if (repository === repo && collectorJob != null) return
        repository = repo
        if (isAttachedToWindow) {
            startCollecting(repo)
        }
    }

    fun setKeyguardShowing(showing: Boolean) {
        if (keyguardShowing == showing) return
        keyguardShowing = showing
        updateLayoutState()
    }

    fun setDozing(isDozing: Boolean) {
        if (dozing == isDozing) return
        dozing = isDozing
        lyricsCanvas.setDozing(isDozing)
        updateLayoutState()
        invalidate()
    }

    fun setShadeExpansion(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        if (shadeExpansion == clamped) return
        shadeExpansion = clamped
        alpha = (1f - clamped * 1.6f).coerceIn(0f, 1f)
    }

    fun setCompactForNotifications(compact: Boolean) {
        if (compactForNotifications == compact) return
        compactForNotifications = compact
        updateLayoutState()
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
        removeCallbacks(progressTicker)
        collectorJob?.cancel()
        collectorJob = null
        scope?.cancel()
        scope = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (dozing || !currentConfig.artworkAmbientEnabled || !shouldShowOverlay()) return
        if (compactForNotifications || currentConfig.lockscreenMode == LockscreenLyricsMode.COMPACT_ONLY) return

        val intensity = currentConfig.ambientIntensityPercent / 100f
        if (intensity <= 0.01f) return

        ensureAmbientShader()
        ambientPaint.alpha = (intensity * 195f).toInt().coerceIn(0, 220)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), ambientPaint)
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
        val modeChanged = currentConfig.lockscreenMode != cfg.lockscreenMode
        currentState = st
        currentConfig = cfg

        if (modeChanged) {
            userExpandedLyrics = cfg.lockscreenMode != LockscreenLyricsMode.ARTWORK_FIRST
        }

        // Track metadata
        val track = st.track
        titleView.text = track?.title.orEmpty()
        artistView.text = track?.artist.orEmpty()
        bindArtwork(track?.artwork)

        val playGlyph = if (st.isPlaying) "⏸" else "▶"
        playPauseButton.text = playGlyph
        compactPlayButton.text = playGlyph

        // Palette ambient colors
        if (ambientPrimary != st.palette.primaryColor || ambientSecondary != st.palette.secondaryColor) {
            ambientPrimary = st.palette.primaryColor
            ambientSecondary = st.palette.secondaryColor
            ambientShaderW = -1
            invalidate()
        }

        // Bind Canvas
        val repo = repository
        if (repo != null) {
            lyricsCanvas.bind(st, cfg) { repo.currentPositionMs() }
        }

        // Compact lyric preview text
        val cursor = st.document.resolveCursor(repo?.currentPositionMs() ?: st.positionMs)
        compactLyricText.text = cursor?.line?.text
            ?.ifBlank { track?.title.orEmpty() }
            ?: track?.title.orEmpty()

        updateMargins(cfg)
        updateProgressBar()
        updateLayoutState()
    }

    private fun updateLayoutState() {
        val visible = shouldShowOverlay()
        visibility = if (visible) VISIBLE else GONE
        if (!visible) {
            removeCallbacks(progressTicker)
            return
        }

        val useCompact = !dozing &&
            (compactForNotifications || currentConfig.lockscreenMode == LockscreenLyricsMode.COMPACT_ONLY)

        if (useCompact) {
            immersiveContainer.visibility = GONE
            compactPill.visibility = VISIBLE
            removeCallbacks(progressTicker)
            invalidate()
            return
        }

        compactPill.visibility = GONE
        immersiveContainer.visibility = VISIBLE

        if (dozing) {
            headerRow.visibility = GONE
            heroArtworkCard.visibility = GONE
            controlsContainer.visibility = GONE
            lyricsCanvas.visibility = if (currentState.hasLyrics && currentConfig.aodMode != AodLyricsMode.HIDE) {
                VISIBLE
            } else {
                GONE
            }
            lyricsCanvas.setCompactTwoLineMode(false)
            removeCallbacks(progressTicker)
            invalidate()
            return
        }

        headerRow.visibility = VISIBLE
        controlsContainer.visibility = VISIBLE

        val showLyricsFull = when (currentConfig.lockscreenMode) {
            LockscreenLyricsMode.LYRICS_FIRST -> currentState.hasLyrics
            LockscreenLyricsMode.ARTWORK_FIRST -> userExpandedLyrics && currentState.hasLyrics
            LockscreenLyricsMode.IMMERSIVE_AUTO -> userExpandedLyrics && currentState.hasLyrics
            LockscreenLyricsMode.COMPACT_ONLY -> false
        }

        if (showLyricsFull) {
            heroArtworkCard.visibility = GONE
            lyricsCanvas.visibility = VISIBLE
            lyricsCanvas.setCompactTwoLineMode(false)
            modeToggleChip.text = "封"
        } else {
            heroArtworkCard.visibility = VISIBLE
            lyricsCanvas.visibility = if (currentState.hasLyrics) VISIBLE else GONE
            lyricsCanvas.setCompactTwoLineMode(true)
            modeToggleChip.text = "词"
        }

        modeToggleChip.visibility = if (currentState.hasLyrics) VISIBLE else GONE

        removeCallbacks(progressTicker)
        if (currentState.isPlaying) {
            postDelayed(progressTicker, 500L)
        }
        invalidate()
    }

    private fun shouldShowOverlay(): Boolean {
        if (!currentConfig.effectiveLockscreenEnabled) return false
        if (!keyguardShowing) return false
        if (!currentState.hasActiveSession) return false
        if (dozing && currentConfig.aodMode == AodLyricsMode.HIDE) return false
        if (dozing && !currentState.hasLyrics) return false
        return currentState.hasLyrics || currentState.track?.artwork != null
    }

    private fun toggleLyricsArtworkMode() {
        if (!currentState.hasLyrics) return
        userExpandedLyrics = !userExpandedLyrics
        updateLayoutState()
    }

    private fun updateMargins(cfg: NextLyricsConfig) {
        val topPx = dp(cfg.lockscreenTopMarginDp)
        val bottomPx = dp(cfg.lockscreenBottomMarginDp)
        val lp = immersiveContainer.layoutParams as? LayoutParams
        if (lp != null && (lp.topMargin != topPx || lp.bottomMargin != bottomPx)) {
            lp.topMargin = topPx
            lp.bottomMargin = bottomPx
            immersiveContainer.layoutParams = lp
        }
        val pillLp = compactPill.layoutParams as? LayoutParams
        if (pillLp != null && pillLp.topMargin != topPx) {
            pillLp.topMargin = topPx
            compactPill.layoutParams = pillLp
        }
    }

    private fun updateProgressBar() {
        if (scrubbing) return
        val dur = currentState.track?.durationMs ?: 0L
        if (dur <= 0L) {
            progressBar.visibility = GONE
            return
        }
        progressBar.visibility = VISIBLE
        val pos = repository?.currentPositionMs() ?: currentState.positionMs
        progressBar.progress = ((pos.coerceIn(0L, dur) * 1000L) / dur).toInt()
    }

    private fun bindArtwork(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) {
            smallArtworkView.setImageBitmap(bitmap)
            heroArtworkView.setImageBitmap(bitmap)
            compactArtView.setImageBitmap(bitmap)
            smallArtworkView.visibility = VISIBLE
            compactArtView.visibility = VISIBLE
        } else {
            smallArtworkView.setImageDrawable(null)
            heroArtworkView.setImageDrawable(null)
            compactArtView.setImageDrawable(null)
            smallArtworkView.visibility = GONE
            compactArtView.visibility = GONE
        }
    }

    private fun ensureAmbientShader() {
        if (ambientShaderW == width && ambientShaderH == height && ambientPaint.shader != null) return
        if (width <= 0 || height <= 0) return
        ambientShaderW = width
        ambientShaderH = height
        ambientPaint.shader = RadialGradient(
            width * 0.5f,
            height * 0.36f,
            maxOf(width, height) * 0.78f,
            intArrayOf(ambientPrimary, ambientSecondary, Color.argb(210, 6, 8, 14)),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    private fun createRoundedArtworkView(sizePx: Int, radiusPx: Int): ImageView {
        return ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radiusPx.toFloat())
                }
            }
            minimumWidth = sizePx
            minimumHeight = sizePx
            background = pillBackground(Color.argb(40, 255, 255, 255), radiusPx.toFloat())
        }
    }

    private fun createTransportButton(
        symbol: String,
        textSp: Float,
        isPrimary: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        return TextView(context).apply {
            text = symbol
            setTextColor(Color.WHITE)
            textSize = textSp
            gravity = Gravity.CENTER
            background = pillBackground(
                if (isPrimary) Color.argb(66, 255, 255, 255) else Color.argb(30, 255, 255, 255),
                dp(26).toFloat(),
            )
            setOnClickListener { onClick() }
        }
    }

    private fun pillBackground(color: Int, cornerRadiusPx: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = cornerRadiusPx
        }
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}
