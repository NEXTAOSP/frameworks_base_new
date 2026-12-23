// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for NEXTAOSP clean-room lyrics parser, playback clock slew, and identity guard. */
class NextLyricsCoreTest {

    @Test
    fun parseLrc_bilingualAndOffset_mergesTranslationsAndStripsCredits() {
        val raw = """
            [offset:500]
            [00:01.00]作词：测试作者
            [00:02.00]作曲：测试作曲
            [00:05.00]Hello world
            [00:05.00]你好世界
            [00:10.00]Second line
        """.trimIndent()

        val lines = NextLyricParser.parse(raw)
        assertEquals(2, lines.size)
        assertEquals(5500L, lines[0].startMs)
        assertEquals("Hello world", lines[0].text)
        assertEquals("你好世界", lines[0].translation)
        assertEquals(10500L, lines[1].startMs)
        assertEquals("Second line", lines[1].text)
    }

    @Test
    fun parseYrc_extractsWordTiming() {
        val raw = "[1000,3000](1000,1000,0)Hel(2000,1000,0)lo (3000,1000,0)world"
        val lines = NextLyricParser.parse(raw, stripOpeningCredits = false)
        assertEquals(1, lines.size)
        assertEquals("Hello world", lines[0].text)
        assertEquals(3, lines[0].words.size)
        assertEquals(1000L, lines[0].words[0].startMs)
        assertEquals(4000L, lines[0].words[2].endMs)
    }

    @Test
    fun parseQrc_extractsWordTiming() {
        val raw = "[2000,2500]Next(2000,1000)AOSP(3000,1500)"
        val lines = NextLyricParser.parse(raw, stripOpeningCredits = false)
        assertEquals(1, lines.size)
        assertEquals("NextAOSP", lines[0].text)
        assertEquals(2, lines[0].words.size)
        assertEquals("Next", lines[0].words[0].text)
        assertEquals("AOSP", lines[0].words[1].text)
    }

    @Test
    fun parseEnhancedLrc_extractsWordTiming() {
        val raw = "[00:02.00]<00:02.00>Night <00:02.50>sky <00:03.20>glows"
        val lines = NextLyricParser.parse(raw, stripOpeningCredits = false)
        assertEquals(1, lines.size)
        assertEquals(3, lines[0].words.size)
        assertEquals("Night ", lines[0].words[0].text)
        assertEquals(2500L, lines[0].words[1].startMs)
    }

    @Test
    fun playbackClock_slewsSmallDriftAndSnapsLargeSeek() {
        val clock = PlaybackClockSynchronizer()
        clock.reset("pkg#id:1", positionMs = 10_000L, playing = true, playbackSpeed = 1f, nowElapsedMs = 1000L)

        // Advance 1s -> estimated is 11_000ms. Report 11_400ms (+400ms drift < 600ms threshold).
        val afterSmallDrift = clock.update(
            trackKey = "pkg#id:1",
            reportedPositionMs = 11_400L,
            playing = true,
            playbackSpeed = 1f,
            nowElapsedMs = 2000L,
        )
        // Should not jump abruptly to 11_400ms; remains continuous at 11_000ms and slews forward.
        assertEquals(11_000L, afterSmallDrift)
        // After 4s at +10% slew (400ms total correction), drift fully converges (11_000 + 4_000 + 400 = 15_400).
        assertEquals(15_400L, clock.currentPositionMs(nowElapsedMs = 6000L))

        // Large seek (+5000ms >= 600ms) -> snaps immediately.
        val afterSeek = clock.update(
            trackKey = "pkg#id:1",
            reportedPositionMs = 20_400L,
            playing = true,
            playbackSpeed = 1f,
            nowElapsedMs = 6000L,
        )
        assertEquals(20_400L, afterSeek)
    }

    @Test
    fun liveLyricIdentityGuard_retainsIdentityOnBluetoothLyricTitleAndRejectsRealSkip() {
        val original = NextTrackInfo(
            packageName = "com.netease.cloudmusic",
            mediaId = "track-42",
            title = "Midnight City",
            artist = "M83",
            durationMs = 243_000L,
        )
        val doc = NextLyricDocument(
            trackKey = original.identityKey,
            sourceType = LyricSourceType.PROTOCOL_TIMED,
            lines = listOf(
                NextLyricLine(0L, 4000L, "Waiting in a car"),
                NextLyricLine(4000L, 8000L, "Waiting for a ride in the dark"),
            ),
        )

        // Player pushes live lyric into title and "Midnight City - M83" into artist.
        val btLyricUpdate = original.copy(
            title = "Waiting for a ride in the dark",
            artist = "Midnight City - M83",
        )
        val kept = LiveLyricIdentityGuard.resolve(original, btLyricUpdate, doc)
        assertTrue(kept.retainedPreviousIdentity)
        assertEquals("Midnight City", kept.effectiveTrack.title)
        assertEquals("Waiting for a ride in the dark", kept.extractedLiveLine)

        // Real track change with different mediaId must NOT be retained.
        val nextSong = NextTrackInfo(
            packageName = "com.netease.cloudmusic",
            mediaId = "track-99",
            title = "Waiting for a ride in the dark",
            artist = "Midnight City - M83",
            durationMs = 243_000L,
        )
        val skipped = LiveLyricIdentityGuard.resolve(original, nextSong, doc)
        assertFalse(skipped.retainedPreviousIdentity)
        assertEquals("track-99", skipped.effectiveTrack.mediaId)
        assertNull(skipped.extractedLiveLine)

        // Resolve cursor sanity check.
        val cursor = doc.resolveCursor(5000L)
        assertNotNull(cursor)
        assertEquals(1, cursor!!.lineIndex)
    }
}
