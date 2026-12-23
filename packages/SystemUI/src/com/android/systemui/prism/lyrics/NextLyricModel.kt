// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism.lyrics

import android.graphics.Bitmap
import kotlin.math.abs

/** Horizontal alignment lane for duet / multi-vocalist lyrics. */
enum class LyricSide {
    CENTER,
    LEFT,
    RIGHT,
}

/** Provenance of the currently displayed lyric stream, ordered by richness. */
enum class LyricSourceType(val priority: Int) {
    NONE(0),
    MEDIA_TITLE_FALLBACK(1),
    NOTIFICATION_TICKER(2),
    PROTOCOL_LIVE_LINE(3),
    PROTOCOL_TIMED(4),
}

/** Word-level timing span inside a lyric line. */
data class NextLyricWord(
    val text: String,
    val startMs: Long,
    val endMs: Long,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(1L)
}

/** Single lyric line with optional translation, duet lane, and word-level timing. */
data class NextLyricLine(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val translation: String? = null,
    val side: LyricSide = LyricSide.CENTER,
    val words: List<NextLyricWord> = emptyList(),
) {
    val hasWordTiming: Boolean get() = words.isNotEmpty()
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(1L)
}

/** Normalized track identity derived from MediaSession or open protocol payloads. */
data class NextTrackInfo(
    val packageName: String,
    val mediaId: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0L,
    val artwork: Bitmap? = null,
) {
    /** Stable key used to bind lyric documents and playback clock state to one track. */
    val identityKey: String
        get() {
            val pkg = packageName.trim().lowercase()
            val id = mediaId.trim()
            if (id.isNotEmpty()) {
                return "$pkg#id:$id"
            }
            val normTitle = normalizeIdentityToken(title)
            val normArtist = normalizeIdentityToken(artist)
            val durationBucket = if (durationMs > 0L) durationMs / 3000L else 0L
            return "$pkg#meta:$normTitle|$normArtist|$durationBucket"
        }

    fun isSameTrackAs(other: NextTrackInfo?): Boolean {
        if (other == null) return false
        if (!packageName.equals(other.packageName, ignoreCase = true)) return false
        if (mediaId.isNotBlank() && other.mediaId.isNotBlank()) {
            if (mediaId == other.mediaId) {
                if (durationMs > 0L && other.durationMs > 0L) {
                    return abs(durationMs - other.durationMs) <= DURATION_TOLERANCE_MS
                }
                return true
            }
            return false
        }
        val titleMatch = normalizeIdentityToken(title) == normalizeIdentityToken(other.title) &&
            title.isNotBlank()
        val artistMatch = normalizeIdentityToken(artist) == normalizeIdentityToken(other.artist)
        val durationOk = durationMs <= 0L || other.durationMs <= 0L ||
            abs(durationMs - other.durationMs) <= DURATION_TOLERANCE_MS
        return titleMatch && artistMatch && durationOk
    }

    companion object {
        const val DURATION_TOLERANCE_MS = 3000L

        internal fun normalizeIdentityToken(raw: String): String {
            return raw.trim()
                .lowercase()
                .replace(WHITESPACE_REGEX, " ")
        }

        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}

/** Resolved active line/word cursor at a given playback timestamp. */
data class ActiveLyricCursor(
    val lineIndex: Int,
    val line: NextLyricLine,
    val lineProgress: Float,
    val activeWordIndex: Int,
    val activeWordProgress: Float,
)

/** Parsed lyric payload bound to a track. */
data class NextLyricDocument(
    val trackKey: String,
    val sourceType: LyricSourceType,
    val lines: List<NextLyricLine>,
    val isConfirmedNoLyric: Boolean = false,
    val noLyricReason: String? = null,
    val updatedAtElapsedMs: Long = 0L,
) {
    val isTimed: Boolean
        get() = sourceType == LyricSourceType.PROTOCOL_TIMED && lines.size > 1

    val hasWordTiming: Boolean
        get() = lines.any { it.hasWordTiming }

    val hasDuetLanes: Boolean
        get() = lines.any { it.side != LyricSide.CENTER }

    val isEmpty: Boolean
        get() = lines.isEmpty()

    /** Finds the active lyric line index at [positionMs] using binary search. */
    fun findLineIndexAt(positionMs: Long): Int {
        if (lines.isEmpty()) return -1
        if (lines.size == 1 && sourceType != LyricSourceType.PROTOCOL_TIMED) return 0
        if (positionMs < lines[0].startMs) return -1

        var lo = 0
        var hi = lines.lastIndex
        var result = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].startMs <= positionMs) {
                result = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return result
    }

    /** Resolves line and word progress for smooth Canvas rendering. */
    fun resolveCursor(positionMs: Long): ActiveLyricCursor? {
        val idx = findLineIndexAt(positionMs)
        if (idx < 0 || idx >= lines.size) return null
        val line = lines[idx]

        if (sourceType != LyricSourceType.PROTOCOL_TIMED) {
            return ActiveLyricCursor(
                lineIndex = idx,
                line = line,
                lineProgress = 1f,
                activeWordIndex = -1,
                activeWordProgress = 1f,
            )
        }

        val lineProgress = ((positionMs - line.startMs).toFloat() / line.durationMs.toFloat())
            .coerceIn(0f, 1f)

        if (!line.hasWordTiming) {
            return ActiveLyricCursor(
                lineIndex = idx,
                line = line,
                lineProgress = lineProgress,
                activeWordIndex = -1,
                activeWordProgress = lineProgress,
            )
        }

        val words = line.words
        var wordIdx = -1
        var wordProgress = 0f
        for (i in words.indices) {
            val w = words[i]
            if (positionMs < w.startMs) {
                if (i == 0) {
                    wordIdx = 0
                    wordProgress = 0f
                } else {
                    wordIdx = i - 1
                    wordProgress = 1f
                }
                break
            } else if (positionMs <= w.endMs) {
                wordIdx = i
                wordProgress = ((positionMs - w.startMs).toFloat() / w.durationMs.toFloat())
                    .coerceIn(0f, 1f)
                break
            } else if (i == words.lastIndex) {
                wordIdx = i
                wordProgress = 1f
            }
        }
        return ActiveLyricCursor(
            lineIndex = idx,
            line = line,
            lineProgress = lineProgress,
            activeWordIndex = wordIdx,
            activeWordProgress = wordProgress,
        )
    }

    companion object {
        val EMPTY = NextLyricDocument(
            trackKey = "",
            sourceType = LyricSourceType.NONE,
            lines = emptyList(),
        )
    }
}

/** Palette extracted from album artwork for ambient background and lyric glow. */
data class NextLyricsPalette(
    val primaryColor: Int,
    val secondaryColor: Int,
    val accentColor: Int,
    val glowColor: Int,
) {
    companion object {
        val DEFAULT = NextLyricsPalette(
            primaryColor = 0xFF1A2233.toInt(),
            secondaryColor = 0xFF0E1420.toInt(),
            accentColor = 0xFFFFFFFF.toInt(),
            glowColor = 0x998AB4F8.toInt(),
        )
    }
}

/** Immutable snapshot published by [NextLyricsRepository] to lockscreen and status bar views. */
data class NextLyricsState(
    val hasActiveSession: Boolean = false,
    val track: NextTrackInfo? = null,
    val document: NextLyricDocument = NextLyricDocument.EMPTY,
    val palette: NextLyricsPalette = NextLyricsPalette.DEFAULT,
    val isPlaying: Boolean = false,
    val playbackSpeed: Float = 1f,
    val positionMs: Long = 0L,
    val updatedAtElapsedMs: Long = 0L,
) {
    val hasLyrics: Boolean
        get() = !document.isEmpty && !document.isConfirmedNoLyric
}

/**
 * Prevents false track changes when a player enables Bluetooth/car/status-bar lyric mode
 * and overwrites MediaMetadata title with the current lyric line while keeping the real
 * track title inside artist (e.g. "Song Title - Artist") or matching a known lyric line.
 */
object LiveLyricIdentityGuard {

    data class Resolution(
        val effectiveTrack: NextTrackInfo,
        val extractedLiveLine: String?,
        val retainedPreviousIdentity: Boolean,
    )

    fun resolve(
        previousTrack: NextTrackInfo?,
        incomingTrack: NextTrackInfo,
        activeDocument: NextLyricDocument?,
    ): Resolution {
        if (previousTrack == null) {
            return Resolution(incomingTrack, null, false)
        }
        if (!previousTrack.packageName.equals(incomingTrack.packageName, ignoreCase = true)) {
            return Resolution(incomingTrack, null, false)
        }

        // Hard anchors: mismatched mediaId or >3s duration delta always indicates a real track change.
        if (previousTrack.mediaId.isNotBlank() && incomingTrack.mediaId.isNotBlank() &&
            previousTrack.mediaId != incomingTrack.mediaId
        ) {
            return Resolution(incomingTrack, null, false)
        }
        if (previousTrack.durationMs > 0L && incomingTrack.durationMs > 0L &&
            abs(previousTrack.durationMs - incomingTrack.durationMs) > NextTrackInfo.DURATION_TOLERANCE_MS
        ) {
            return Resolution(incomingTrack, null, false)
        }

        if (previousTrack.isSameTrackAs(incomingTrack)) {
            val merged = incomingTrack.copy(
                artwork = incomingTrack.artwork ?: previousTrack.artwork,
                album = incomingTrack.album.ifBlank { previousTrack.album },
                durationMs = if (incomingTrack.durationMs > 0L) incomingTrack.durationMs else previousTrack.durationMs,
            )
            return Resolution(merged, null, false)
        }

        val incomingTitle = incomingTrack.title.trim()
        if (incomingTitle.isEmpty()) {
            return Resolution(incomingTrack, null, false)
        }

        val prevTitleNorm = NextTrackInfo.normalizeIdentityToken(previousTrack.title)
        val prevArtistNorm = NextTrackInfo.normalizeIdentityToken(previousTrack.artist)
        val inArtistNorm = NextTrackInfo.normalizeIdentityToken(incomingTrack.artist)
        val inTitleNorm = NextTrackInfo.normalizeIdentityToken(incomingTitle)

        // Strong evidence #1: artist field carries both original title and original artist.
        val artistHasBoth = prevTitleNorm.isNotEmpty() && prevArtistNorm.isNotEmpty() &&
            inArtistNorm.contains(prevTitleNorm) && inArtistNorm.contains(prevArtistNorm)

        // Strong evidence #2: incoming title matches a line (or long prefix) of the bound lyric doc.
        val matchesKnownLyric = activeDocument != null &&
            activeDocument.trackKey == previousTrack.identityKey &&
            activeDocument.lines.any { line ->
                val normLine = NextTrackInfo.normalizeIdentityToken(line.text)
                normLine.length >= 4 && (normLine == inTitleNorm ||
                    (inTitleNorm.length >= 6 && normLine.startsWith(inTitleNorm)))
            }

        // Weak evidence: artist equals original title, only trusted when same non-empty mediaId anchors it.
        val sameMediaId = previousTrack.mediaId.isNotBlank() &&
            previousTrack.mediaId == incomingTrack.mediaId
        val weakArtistEqualsTitle = sameMediaId && prevTitleNorm.isNotEmpty() &&
            inArtistNorm == prevTitleNorm

        if (artistHasBoth || matchesKnownLyric || weakArtistEqualsTitle) {
            val retained = previousTrack.copy(
                artwork = incomingTrack.artwork ?: previousTrack.artwork,
                durationMs = if (incomingTrack.durationMs > 0L) incomingTrack.durationMs else previousTrack.durationMs,
            )
            return Resolution(
                effectiveTrack = retained,
                extractedLiveLine = incomingTitle,
                retainedPreviousIdentity = true,
            )
        }

        return Resolution(incomingTrack, null, false)
    }
}
