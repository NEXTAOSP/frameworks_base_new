// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism.lyrics

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import kotlin.math.abs

/**
 * Clean-room, dependency-free multi-format timed lyric parser for NEXTAOSP.
 *
 * Supported formats:
 * - Standard LRC (`[mm:ss.xx]text`, multi-timestamp lines, `[offset:ms]`, inline translations)
 * - Enhanced LRC word timing (`<mm:ss.xx>word`)
 * - YRC word timing (`[lineStart,lineDur](wordStart,wordDur,0)word`)
 * - QRC word timing (`[lineStart,lineDur]word(wordStart,wordDur)`)
 * - TTML (`<p begin="..." end="..." ttm:agent="..."><span>...</span></p>`)
 */
object NextLyricParser {

    private const val DEFAULT_TAIL_DURATION_MS = 5000L
    private const val TRANSLATION_MATCH_WINDOW_MS = 650L
    private const val MAX_OPENING_CREDIT_LINES = 5
    private const val MAX_OPENING_CREDIT_TIME_MS = 18_000L

    private val OFFSET_REGEX = Regex("""^\[offset:([+-]?\d+)]""", RegexOption.IGNORE_CASE)
    private val YRC_LINE_REGEX = Regex("""^\[(\d+),(\d+)](.*)$""")
    private val YRC_WORD_REGEX = Regex("""\((\d+),(\d+)(?:,\d+)?\)([^(]*)""")
    private val QRC_WORD_REGEX = Regex("""([^(]+)\((\d+),(\d+)\)""")
    private val LRC_TAG_REGEX = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val ENHANCED_WORD_REGEX = Regex("""<(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?>([^<]*)""")
    private val DUET_PREFIX_REGEX = Regex("""^(v1|v2|bg)\s*:\s*""", RegexOption.IGNORE_CASE)
    private val CREDIT_LINE_REGEX = Regex(
        """^(作词|作曲|编曲|制作人|混音|母带|录音|和声|吉他|贝斯|鼓|弦乐|监制|出品|词|曲|词/曲|词曲|演唱|歌手|lyricist|composer|arranger|producer|mixed\s*by|mastered\s*by|written\s*by)\s*[:：]""",
        RegexOption.IGNORE_CASE,
    )

    fun parse(
        rawLyrics: String?,
        rawTranslation: String? = null,
        stripOpeningCredits: Boolean = true,
    ): List<NextLyricLine> {
        val text = rawLyrics?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()

        val parsed = when {
            looksLikeTtml(text) -> parseTtml(text)
            looksLikeYrc(text) -> parseYrc(text)
            looksLikeQrc(text) -> parseQrc(text)
            else -> parseLrc(text)
        }
        if (parsed.isEmpty()) return emptyList()

        val withTiming = finalizeTimings(parsed)
        val merged = if (!rawTranslation.isNullOrBlank()) {
            val transLines = parseLrc(rawTranslation)
            mergeExternalTranslations(withTiming, transLines)
        } else {
            withTiming
        }

        return if (stripOpeningCredits) stripLeadingCredits(merged) else merged
    }

    private fun looksLikeTtml(text: String): Boolean {
        val head = text.take(512).lowercase()
        return head.contains("<tt") || (head.contains("<p ") && head.contains("begin="))
    }

    private fun looksLikeYrc(text: String): Boolean {
        return text.lineSequence()
            .take(20)
            .any { line ->
                val m = YRC_LINE_REGEX.matchEntire(line.trim())
                m != null && YRC_WORD_REGEX.containsMatchIn(m.groupValues[3])
            }
    }

    private fun looksLikeQrc(text: String): Boolean {
        return text.lineSequence()
            .take(20)
            .any { line ->
                val m = YRC_LINE_REGEX.matchEntire(line.trim())
                m != null && !m.groupValues[3].startsWith("(") && QRC_WORD_REGEX.containsMatchIn(m.groupValues[3])
            }
    }

    private fun parseYrc(raw: String): List<NextLyricLine> {
        val out = ArrayList<NextLyricLine>()
        for (rawLine in raw.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("{")) continue
            val m = YRC_LINE_REGEX.matchEntire(trimmed) ?: continue
            val lineStart = m.groupValues[1].toLongOrNull() ?: continue
            val lineDur = m.groupValues[2].toLongOrNull() ?: 0L
            val body = m.groupValues[3]

            val words = ArrayList<NextLyricWord>()
            val sb = StringBuilder()
            for (wm in YRC_WORD_REGEX.findAll(body)) {
                val wStart = wm.groupValues[1].toLongOrNull() ?: continue
                val wDur = wm.groupValues[2].toLongOrNull() ?: 0L
                val token = wm.groupValues[3]
                if (token.isEmpty()) continue
                words.add(NextLyricWord(token, wStart, wStart + wDur.coerceAtLeast(1L)))
                sb.append(token)
            }
            val fullText = sb.toString().trim()
            if (fullText.isEmpty()) continue
            val (side, cleanText) = extractDuetPrefix(fullText)
            val lineEnd = (lineStart + lineDur).coerceAtLeast(
                words.lastOrNull()?.endMs ?: (lineStart + 1L)
            )
            out.add(
                NextLyricLine(
                    startMs = lineStart,
                    endMs = lineEnd,
                    text = cleanText,
                    side = side,
                    words = if (cleanText == fullText) words else emptyList(),
                )
            )
        }
        return out
    }

    private fun parseQrc(raw: String): List<NextLyricLine> {
        val out = ArrayList<NextLyricLine>()
        for (rawLine in raw.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            val m = YRC_LINE_REGEX.matchEntire(trimmed) ?: continue
            val lineStart = m.groupValues[1].toLongOrNull() ?: continue
            val lineDur = m.groupValues[2].toLongOrNull() ?: 0L
            val body = m.groupValues[3]

            val words = ArrayList<NextLyricWord>()
            val sb = StringBuilder()
            for (wm in QRC_WORD_REGEX.findAll(body)) {
                val token = wm.groupValues[1]
                val wStart = wm.groupValues[2].toLongOrNull() ?: continue
                val wDur = wm.groupValues[3].toLongOrNull() ?: 0L
                if (token.isEmpty()) continue
                words.add(NextLyricWord(token, wStart, wStart + wDur.coerceAtLeast(1L)))
                sb.append(token)
            }
            val fullText = sb.toString().trim()
            if (fullText.isEmpty()) continue
            val (side, cleanText) = extractDuetPrefix(fullText)
            val lineEnd = (lineStart + lineDur).coerceAtLeast(
                words.lastOrNull()?.endMs ?: (lineStart + 1L)
            )
            out.add(
                NextLyricLine(
                    startMs = lineStart,
                    endMs = lineEnd,
                    text = cleanText,
                    side = side,
                    words = if (cleanText == fullText) words else emptyList(),
                )
            )
        }
        return out
    }

    private fun parseLrc(raw: String): List<NextLyricLine> {
        var offsetMs = 0L
        val entries = ArrayList<NextLyricLine>()

        for (rawLine in raw.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue

            val offsetMatch = OFFSET_REGEX.find(trimmed)
            if (offsetMatch != null) {
                offsetMs = offsetMatch.groupValues[1].toLongOrNull() ?: 0L
                continue
            }

            val tags = LRC_TAG_REGEX.findAll(trimmed).toList()
            if (tags.isEmpty()) continue

            val lastTagEnd = tags.last().range.last + 1
            val contentRaw = trimmed.substring(lastTagEnd).trim()
            if (contentRaw.isEmpty()) continue

            val wordMatches = ENHANCED_WORD_REGEX.findAll(contentRaw).toList()
            val parsedWords = ArrayList<NextLyricWord>()
            val plainText = if (wordMatches.isNotEmpty()) {
                val sb = StringBuilder()
                for (i in wordMatches.indices) {
                    val wm = wordMatches[i]
                    val wStart = (toMillis(wm.groupValues[1], wm.groupValues[2], wm.groupValues[3]) + offsetMs)
                        .coerceAtLeast(0L)
                    val token = wm.groupValues[4]
                    if (token.isEmpty()) continue
                    val nextStart = if (i + 1 < wordMatches.size) {
                        (toMillis(
                            wordMatches[i + 1].groupValues[1],
                            wordMatches[i + 1].groupValues[2],
                            wordMatches[i + 1].groupValues[3],
                        ) + offsetMs).coerceAtLeast(wStart + 1L)
                    } else {
                        wStart + 450L
                    }
                    parsedWords.add(NextLyricWord(token, wStart, nextStart))
                    sb.append(token)
                }
                sb.toString().trim()
            } else {
                contentRaw
            }

            if (plainText.isEmpty()) continue
            val (side, cleanText) = extractDuetPrefix(plainText)

            for (tag in tags) {
                val startMs = (toMillis(tag.groupValues[1], tag.groupValues[2], tag.groupValues[3]) + offsetMs)
                    .coerceAtLeast(0L)
                entries.add(
                    NextLyricLine(
                        startMs = startMs,
                        endMs = parsedWords.lastOrNull()?.endMs ?: startMs,
                        text = cleanText,
                        side = side,
                        words = if (tags.size == 1 && cleanText == plainText) parsedWords else emptyList(),
                    )
                )
            }
        }

        if (entries.isEmpty()) return emptyList()
        entries.sortBy { it.startMs }

        // Merge same-timestamp adjacent lines as primary + translation (standard bilingual LRC).
        val merged = ArrayList<NextLyricLine>(entries.size)
        for (entry in entries) {
            val prev = merged.lastOrNull()
            if (prev != null &&
                prev.startMs == entry.startMs &&
                prev.translation == null &&
                !prev.text.equals(entry.text, ignoreCase = true)
            ) {
                merged[merged.lastIndex] = prev.copy(translation = entry.text)
            } else {
                merged.add(entry)
            }
        }
        return merged
    }

    private fun parseTtml(raw: String): List<NextLyricLine> {
        val lines = ArrayList<NextLyricLine>()
        val agentOrder = LinkedHashMap<String, Int>()
        runCatching {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(StringReader(raw))

            var inParagraph = false
            var pStartMs = -1L
            var pEndMs = -1L
            var pAgent = ""
            val pWords = ArrayList<NextLyricWord>()
            val pText = StringBuilder()
            var pTranslation: String? = null

            var inSpan = false
            var spanStartMs = -1L
            var spanEndMs = -1L
            var spanRole = ""
            val spanText = StringBuilder()

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val tag = parser.name.substringAfter(':').lowercase()
                        if (tag == "p") {
                            inParagraph = true
                            pStartMs = parseTtmlTime(attr(parser, "begin"))
                            pEndMs = parseTtmlTime(attr(parser, "end"))
                            pAgent = attr(parser, "ttm:agent") ?: attr(parser, "agent") ?: ""
                            if (pAgent.isNotEmpty() && !agentOrder.containsKey(pAgent)) {
                                agentOrder[pAgent] = agentOrder.size
                            }
                            pWords.clear()
                            pText.setLength(0)
                            pTranslation = null
                        } else if (tag == "span" && inParagraph) {
                            inSpan = true
                            spanStartMs = parseTtmlTime(attr(parser, "begin"))
                            spanEndMs = parseTtmlTime(attr(parser, "end"))
                            spanRole = (attr(parser, "ttm:role") ?: attr(parser, "role") ?: "").lowercase()
                            spanText.setLength(0)
                        }
                    }

                    XmlPullParser.TEXT -> {
                        val t = parser.text.orEmpty()
                        if (inSpan) {
                            spanText.append(t)
                        } else if (inParagraph) {
                            pText.append(t)
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        val tag = parser.name.substringAfter(':').lowercase()
                        if (tag == "span" && inSpan) {
                            val token = spanText.toString()
                            if (spanRole == "x-translation" || spanRole == "translation") {
                                val cleaned = token.trim()
                                if (cleaned.isNotEmpty()) {
                                    pTranslation = cleaned
                                }
                            } else if (token.isNotEmpty()) {
                                if (spanStartMs >= 0L) {
                                    val wEnd = if (spanEndMs > spanStartMs) spanEndMs else spanStartMs + 250L
                                    pWords.add(NextLyricWord(token, spanStartMs, wEnd))
                                }
                                pText.append(token)
                            }
                            inSpan = false
                        } else if (tag == "p" && inParagraph) {
                            val full = pText.toString().replace(Regex("\\s+"), " ").trim()
                            val start = if (pStartMs >= 0L) pStartMs else pWords.firstOrNull()?.startMs ?: -1L
                            if (full.isNotEmpty() && start >= 0L) {
                                val end = when {
                                    pEndMs > start -> pEndMs
                                    pWords.isNotEmpty() -> pWords.last().endMs
                                    else -> start + DEFAULT_TAIL_DURATION_MS
                                }
                                val side = when (agentOrder[pAgent]) {
                                    null -> LyricSide.CENTER
                                    0 -> LyricSide.LEFT
                                    else -> LyricSide.RIGHT
                                }
                                lines.add(
                                    NextLyricLine(
                                        startMs = start,
                                        endMs = end,
                                        text = full,
                                        translation = pTranslation,
                                        side = side,
                                        words = pWords.toList(),
                                    )
                                )
                            }
                            inParagraph = false
                        }
                    }
                }
                event = parser.next()
            }
        }

        // Collapse to CENTER if the TTML file only declares a single vocalist agent.
        if (agentOrder.size <= 1) {
            return lines.map { it.copy(side = LyricSide.CENTER) }
        }
        return lines
    }

    private fun finalizeTimings(raw: List<NextLyricLine>): List<NextLyricLine> {
        val sorted = raw.sortedBy { it.startMs }
        return sorted.mapIndexed { idx, line ->
            val nextStart = sorted.getOrNull(idx + 1)?.startMs
            val computedEnd = when {
                line.endMs > line.startMs -> {
                    if (nextStart != null && nextStart > line.startMs) {
                        minOf(line.endMs, nextStart)
                    } else {
                        line.endMs
                    }
                }
                nextStart != null && nextStart > line.startMs -> nextStart
                else -> line.startMs + DEFAULT_TAIL_DURATION_MS
            }
            line.copy(endMs = computedEnd.coerceAtLeast(line.startMs + 1L))
        }
    }

    private fun mergeExternalTranslations(
        primary: List<NextLyricLine>,
        translations: List<NextLyricLine>,
    ): List<NextLyricLine> {
        if (translations.isEmpty()) return primary
        val used = BooleanArray(translations.size)
        return primary.map { line ->
            if (!line.translation.isNullOrBlank()) return@map line
            var bestIdx = -1
            var bestDelta = Long.MAX_VALUE
            for (i in translations.indices) {
                if (used[i]) continue
                val delta = abs(translations[i].startMs - line.startMs)
                if (delta <= TRANSLATION_MATCH_WINDOW_MS && delta < bestDelta) {
                    bestDelta = delta
                    bestIdx = i
                }
            }
            if (bestIdx >= 0) {
                used[bestIdx] = true
                val t = translations[bestIdx].text.trim()
                if (t.isNotEmpty() && !t.equals(line.text, ignoreCase = true)) {
                    line.copy(translation = t)
                } else {
                    line
                }
            } else {
                line
            }
        }
    }

    private fun stripLeadingCredits(lines: List<NextLyricLine>): List<NextLyricLine> {
        if (lines.size <= 2) return lines
        var dropCount = 0
        for (i in 0 until minOf(MAX_OPENING_CREDIT_LINES, lines.size - 1)) {
            val line = lines[i]
            if (line.startMs > MAX_OPENING_CREDIT_TIME_MS) break
            if (CREDIT_LINE_REGEX.containsMatchIn(line.text.trim())) {
                dropCount = i + 1
            } else {
                break
            }
        }
        return if (dropCount > 0) lines.drop(dropCount) else lines
    }

    private fun extractDuetPrefix(text: String): Pair<LyricSide, String> {
        val m = DUET_PREFIX_REGEX.find(text) ?: return LyricSide.CENTER to text
        val side = when (m.groupValues[1].lowercase()) {
            "v1" -> LyricSide.LEFT
            "v2", "bg" -> LyricSide.RIGHT
            else -> LyricSide.CENTER
        }
        val cleaned = text.substring(m.range.last + 1).trim()
        return side to cleaned.ifEmpty { text }
    }

    private fun toMillis(minStr: String, secStr: String, fracStr: String): Long {
        val min = minStr.toLongOrNull() ?: 0L
        val sec = secStr.toLongOrNull() ?: 0L
        val ms = when (fracStr.length) {
            0 -> 0L
            1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
            2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
            else -> fracStr.take(3).toLongOrNull() ?: 0L
        }
        return min * 60_000L + sec * 1000L + ms
    }

    private fun parseTtmlTime(raw: String?): Long {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return -1L
        if (s.endsWith("ms")) {
            return s.dropLast(2).toDoubleOrNull()?.toLong() ?: -1L
        }
        if (s.endsWith("s")) {
            return ((s.dropLast(1).toDoubleOrNull() ?: return -1L) * 1000.0).toLong()
        }
        val parts = s.split(':')
        return when (parts.size) {
            2 -> {
                val m = parts[0].toLongOrNull() ?: return -1L
                val sec = parts[1].toDoubleOrNull() ?: return -1L
                m * 60_000L + (sec * 1000.0).toLong()
            }
            3 -> {
                val h = parts[0].toLongOrNull() ?: return -1L
                val m = parts[1].toLongOrNull() ?: return -1L
                val sec = parts[2].toDoubleOrNull() ?: return -1L
                h * 3_600_000L + m * 60_000L + (sec * 1000.0).toLong()
            }
            else -> s.toDoubleOrNull()?.let { (it * 1000.0).toLong() } ?: -1L
        }
    }

    private fun attr(parser: XmlPullParser, name: String): String? {
        for (i in 0 until parser.attributeCount) {
            if (parser.getAttributeName(i) == name) {
                return parser.getAttributeValue(i)
            }
        }
        return null
    }
}
