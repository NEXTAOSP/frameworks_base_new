// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism.lyrics

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import com.android.systemui.Dumpable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.PrintWriter
import java.security.MessageDigest
import javax.inject.Inject

/**
 * Central, hook-free lyrics & media playback state hub for NEXTAOSP SystemUI.
 *
 * Aggregates three native, zero-hook lyric channels in priority order:
 * 1. Open broadcast protocol ([NextLyricsContract]) — timed LRC/YRC/QRC/TTML/JSON or live lines.
 * 2. Standard notification ticker lyrics (`Notification.tickerText` / `FLAG_ALWAYS_SHOW_TICKER`),
 *    giving out-of-the-box compatibility with mainstream Chinese & global music players.
 * 3. Bluetooth/car live-lyric title extraction via [LiveLyricIdentityGuard].
 *
 * Exposes a single immutable [state] [StateFlow] and a lock-free-friendly [currentPositionMs]
 * query backed by [PlaybackClockSynchronizer] for both Lockscreen and Status Bar renderers.
 */
@SysUISingleton
class NextLyricsRepository @Inject constructor(
    private val context: Context,
    @Main private val mainHandler: Handler,
    @Background private val bgHandler: Handler,
) : Dumpable {

    private val settingsController = NextLyricsSettingsController(context, mainHandler)
    val config: StateFlow<NextLyricsConfig> = settingsController.config

    private val _state = MutableStateFlow(NextLyricsState())
    val state: StateFlow<NextLyricsState> = _state.asStateFlow()

    private val clock = PlaybackClockSynchronizer()

    private var mediaSessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null
    private var started = false
    private var receiverRegistered = false

    // Latest parsed document per package so track switches or late protocol arrivals stay consistent.
    private val protocolDocsByPkg = LinkedHashMap<String, NextLyricDocument>()
    private val tickerLineByPkg = LinkedHashMap<String, Pair<String, Long>>()

    // Keep track of last artwork bitmap identity to avoid redundant background palette extraction.
    private var lastPaletteTrackKey: String = ""
    private var lastPaletteBitmapHash: Int = 0

    private val sessionListListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        mainHandler.post { onActiveSessionsChanged(controllers.orEmpty()) }
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            val ctrl = activeController ?: return
            mainHandler.post { handleControllerMetadata(ctrl, metadata) }
        }

        override fun onPlaybackStateChanged(playbackState: PlaybackState?) {
            val ctrl = activeController ?: return
            mainHandler.post { handleControllerPlaybackState(ctrl, playbackState) }
        }

        override fun onSessionDestroyed() {
            mainHandler.post {
                detachController()
                refreshSessions()
            }
        }
    }

    private val protocolReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            when (intent.action) {
                NextLyricsContract.ACTION_UPDATE -> handleProtocolUpdate(intent)
                NextLyricsContract.ACTION_CLEAR -> handleProtocolClear(intent)
            }
        }
    }

    fun start() {
        if (started) return
        started = true
        settingsController.start()
        registerProtocolReceiver()
        attachMediaSessionManager()
        Log.i(TAG, "NextLyricsRepository started")
    }

    fun stop() {
        if (!started) return
        started = false
        settingsController.stop()
        detachController()
        runCatching {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionListListener)
        }
        mediaSessionManager = null
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(protocolReceiver) }
            receiverRegistered = false
        }
        clock.clear()
        _state.value = NextLyricsState()
    }

    /** Returns the continuously interpolated and slew-smoothed playback position in ms. */
    fun currentPositionMs(): Long = clock.currentPositionMs()

    /** Sends standard transport controls to the currently active media session. */
    fun togglePlayPause() {
        val ctrl = activeController ?: return
        val playing = isPlaybackStatePlaying(ctrl.playbackState)
        runCatching {
            if (playing) ctrl.transportControls.pause() else ctrl.transportControls.play()
        }
    }

    fun skipToNext() {
        runCatching { activeController?.transportControls?.skipToNext() }
    }

    fun skipToPrevious() {
        runCatching { activeController?.transportControls?.skipToPrevious() }
    }

    fun seekTo(positionMs: Long) {
        val ctrl = activeController ?: return
        val clamped = positionMs.coerceAtLeast(0L)
        runCatching {
            ctrl.transportControls.seekTo(clamped)
            val current = _state.value
            val key = current.track?.identityKey.orEmpty()
            if (key.isNotEmpty()) {
                clock.update(
                    trackKey = key,
                    reportedPositionMs = clamped,
                    playing = current.isPlaying,
                    playbackSpeed = current.playbackSpeed,
                )
            }
        }
    }

    /**
     * Native notification hook-point for SystemUI's NotificationListener / NotificationCollection.
     * Supports standard `FLAG_ALWAYS_SHOW_TICKER` (0x01000000) and music-app `tickerText` lyrics
     * without Xposed or app hooking.
     */
    fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val cfg = settingsController.config.value
        if (!cfg.masterEnabled || !cfg.notificationTickerEnabled) return
        val pkg = sbn.packageName ?: return
        if (!cfg.isPackageAllowed(pkg)) return

        val notif = sbn.notification ?: return
        val hasTickerFlag = (notif.flags and FLAG_ALWAYS_SHOW_TICKER) != 0 ||
            (notif.flags and FLAG_ONLY_UPDATE_TICKER) != 0
        val ticker = notif.tickerText?.toString()?.trim().orEmpty()

        // Accept either explicit lyric-ticker flag or ticker updates from the active media package.
        val isActivePkg = _state.value.track?.packageName.equals(pkg, ignoreCase = true)
        if (!hasTickerFlag && !isActivePkg) return

        mainHandler.post {
            if (ticker.isEmpty()) {
                if (hasTickerFlag) {
                    tickerLineByPkg.remove(pkg)
                    if (isActivePkg && _state.value.document.sourceType == LyricSourceType.NOTIFICATION_TICKER) {
                        rebindBestDocumentForActiveTrack()
                    }
                }
                return@post
            }

            // Ignore generic non-lyric ticker strings that merely repeat "Title - Artist".
            val currentTrack = _state.value.track
            if (currentTrack != null && looksLikeTrackAnnouncement(ticker, currentTrack)) {
                return@post
            }

            val now = SystemClock.elapsedRealtime()
            tickerLineByPkg[pkg] = ticker to now

            if (currentTrack != null && currentTrack.packageName.equals(pkg, ignoreCase = true)) {
                val activeDoc = _state.value.document
                // Never overwrite a richer timed or explicit protocol document with a ticker line.
                if (activeDoc.sourceType.priority <= LyricSourceType.NOTIFICATION_TICKER.priority &&
                    !activeDoc.isConfirmedNoLyric
                ) {
                    val tickerDoc = buildSingleLineDocument(
                        trackKey = currentTrack.identityKey,
                        text = ticker,
                        translation = null,
                        sourceType = LyricSourceType.NOTIFICATION_TICKER,
                        nowElapsedMs = now,
                    )
                    _state.value = _state.value.copy(document = tickerDoc)
                }
            }
        }
    }

    fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        mainHandler.post {
            tickerLineByPkg.remove(pkg)
            val current = _state.value
            if (current.track?.packageName.equals(pkg, ignoreCase = true) &&
                current.document.sourceType == LyricSourceType.NOTIFICATION_TICKER
            ) {
                rebindBestDocumentForActiveTrack()
            }
        }
    }

    private fun registerProtocolReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(NextLyricsContract.ACTION_UPDATE)
            addAction(NextLyricsContract.ACTION_CLEAR)
        }
        runCatching {
            context.registerReceiver(protocolReceiver, filter, Context.RECEIVER_EXPORTED)
            receiverRegistered = true
        }.onFailure { err ->
            Log.w(TAG, "Failed to register protocol receiver", err)
        }
    }

    private fun attachMediaSessionManager() {
        val mgr = context.getSystemService(MediaSessionManager::class.java) ?: return
        mediaSessionManager = mgr
        runCatching {
            mgr.addOnActiveSessionsChangedListener(sessionListListener, null, mainHandler)
        }.onFailure { err ->
            Log.w(TAG, "Unable to attach MediaSessionManager listener", err)
        }
        refreshSessions()
    }

    private fun refreshSessions() {
        val mgr = mediaSessionManager ?: return
        val list = runCatching { mgr.getActiveSessions(null) }.getOrElse { emptyList() }
        onActiveSessionsChanged(list)
    }

    private fun onActiveSessionsChanged(controllers: List<MediaController>) {
        val cfg = settingsController.config.value
        val candidates = controllers.filter { cfg.isPackageAllowed(it.packageName) }
        val chosen = selectPrimaryController(candidates)

        if (chosen == null) {
            detachController()
            clock.clear()
            _state.value = NextLyricsState()
            return
        }

        if (activeController?.sessionToken != chosen.sessionToken) {
            detachController()
            activeController = chosen
            runCatching { chosen.registerCallback(controllerCallback, mainHandler) }
        }
        handleControllerMetadata(chosen, chosen.metadata)
        handleControllerPlaybackState(chosen, chosen.playbackState)
    }

    private fun selectPrimaryController(controllers: List<MediaController>): MediaController? {
        if (controllers.isEmpty()) return null
        // 1. Prefer actively playing session.
        controllers.firstOrNull { isPlaybackStatePlaying(it.playbackState) }?.let { return it }
        // 2. Keep current active session if it is still paused/buffering.
        val currentToken = activeController?.sessionToken
        if (currentToken != null) {
            controllers.firstOrNull {
                it.sessionToken == currentToken && isPlaybackStateAlive(it.playbackState)
            }?.let { return it }
        }
        // 3. Fallback to first non-stopped session with metadata.
        return controllers.firstOrNull {
            isPlaybackStateAlive(it.playbackState) && it.metadata != null
        } ?: controllers.firstOrNull { it.metadata != null }
    }

    private fun detachController() {
        activeController?.let { ctrl ->
            runCatching { ctrl.unregisterCallback(controllerCallback) }
        }
        activeController = null
    }

    private fun handleControllerMetadata(controller: MediaController, metadata: MediaMetadata?) {
        val pkg = controller.packageName ?: return
        if (metadata == null) return

        val incoming = extractTrackInfo(pkg, metadata)
        val prevState = _state.value
        val resolution = LiveLyricIdentityGuard.resolve(
            previousTrack = prevState.track,
            incomingTrack = incoming,
            activeDocument = prevState.document,
        )

        val effectiveTrack = resolution.effectiveTrack
        val sameTrack = prevState.track?.identityKey == effectiveTrack.identityKey

        var nextDoc = if (sameTrack) {
            prevState.document
        } else {
            NextLyricDocument.EMPTY
        }

        // If Bluetooth/car live-lyric mode was detected and no higher-priority lyric is bound,
        // surface the extracted live line immediately.
        val extracted = resolution.extractedLiveLine
        if (!extracted.isNullOrBlank() &&
            nextDoc.sourceType.priority <= LyricSourceType.MEDIA_TITLE_FALLBACK.priority &&
            !nextDoc.isConfirmedNoLyric
        ) {
            nextDoc = buildSingleLineDocument(
                trackKey = effectiveTrack.identityKey,
                text = extracted,
                translation = null,
                sourceType = LyricSourceType.MEDIA_TITLE_FALLBACK,
                nowElapsedMs = SystemClock.elapsedRealtime(),
            )
        }

        // Check cached protocol doc or ticker doc for this track.
        if (!sameTrack || nextDoc.isEmpty) {
            nextDoc = resolveBestDocumentForTrack(effectiveTrack, nextDoc)
        }

        if (!sameTrack) {
            clock.reset(
                trackKey = effectiveTrack.identityKey,
                positionMs = 0L,
                playing = prevState.isPlaying,
                playbackSpeed = prevState.playbackSpeed,
            )
        }

        _state.value = prevState.copy(
            hasActiveSession = true,
            track = effectiveTrack,
            document = nextDoc,
        )

        maybeExtractPaletteAsync(effectiveTrack)
    }

    private fun handleControllerPlaybackState(controller: MediaController, playbackState: PlaybackState?) {
        val prevState = _state.value
        val track = prevState.track
        if (playbackState == null) return

        val playing = isPlaybackStatePlaying(playbackState)
        val speed = playbackState.playbackSpeed.takeIf { it.isFinite() && it > 0f } ?: 1f
        val now = SystemClock.elapsedRealtime()
        val extrapolatedPos = computeReportedPositionMs(playbackState, now)

        val key = track?.identityKey ?: controller.packageName.orEmpty()
        val smoothedPos = clock.update(
            trackKey = key,
            reportedPositionMs = extrapolatedPos,
            playing = playing,
            playbackSpeed = speed,
            nowElapsedMs = now,
        )

        _state.value = prevState.copy(
            hasActiveSession = true,
            isPlaying = playing,
            playbackSpeed = speed,
            positionMs = smoothedPos,
            updatedAtElapsedMs = now,
        )
    }

    private fun handleProtocolUpdate(intent: Intent) {
        val cfg = settingsController.config.value
        if (!cfg.masterEnabled) return
        val payload = NextLyricsContract.parseIntent(intent) ?: return
        if (!cfg.isPackageAllowed(payload.packageName)) return

        bgHandler.post {
            val now = SystemClock.elapsedRealtime()
            val payloadTrack = NextTrackInfo(
                packageName = payload.packageName,
                mediaId = payload.mediaId,
                title = payload.title,
                artist = payload.artist,
                album = payload.album,
                durationMs = payload.durationMs,
            )

            val doc = buildDocumentFromPayload(payload, payloadTrack.identityKey, cfg.stripOpeningCredits, now)
            mainHandler.post {
                applyProtocolDocument(payload, payloadTrack, doc, now)
            }
        }
    }

    private fun handleProtocolClear(intent: Intent) {
        val pkg = intent.getStringExtra(NextLyricsContract.EXTRA_PACKAGE_NAME)?.trim().orEmpty()
        mainHandler.post {
            if (pkg.isEmpty()) {
                protocolDocsByPkg.clear()
                _state.value = _state.value.copy(document = NextLyricDocument.EMPTY)
            } else {
                protocolDocsByPkg.remove(pkg)
                if (_state.value.track?.packageName.equals(pkg, ignoreCase = true)) {
                    rebindBestDocumentForActiveTrack()
                }
            }
        }
    }

    private fun buildDocumentFromPayload(
        payload: NextLyricsContract.IncomingPayload,
        trackKey: String,
        stripOpeningCredits: Boolean,
        nowElapsedMs: Long,
    ): NextLyricDocument {
        if (payload.isConfirmedNoLyric) {
            return NextLyricDocument(
                trackKey = trackKey,
                sourceType = LyricSourceType.PROTOCOL_TIMED,
                lines = emptyList(),
                isConfirmedNoLyric = true,
                noLyricReason = payload.noLyricReason,
                updatedAtElapsedMs = nowElapsedMs,
            )
        }

        // Priority 1: Structured JSON payload.
        if (!payload.lyricsJson.isNullOrBlank()) {
            val parsed = NextLyricsContract.parseStructuredJson(payload.lyricsJson)
            if (parsed.isNotEmpty()) {
                return NextLyricDocument(
                    trackKey = trackKey,
                    sourceType = LyricSourceType.PROTOCOL_TIMED,
                    lines = parsed,
                    updatedAtElapsedMs = nowElapsedMs,
                )
            }
        }

        // Priority 2: Raw timed lyrics (LRC / Enhanced LRC / YRC / QRC / TTML).
        if (!payload.rawLyrics.isNullOrBlank()) {
            val parsed = NextLyricParser.parse(
                rawLyrics = payload.rawLyrics,
                rawTranslation = payload.rawTranslation,
                stripOpeningCredits = stripOpeningCredits,
            )
            if (parsed.isNotEmpty()) {
                return NextLyricDocument(
                    trackKey = trackKey,
                    sourceType = LyricSourceType.PROTOCOL_TIMED,
                    lines = parsed,
                    updatedAtElapsedMs = nowElapsedMs,
                )
            }
        }

        // Priority 3: Single live line push.
        if (!payload.liveLine.isNullOrBlank()) {
            return buildSingleLineDocument(
                trackKey = trackKey,
                text = payload.liveLine,
                translation = payload.liveTranslation,
                sourceType = LyricSourceType.PROTOCOL_LIVE_LINE,
                nowElapsedMs = nowElapsedMs,
            )
        }

        return NextLyricDocument.EMPTY
    }

    private fun applyProtocolDocument(
        payload: NextLyricsContract.IncomingPayload,
        payloadTrack: NextTrackInfo,
        doc: NextLyricDocument,
        nowElapsedMs: Long,
    ) {
        val current = _state.value
        val activeTrack = current.track

        // Bind to active track key if same track (so mediaId/title minor differences unify cleanly).
        val effectiveTrack = if (activeTrack != null && activeTrack.isSameTrackAs(payloadTrack)) {
            activeTrack
        } else if (activeTrack == null && payloadTrack.title.isNotBlank()) {
            payloadTrack
        } else if (activeTrack != null && activeTrack.packageName.equals(payload.packageName, ignoreCase = true) &&
            payloadTrack.title.isBlank() && payloadTrack.mediaId.isBlank()
        ) {
            activeTrack
        } else {
            payloadTrack
        }

        val boundDoc = doc.copy(trackKey = effectiveTrack.identityKey)
        if (!boundDoc.isEmpty || boundDoc.isConfirmedNoLyric) {
            protocolDocsByPkg[payload.packageName] = boundDoc
        }

        // Only update visible UI state if this belongs to the active track or no MediaSession exists yet.
        val appliesToCurrent = activeTrack == null ||
            activeTrack.identityKey == effectiveTrack.identityKey ||
            activeTrack.isSameTrackAs(effectiveTrack)

        if (!appliesToCurrent) return

        // If payload is empty and NOT confirmed no-lyric, keep existing lyrics for the same track
        // to avoid flickering while an async provider reloads.
        val nextDoc = if (boundDoc.isEmpty && !boundDoc.isConfirmedNoLyric &&
            current.document.trackKey == effectiveTrack.identityKey
        ) {
            current.document
        } else {
            boundDoc
        }

        // Optional clock hint from protocol payload (only bind without resetting active clock).
        val nextPlaying = payload.isPlaying ?: current.isPlaying
        val nextSpeed = payload.playbackSpeed ?: current.playbackSpeed
        val nextPos = if (payload.positionMs != null) {
            clock.update(
                trackKey = effectiveTrack.identityKey,
                reportedPositionMs = payload.positionMs,
                playing = nextPlaying,
                playbackSpeed = nextSpeed,
                nowElapsedMs = nowElapsedMs,
            )
        } else {
            clock.currentPositionMs(nowElapsedMs)
        }

        _state.value = current.copy(
            hasActiveSession = current.hasActiveSession || !nextDoc.isEmpty,
            track = effectiveTrack,
            document = nextDoc,
            isPlaying = nextPlaying,
            playbackSpeed = nextSpeed,
            positionMs = nextPos,
            updatedAtElapsedMs = nowElapsedMs,
        )
    }

    private fun rebindBestDocumentForActiveTrack() {
        val current = _state.value
        val track = current.track ?: return
        val resolved = resolveBestDocumentForTrack(track, NextLyricDocument.EMPTY)
        _state.value = current.copy(document = resolved)
    }

    private fun resolveBestDocumentForTrack(
        track: NextTrackInfo,
        fallback: NextLyricDocument,
    ): NextLyricDocument {
        val cachedProto = protocolDocsByPkg[track.packageName]
        if (cachedProto != null && cachedProto.trackKey == track.identityKey) {
            return cachedProto
        }
        val cachedTicker = tickerLineByPkg[track.packageName]
        if (cachedTicker != null) {
            val (line, ts) = cachedTicker
            if (SystemClock.elapsedRealtime() - ts <= TICKER_STALE_MS &&
                fallback.sourceType.priority <= LyricSourceType.NOTIFICATION_TICKER.priority
            ) {
                return buildSingleLineDocument(
                    trackKey = track.identityKey,
                    text = line,
                    translation = null,
                    sourceType = LyricSourceType.NOTIFICATION_TICKER,
                    nowElapsedMs = ts,
                )
            }
        }
        return fallback
    }

    private fun maybeExtractPaletteAsync(track: NextTrackInfo) {
        val bmp = track.artwork
        if (bmp == null || bmp.isRecycled) {
            if (lastPaletteTrackKey != track.identityKey) {
                lastPaletteTrackKey = track.identityKey
                lastPaletteBitmapHash = 0
                _state.value = _state.value.copy(palette = NextLyricsPalette.DEFAULT)
            }
            return
        }

        val bmpHash = System.identityHashCode(bmp)
        if (lastPaletteTrackKey == track.identityKey && lastPaletteBitmapHash == bmpHash) {
            return
        }
        lastPaletteTrackKey = track.identityKey
        lastPaletteBitmapHash = bmpHash

        val targetTrackKey = track.identityKey
        bgHandler.post {
            val extracted = ArtworkPaletteExtractor.extract(bmp)
            mainHandler.post {
                if (_state.value.track?.identityKey == targetTrackKey) {
                    _state.value = _state.value.copy(palette = extracted)
                }
            }
        }
    }

    private fun extractTrackInfo(pkg: String, metadata: MediaMetadata): NextTrackInfo {
        val mediaId = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty()
        val title = metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: ""
        val artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?: ""
        val album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        val duration = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L)
        val art: Bitmap? = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        return NextTrackInfo(
            packageName = pkg,
            mediaId = mediaId.trim(),
            title = title.trim(),
            artist = artist.trim(),
            album = album.trim(),
            durationMs = duration,
            artwork = art,
        )
    }

    private fun buildSingleLineDocument(
        trackKey: String,
        text: String,
        translation: String?,
        sourceType: LyricSourceType,
        nowElapsedMs: Long,
    ): NextLyricDocument {
        val line = NextLyricLine(
            startMs = 0L,
            endMs = Long.MAX_VALUE / 4,
            text = text.trim(),
            translation = translation?.trim()?.ifEmpty { null },
        )
        return NextLyricDocument(
            trackKey = trackKey,
            sourceType = sourceType,
            lines = listOf(line),
            updatedAtElapsedMs = nowElapsedMs,
        )
    }

    private fun looksLikeTrackAnnouncement(ticker: String, track: NextTrackInfo): Boolean {
        val normTicker = NextTrackInfo.normalizeIdentityToken(ticker)
        val normTitle = NextTrackInfo.normalizeIdentityToken(track.title)
        val normArtist = NextTrackInfo.normalizeIdentityToken(track.artist)
        if (normTitle.isEmpty()) return false
        if (normTicker == normTitle) return true
        if (normArtist.isNotEmpty() &&
            (normTicker == "$normTitle - $normArtist" || normTicker == "$normArtist - $normTitle")
        ) {
            return true
        }
        return false
    }

    private fun computeReportedPositionMs(ps: PlaybackState, nowElapsedMs: Long): Long {
        val base = ps.position.coerceAtLeast(0L)
        if (!isPlaybackStatePlaying(ps)) return base
        val lastUpdate = ps.lastPositionUpdateTime
        if (lastUpdate <= 0L || nowElapsedMs <= lastUpdate) return base
        val speed = ps.playbackSpeed.takeIf { it.isFinite() && it > 0f } ?: 1f
        val delta = ((nowElapsedMs - lastUpdate) * speed).toLong()
        return (base + delta).coerceAtLeast(0L)
    }

    private fun isPlaybackStatePlaying(ps: PlaybackState?): Boolean {
        return ps != null && ps.state == PlaybackState.STATE_PLAYING
    }

    private fun isPlaybackStateAlive(ps: PlaybackState?): Boolean {
        if (ps == null) return false
        return ps.state == PlaybackState.STATE_PLAYING ||
            ps.state == PlaybackState.STATE_PAUSED ||
            ps.state == PlaybackState.STATE_BUFFERING
    }

    override fun dump(pw: PrintWriter, args: Array<out String>) {
        val st = _state.value
        val cfg = settingsController.config.value
        pw.println("NextLyricsRepository:")
        pw.println("  started=$started receiverRegistered=$receiverRegistered")
        pw.println("  enabled(master=${cfg.masterEnabled}, lockscreen=${cfg.lockscreenEnabled}, statusBar=${cfg.statusBarEnabled})")
        pw.println("  mode(lockscreen=${cfg.lockscreenMode}, aod=${cfg.aodMode}, wordByWord=${cfg.wordByWordEnabled})")
        pw.println("  session(active=${st.hasActiveSession}, playing=${st.isPlaying}, posMs=${clock.currentPositionMs()}, driftMs=${clock.pendingDriftMs()})")
        pw.println("  track(pkg=${st.track?.packageName.orEmpty()}, hash=${shortHash(st.track?.identityKey.orEmpty())}, durationMs=${st.track?.durationMs ?: 0L})")
        pw.println("  document(source=${st.document.sourceType}, lines=${st.document.lines.size}, wordTiming=${st.document.hasWordTiming}, duet=${st.document.hasDuetLanes}, noLyric=${st.document.isConfirmedNoLyric})")
    }

    private fun shortHash(input: String): String {
        if (input.isEmpty()) return "none"
        return runCatching {
            val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
            bytes.take(6).joinToString("") { "%02x".format(it) }
        }.getOrDefault("err")
    }

    companion object {
        private const val TAG = "NextLyricsRepo"

        /** Standard Meizu / Flyme / AOSP status-bar lyric notification flags. */
        const val FLAG_ALWAYS_SHOW_TICKER = 0x01000000
        const val FLAG_ONLY_UPDATE_TICKER = 0x02000000

        private const val TICKER_STALE_MS = 120_000L
    }
}
