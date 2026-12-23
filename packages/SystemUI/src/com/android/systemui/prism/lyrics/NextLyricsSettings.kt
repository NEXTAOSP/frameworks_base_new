// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism.lyrics

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Display mode on the lockscreen. */
enum class LockscreenLyricsMode(val value: Int) {
    /** Immersive full-layout switching smoothly between lyrics & artwork. */
    IMMERSIVE_AUTO(0),
    /** Always prioritize multi-line synced lyrics on lockscreen. */
    LYRICS_FIRST(1),
    /** Keep large artwork front and center; tap to reveal full lyrics. */
    ARTWORK_FIRST(2),
    /** Minimal compact lyric bar below the lockscreen clock. */
    COMPACT_ONLY(3);

    companion object {
        fun fromInt(v: Int): LockscreenLyricsMode = entries.firstOrNull { it.value == v } ?: IMMERSIVE_AUTO
    }
}

/** AOD display policy for lockscreen lyrics. */
enum class AodLyricsMode(val value: Int) {
    HIDE(0),
    SINGLE_LINE_MINIMAL(1);

    companion object {
        fun fromInt(v: Int): AodLyricsMode = entries.firstOrNull { it.value == v } ?: SINGLE_LINE_MINIMAL
    }
}

/** Immutable runtime configuration backed by `Settings.Secure`. */
data class NextLyricsConfig(
    val masterEnabled: Boolean = true,
    val lockscreenEnabled: Boolean = true,
    val statusBarEnabled: Boolean = true,
    val wordByWordEnabled: Boolean = true,
    val translationEnabled: Boolean = true,
    val duetAlignmentEnabled: Boolean = true,
    val artworkAmbientEnabled: Boolean = true,
    val ambientIntensityPercent: Int = 75,
    val lockscreenMode: LockscreenLyricsMode = LockscreenLyricsMode.IMMERSIVE_AUTO,
    val aodMode: AodLyricsMode = AodLyricsMode.SINGLE_LINE_MINIMAL,
    val fontScalePercent: Int = 100,
    val lockscreenTopMarginDp: Int = 112,
    val lockscreenBottomMarginDp: Int = 168,
    val statusBarMaxWidthDp: Int = 148,
    val stripOpeningCredits: Boolean = true,
    val notificationTickerEnabled: Boolean = true,
    val allowedPackages: Set<String> = emptySet(),
) {
    val effectiveLockscreenEnabled: Boolean get() = masterEnabled && lockscreenEnabled
    val effectiveStatusBarEnabled: Boolean get() = masterEnabled && statusBarEnabled

    fun isPackageAllowed(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (allowedPackages.isEmpty()) return true
        return allowedPackages.contains(packageName.trim())
    }
}

/** `Settings.Secure` keys and live observer for NEXTAOSP Native Live Lyrics. */
object NextLyricsSettingsKeys {
    const val MASTER_ENABLED = "next_lyrics_enabled"
    const val LOCKSCREEN_ENABLED = "next_lyrics_lockscreen_enabled"
    const val STATUS_BAR_ENABLED = "next_lyrics_statusbar_enabled"
    const val WORD_BY_WORD = "next_lyrics_word_by_word"
    const val TRANSLATION_ENABLED = "next_lyrics_translation_enabled"
    const val DUET_ALIGNMENT = "next_lyrics_duet_alignment"
    const val ARTWORK_AMBIENT = "next_lyrics_artwork_ambient"
    const val AMBIENT_INTENSITY = "next_lyrics_ambient_intensity"
    const val LOCKSCREEN_MODE = "next_lyrics_lockscreen_mode"
    const val AOD_MODE = "next_lyrics_aod_mode"
    const val FONT_SCALE = "next_lyrics_font_scale"
    const val LOCKSCREEN_TOP_MARGIN_DP = "next_lyrics_lockscreen_top_margin_dp"
    const val LOCKSCREEN_BOTTOM_MARGIN_DP = "next_lyrics_lockscreen_bottom_margin_dp"
    const val STATUS_BAR_MAX_WIDTH_DP = "next_lyrics_statusbar_max_width_dp"
    const val STRIP_OPENING_CREDITS = "next_lyrics_strip_opening_credits"
    const val NOTIFICATION_TICKER_ENABLED = "next_lyrics_notification_ticker_enabled"
    const val PACKAGE_ALLOWLIST = "next_lyrics_package_allowlist"

    val ALL_KEYS = listOf(
        MASTER_ENABLED,
        LOCKSCREEN_ENABLED,
        STATUS_BAR_ENABLED,
        WORD_BY_WORD,
        TRANSLATION_ENABLED,
        DUET_ALIGNMENT,
        ARTWORK_AMBIENT,
        AMBIENT_INTENSITY,
        LOCKSCREEN_MODE,
        AOD_MODE,
        FONT_SCALE,
        LOCKSCREEN_TOP_MARGIN_DP,
        LOCKSCREEN_BOTTOM_MARGIN_DP,
        STATUS_BAR_MAX_WIDTH_DP,
        STRIP_OPENING_CREDITS,
        NOTIFICATION_TICKER_ENABLED,
        PACKAGE_ALLOWLIST,
    )
}

/** Observes `Settings.Secure` keys and exposes hot-reloading [NextLyricsConfig]. */
class NextLyricsSettingsController(
    private val context: Context,
    handler: Handler = Handler(Looper.getMainLooper()),
) {
    private val resolver: ContentResolver = context.contentResolver
    private val _config = MutableStateFlow(readSnapshot())
    val config: StateFlow<NextLyricsConfig> = _config.asStateFlow()

    private var registered = false

    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            refresh()
        }
    }

    fun start() {
        if (registered) return
        registered = true
        for (key in NextLyricsSettingsKeys.ALL_KEYS) {
            runCatching {
                resolver.registerContentObserver(
                    Settings.Secure.getUriFor(key),
                    false,
                    observer,
                    UserHandle.USER_ALL,
                )
            }
        }
        refresh()
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { resolver.unregisterContentObserver(observer) }
    }

    fun refresh() {
        _config.value = readSnapshot()
    }

    private fun readSnapshot(): NextLyricsConfig {
        val allowRaw = getString(NextLyricsSettingsKeys.PACKAGE_ALLOWLIST)
        val allowSet = allowRaw.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

        return NextLyricsConfig(
            masterEnabled = getBool(NextLyricsSettingsKeys.MASTER_ENABLED, true),
            lockscreenEnabled = getBool(NextLyricsSettingsKeys.LOCKSCREEN_ENABLED, true),
            statusBarEnabled = getBool(NextLyricsSettingsKeys.STATUS_BAR_ENABLED, true),
            wordByWordEnabled = getBool(NextLyricsSettingsKeys.WORD_BY_WORD, true),
            translationEnabled = getBool(NextLyricsSettingsKeys.TRANSLATION_ENABLED, true),
            duetAlignmentEnabled = getBool(NextLyricsSettingsKeys.DUET_ALIGNMENT, true),
            artworkAmbientEnabled = getBool(NextLyricsSettingsKeys.ARTWORK_AMBIENT, true),
            ambientIntensityPercent = getInt(NextLyricsSettingsKeys.AMBIENT_INTENSITY, 75)
                .coerceIn(0, 100),
            lockscreenMode = LockscreenLyricsMode.fromInt(
                getInt(NextLyricsSettingsKeys.LOCKSCREEN_MODE, 0)
            ),
            aodMode = AodLyricsMode.fromInt(
                getInt(NextLyricsSettingsKeys.AOD_MODE, 1)
            ),
            fontScalePercent = getInt(NextLyricsSettingsKeys.FONT_SCALE, 100)
                .coerceIn(80, 140),
            lockscreenTopMarginDp = getInt(NextLyricsSettingsKeys.LOCKSCREEN_TOP_MARGIN_DP, 112)
                .coerceIn(0, 320),
            lockscreenBottomMarginDp = getInt(NextLyricsSettingsKeys.LOCKSCREEN_BOTTOM_MARGIN_DP, 168)
                .coerceIn(0, 320),
            statusBarMaxWidthDp = getInt(NextLyricsSettingsKeys.STATUS_BAR_MAX_WIDTH_DP, 148)
                .coerceIn(80, 220),
            stripOpeningCredits = getBool(NextLyricsSettingsKeys.STRIP_OPENING_CREDITS, true),
            notificationTickerEnabled = getBool(NextLyricsSettingsKeys.NOTIFICATION_TICKER_ENABLED, true),
            allowedPackages = allowSet,
        )
    }

    private fun getBool(key: String, default: Boolean): Boolean {
        val defInt = if (default) 1 else 0
        return runCatching {
            Settings.Secure.getIntForUser(resolver, key, defInt, UserHandle.USER_CURRENT) != 0
        }.getOrDefault(default)
    }

    private fun getInt(key: String, default: Int): Int {
        return runCatching {
            Settings.Secure.getIntForUser(resolver, key, default, UserHandle.USER_CURRENT)
        }.getOrDefault(default)
    }

    private fun getString(key: String): String {
        return runCatching {
            Settings.Secure.getStringForUser(resolver, key, UserHandle.USER_CURRENT)
        }.getOrNull().orEmpty()
    }
}
