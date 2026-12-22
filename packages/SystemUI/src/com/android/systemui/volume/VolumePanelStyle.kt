/*
 * Copyright (C) 2026 The PenguinOS Project
 * Copyright (C) 2026 The AuroraAOSP Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.volume

import android.content.Context
import android.os.UserHandle
import android.provider.Settings
import android.view.Gravity
import com.android.systemui.prism.PrismGlassConfig
import com.android.systemui.prism.PrismGlassParams
import com.android.systemui.prism.PrismSystemTheme
import com.android.systemui.res.R

enum class VolumePanelStyle(val value: Int) {
    DEFAULT(0),
    EXPANDABLE(1),
    ONE_UI(2),
    MYUI(3),
    COLOR_OS(4);

    val isCard: Boolean
        get() = this == ONE_UI || this == MYUI

    companion object {
        const val SETTING_STYLE = "aurora_volume_panel_style"
        const val SETTING_LEGACY_STYLE = "volume_panel_style"
        const val SETTING_ON_LEFT = "volume_panel_on_left"
        const val SETTING_TIMEOUT_MS = "aurora_volume_panel_timeout_ms"
        const val SETTING_GLASS = "aurora_volume_panel_glass"
        const val SETTING_CORNER_DP = "aurora_volume_panel_corner_dp"
        const val SETTING_COS_SLIM = "aurora_volume_panel_cos_slim"
        const val SETTING_COS_WIDEN = "aurora_volume_panel_cos_widen"

        fun fromValue(value: Int): VolumePanelStyle =
            entries.firstOrNull { it.value == value } ?: DEFAULT

        fun current(context: Context): VolumePanelStyle {
            val resolver = context.contentResolver
            val explicit = Settings.Secure.getIntForUser(
                resolver,
                SETTING_STYLE,
                -1,
                UserHandle.USER_CURRENT,
            )
            if (explicit >= 0) return fromValue(explicit)
            val legacy = Settings.Secure.getIntForUser(
                resolver,
                SETTING_LEGACY_STYLE,
                -1,
                UserHandle.USER_CURRENT,
            )
            if (legacy >= 0) return fromValue(legacy)
            val prism = PrismSystemTheme.volumePanel()
            return if (prism != null) fromValue(prism.style) else DEFAULT
        }

        fun isPanelOnLeft(context: Context): Boolean {
            val explicit = Settings.Secure.getIntForUser(
                context.contentResolver,
                SETTING_ON_LEFT,
                -1,
                UserHandle.USER_CURRENT,
            )
            if (explicit == 1) return true
            if (explicit == 0) return false
            PrismSystemTheme.volumePanel()?.onLeft?.let { return it }
            return Settings.Secure.getIntForUser(
                context.contentResolver,
                Settings.Secure.VOLUME_PANEL_ON_LEFT,
                0,
                UserHandle.USER_CURRENT,
            ) != 0
        }

        fun timeoutMs(context: Context): Int {
            val explicit = Settings.Secure.getIntForUser(
                context.contentResolver,
                SETTING_TIMEOUT_MS,
                0,
                UserHandle.USER_CURRENT,
            )
            if (explicit > 0) return explicit.coerceIn(1500, 10_000)
            val prism = PrismSystemTheme.volumePanel()?.timeoutMs ?: 0
            return if (prism > 0) prism.coerceIn(1500, 10_000) else 0
        }

        fun useGlass(context: Context): Boolean {
            val explicit = Settings.Secure.getIntForUser(
                context.contentResolver,
                SETTING_GLASS,
                -1,
                UserHandle.USER_CURRENT,
            )
            if (explicit == 0) return false
            if (explicit == 1) return true
            return PrismSystemTheme.volumePanel()?.useGlass ?: true
        }

        internal fun resolveGlassParams(context: Context): PrismGlassParams? {
            if (!useGlass(context)) return null
            return PrismGlassConfig.paramsForVolumePanel()
        }

        fun cornerRadiusOverrideDp(context: Context): Int {
            val explicit = Settings.Secure.getIntForUser(
                context.contentResolver,
                SETTING_CORNER_DP,
                0,
                UserHandle.USER_CURRENT,
            )
            if (explicit > 0) return explicit.coerceIn(4, 36)
            val prism = PrismSystemTheme.volumePanel()?.cornerRadiusDp ?: 0
            return if (prism > 0) prism.coerceIn(4, 36) else 0
        }

        fun cosSlimAnimation(context: Context): Boolean {
            val explicit = Settings.Secure.getIntForUser(
                context.contentResolver,
                SETTING_COS_SLIM,
                -1,
                UserHandle.USER_CURRENT,
            )
            if (explicit == 0) return false
            if (explicit == 1) return true
            return PrismSystemTheme.volumePanel()?.cosSlimAnimation ?: true
        }

        fun cosTouchWiden(context: Context): Boolean {
            val explicit = Settings.Secure.getIntForUser(
                context.contentResolver,
                SETTING_COS_WIDEN,
                -1,
                UserHandle.USER_CURRENT,
            )
            if (explicit == 0) return false
            if (explicit == 1) return true
            return PrismSystemTheme.volumePanel()?.cosTouchWiden ?: true
        }

        fun prismActiveColor(): Int? = PrismSystemTheme.volumePanel()?.activeColor

        fun prismInactiveColor(): Int? = PrismSystemTheme.volumePanel()?.inactiveColor
    }
}
