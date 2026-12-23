// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism.lyrics

import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject

/**
 * Open, hook-free broadcast contract allowing any music player or lightweight companion
 * provider app to push synced / word-by-word / live-line lyrics directly to NEXTAOSP SystemUI.
 *
 * Players do not need Xposed, root, or OEM-private APIs to adopt this contract.
 */
object NextLyricsContract {

    const val PROTOCOL_VERSION = 1

    /** Broadcast sent by a player or provider to publish lyrics for the active track. */
    const val ACTION_UPDATE = "org.nextaosp.lyrics.ACTION_UPDATE"

    /** Broadcast sent to clear lyrics for a specific package (or all when omitted). */
    const val ACTION_CLEAR = "org.nextaosp.lyrics.ACTION_CLEAR"

    const val EXTRA_PROTOCOL_VERSION = "protocol_version"
    const val EXTRA_PACKAGE_NAME = "package_name"
    const val EXTRA_MEDIA_ID = "media_id"
    const val EXTRA_TITLE = "title"
    const val EXTRA_ARTIST = "artist"
    const val EXTRA_ALBUM = "album"
    const val EXTRA_DURATION_MS = "duration_ms"
    const val EXTRA_POSITION_MS = "position_ms"
    const val EXTRA_IS_PLAYING = "is_playing"
    const val EXTRA_PLAYBACK_SPEED = "playback_speed"

    /** Raw timed lyrics in LRC / Enhanced LRC / YRC / QRC / TTML format. */
    const val EXTRA_RAW_LYRICS = "raw_lyrics"

    /** Optional separate LRC translation track aligned by timestamp. */
    const val EXTRA_RAW_TRANSLATION = "raw_translation"

    /** Optional structured JSON payload (`{ "lines": [ ... ] }`). */
    const val EXTRA_LYRICS_JSON = "lyrics_json"

    /** Single live lyric line (e.g., from a lightweight player or status-bar lyric bridge). */
    const val EXTRA_LIVE_LINE = "live_line"

    /** Optional translation for [EXTRA_LIVE_LINE]. */
    const val EXTRA_LIVE_TRANSLATION = "live_translation"

    /** Set both `no_lyric=true` and a non-empty `no_lyric_reason` to immediately clear lyrics. */
    const val EXTRA_NO_LYRIC = "no_lyric"
    const val EXTRA_NO_LYRIC_REASON = "no_lyric_reason"

    private const val MAX_PAYLOAD_CHARS = 256_000
    private const val MAX_LINES = 2_000
    private const val MAX_WORDS_PER_LINE = 256

    data class IncomingPayload(
        val packageName: String,
        val mediaId: String,
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
        val positionMs: Long?,
        val isPlaying: Boolean?,
        val playbackSpeed: Float?,
        val rawLyrics: String?,
        val rawTranslation: String?,
        val lyricsJson: String?,
        val liveLine: String?,
        val liveTranslation: String?,
        val isConfirmedNoLyric: Boolean,
        val noLyricReason: String?,
    )

    fun parseIntent(intent: Intent): IncomingPayload? {
        val pkg = intent.getStringExtra(EXTRA_PACKAGE_NAME)?.trim().orEmpty()
        if (pkg.isEmpty()) return null

        val rawLyrics = intent.getStringExtra(EXTRA_RAW_LYRICS)?.take(MAX_PAYLOAD_CHARS)
        val rawTranslation = intent.getStringExtra(EXTRA_RAW_TRANSLATION)?.take(MAX_PAYLOAD_CHARS)
        val lyricsJson = intent.getStringExtra(EXTRA_LYRICS_JSON)?.take(MAX_PAYLOAD_CHARS)
        val liveLine = intent.getStringExtra(EXTRA_LIVE_LINE)?.trim()?.take(512)
        val liveTranslation = intent.getStringExtra(EXTRA_LIVE_TRANSLATION)?.trim()?.take(512)

        val noLyricFlag = intent.getBooleanExtra(EXTRA_NO_LYRIC, false)
        val noLyricReason = intent.getStringExtra(EXTRA_NO_LYRIC_REASON)?.trim()?.take(128)
        val confirmedNoLyric = noLyricFlag && !noLyricReason.isNullOrEmpty()

        val pos = if (intent.hasExtra(EXTRA_POSITION_MS)) {
            intent.getLongExtra(EXTRA_POSITION_MS, -1L).takeIf { it >= 0L }
        } else {
            null
        }
        val playing = if (intent.hasExtra(EXTRA_IS_PLAYING)) {
            intent.getBooleanExtra(EXTRA_IS_PLAYING, false)
        } else {
            null
        }
        val speed = if (intent.hasExtra(EXTRA_PLAYBACK_SPEED)) {
            intent.getFloatExtra(EXTRA_PLAYBACK_SPEED, 1f).takeIf { it.isFinite() && it > 0f }
        } else {
            null
        }

        return IncomingPayload(
            packageName = pkg,
            mediaId = intent.getStringExtra(EXTRA_MEDIA_ID)?.trim().orEmpty(),
            title = intent.getStringExtra(EXTRA_TITLE)?.trim().orEmpty(),
            artist = intent.getStringExtra(EXTRA_ARTIST)?.trim().orEmpty(),
            album = intent.getStringExtra(EXTRA_ALBUM)?.trim().orEmpty(),
            durationMs = intent.getLongExtra(EXTRA_DURATION_MS, 0L).coerceAtLeast(0L),
            positionMs = pos,
            isPlaying = playing,
            playbackSpeed = speed,
            rawLyrics = rawLyrics,
            rawTranslation = rawTranslation,
            lyricsJson = lyricsJson,
            liveLine = liveLine,
            liveTranslation = liveTranslation,
            isConfirmedNoLyric = confirmedNoLyric,
            noLyricReason = noLyricReason,
        )
    }

    /** Parses structured JSON lines (`{"lines":[{"startMs":..,"endMs":..,"text":..,"words":[..]}]}`). */
    fun parseStructuredJson(jsonStr: String?): List<NextLyricLine> {
        if (jsonStr.isNullOrBlank()) return emptyList()
        return runCatching {
            val root = JSONObject(jsonStr)
            val arr = root.optJSONArray("lines") ?: return emptyList()
            val out = ArrayList<NextLyricLine>(minOf(arr.length(), MAX_LINES))
            val count = minOf(arr.length(), MAX_LINES)
            for (i in 0 until count) {
                val obj = arr.optJSONObject(i) ?: continue
                val text = obj.optString("text", "").trim()
                if (text.isEmpty()) continue
                val startMs = obj.optLong("startMs", -1L)
                if (startMs < 0L) continue
                val endMs = obj.optLong("endMs", startMs + 4000L).coerceAtLeast(startMs + 1L)
                val translation = obj.optString("translation", "").trim().ifEmpty { null }
                val side = when (obj.optString("side", "").lowercase()) {
                    "left", "v1" -> LyricSide.LEFT
                    "right", "v2" -> LyricSide.RIGHT
                    else -> LyricSide.CENTER
                }
                val words = parseWordsArray(obj.optJSONArray("words"))
                out.add(
                    NextLyricLine(
                        startMs = startMs,
                        endMs = endMs,
                        text = text,
                        translation = translation,
                        side = side,
                        words = words,
                    )
                )
            }
            out.sortedBy { it.startMs }
        }.getOrElse { emptyList() }
    }

    private fun parseWordsArray(arr: JSONArray?): List<NextLyricWord> {
        if (arr == null || arr.length() == 0) return emptyList()
        val count = minOf(arr.length(), MAX_WORDS_PER_LINE)
        val words = ArrayList<NextLyricWord>(count)
        for (i in 0 until count) {
            val obj = arr.optJSONObject(i) ?: continue
            val text = obj.optString("text", "")
            if (text.isEmpty()) continue
            val start = obj.optLong("startMs", -1L)
            if (start < 0L) continue
            val end = obj.optLong("endMs", start + 200L).coerceAtLeast(start + 1L)
            words.add(NextLyricWord(text, start, end))
        }
        return words
    }
}
