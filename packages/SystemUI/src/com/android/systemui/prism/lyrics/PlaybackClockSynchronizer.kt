// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism.lyrics

import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.sign

/**
 * Thread-safe continuous playback clock with smooth ±10% slew correction.
 *
 * - Small drifts (< 600 ms) during continuous playback converge smoothly within ~6 s
 *   without causing visual word-highlight jumps or backward jitter.
 * - Large discontinuities (>= 600 ms, seeks, track changes, or resume from pause)
 *   snap immediately to the authoritative reported position.
 */
class PlaybackClockSynchronizer {

    private var boundTrackKey: String = ""
    private var anchorPositionMs: Double = 0.0
    private var anchorElapsedMs: Long = 0L
    private var isPlaying: Boolean = false
    private var baseSpeed: Float = 1f
    private var pendingSlewMs: Double = 0.0
    private var hasReceivedRealPosition: Boolean = false

    @Synchronized
    fun reset(
        trackKey: String,
        positionMs: Long = 0L,
        playing: Boolean = false,
        playbackSpeed: Float = 1f,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
    ) {
        boundTrackKey = trackKey
        anchorPositionMs = positionMs.coerceAtLeast(0L).toDouble()
        anchorElapsedMs = nowElapsedMs
        isPlaying = playing
        baseSpeed = sanitizeSpeed(playbackSpeed)
        pendingSlewMs = 0.0
        hasReceivedRealPosition = positionMs > 0L
    }

    @Synchronized
    fun clear() {
        boundTrackKey = ""
        anchorPositionMs = 0.0
        anchorElapsedMs = 0L
        isPlaying = false
        baseSpeed = 1f
        pendingSlewMs = 0.0
        hasReceivedRealPosition = false
    }

    /**
     * Updates the clock from a MediaSession or protocol playback snapshot.
     * Returns the current smoothed position in milliseconds.
     */
    @Synchronized
    fun update(
        trackKey: String,
        reportedPositionMs: Long,
        playing: Boolean,
        playbackSpeed: Float = 1f,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
    ): Long {
        val safePos = reportedPositionMs.coerceAtLeast(0L)
        val safeSpeed = sanitizeSpeed(playbackSpeed)

        // New track or first real position after reset -> snap immediately.
        if (trackKey != boundTrackKey || !hasReceivedRealPosition) {
            boundTrackKey = trackKey
            anchorPositionMs = safePos.toDouble()
            anchorElapsedMs = nowElapsedMs
            isPlaying = playing
            baseSpeed = safeSpeed
            pendingSlewMs = 0.0
            hasReceivedRealPosition = true
            return safePos
        }

        val currentEstimated = computeCurrentUnlocked(nowElapsedMs)
        val deltaMs = safePos.toDouble() - currentEstimated

        // Paused, resuming, speed change, or large jump (seek) -> snap immediately.
        val stateTransition = (isPlaying != playing) || abs(baseSpeed - safeSpeed) > 0.01f
        if (!playing || stateTransition || abs(deltaMs) >= SLEW_THRESHOLD_MS) {
            anchorPositionMs = safePos.toDouble()
            anchorElapsedMs = nowElapsedMs
            isPlaying = playing
            baseSpeed = safeSpeed
            pendingSlewMs = 0.0
            return safePos
        }

        // Small continuous drift (< 600 ms): fold smoothly via ±10% playback-rate slew.
        anchorPositionMs = currentEstimated
        anchorElapsedMs = nowElapsedMs
        pendingSlewMs = deltaMs
        return anchorPositionMs.toLong().coerceAtLeast(0L)
    }

    @Synchronized
    fun currentPositionMs(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long {
        return computeCurrentUnlocked(nowElapsedMs).toLong().coerceAtLeast(0L)
    }

    @Synchronized
    fun isPlaying(): Boolean = isPlaying

    @Synchronized
    fun pendingDriftMs(): Long = pendingSlewMs.toLong()

    private fun computeCurrentUnlocked(nowElapsedMs: Long): Double {
        if (!isPlaying) return anchorPositionMs
        val dt = (nowElapsedMs - anchorElapsedMs).coerceAtLeast(0L).toDouble()
        val normalAdvance = dt * baseSpeed.toDouble()
        if (abs(pendingSlewMs) < 0.5) {
            return (anchorPositionMs + normalAdvance).coerceAtLeast(0.0)
        }
        val maxCorrection = normalAdvance * MAX_SLEW_RATIO
        val applied = if (abs(pendingSlewMs) <= maxCorrection) {
            pendingSlewMs
        } else {
            sign(pendingSlewMs) * maxCorrection
        }
        return (anchorPositionMs + normalAdvance + applied).coerceAtLeast(0.0)
    }

    private fun sanitizeSpeed(speed: Float): Float {
        return if (speed.isFinite() && speed in 0.25f..4.0f) speed else 1.0f
    }

    companion object {
        const val SLEW_THRESHOLD_MS = 600.0
        const val MAX_SLEW_RATIO = 0.10
    }
}
