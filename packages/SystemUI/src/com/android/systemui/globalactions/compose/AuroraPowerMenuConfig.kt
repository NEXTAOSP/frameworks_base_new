/*
 * Copyright (C) 2026 The AuroraAOSP Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.globalactions.compose

import android.content.Context
import android.os.UserHandle
import android.provider.Settings
import com.android.systemui.globalactions.shared.model.GlobalActionType
import com.android.systemui.prism.PrismGlassConfig
import com.android.systemui.prism.PrismGlassParams
import com.android.systemui.prism.PrismSystemTheme

object AuroraPowerMenuConfig {
    const val SETTING_USE_COMPOSE = "global_actions_use_compose_dialog"
    const val SETTING_ACTIONS = "aurora_power_menu_actions"
    const val SETTING_VISUAL_STYLE = "aurora_power_menu_style"
    const val SETTING_COLUMNS = "aurora_power_menu_columns"
    const val SETTING_SLIDE_CONFIRM = "aurora_power_menu_slide_confirm"
    const val SETTING_SHOW_EDIT = "aurora_power_menu_show_edit"
    const val SETTING_USE_GLASS = "aurora_power_menu_glass"
    const val SETTING_CORNER_DP = "aurora_power_menu_corner_dp"
    const val SETTING_DIM_PCT = "aurora_power_menu_dim_pct"
    const val SETTING_ADVANCED_REBOOT_SECURED = "aurora_power_menu_advanced_reboot_secured"

    const val STYLE_PRISM_GLASS = 0
    const val STYLE_EXPRESSIVE = 1
    const val STYLE_MINIMAL_OUTLINE = 2

    const val DEFAULT_ACTIONS =
        "emergency|power|restart|lockdown|screenshot|torch|airplane|silent"

    @JvmStatic
    fun useComposeDialog(context: Context): Boolean {
        val explicit = Settings.Secure.getIntForUser(
            context.contentResolver,
            SETTING_USE_COMPOSE,
            -1,
            UserHandle.USER_CURRENT,
        )
        if (explicit == 0) return false
        if (explicit == 1) return true
        return PrismSystemTheme.powerMenu()?.useComposeDialog ?: true
    }

    @JvmStatic
    fun getUserActions(context: Context): List<GlobalActionType>? {
        val raw = Settings.Secure.getStringForUser(
            context.contentResolver,
            SETTING_ACTIONS,
            UserHandle.USER_CURRENT,
        )
        val effective = if (raw.isNullOrBlank()) DEFAULT_ACTIONS else raw
        val parsed = effective.split('|')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .mapNotNull { GlobalActionType.fromConfigKey(it) }
        return parsed.takeIf { it.isNotEmpty() }
    }

    @JvmStatic
    fun hasCustomScreenshot(context: Context): Boolean =
        getUserActions(context)?.contains(GlobalActionType.SCREENSHOT) == true

    @JvmStatic
    fun isAdvancedRebootSecuredAllowed(context: Context): Boolean =
        Settings.Secure.getIntForUser(
            context.contentResolver,
            SETTING_ADVANCED_REBOOT_SECURED,
            0,
            UserHandle.USER_CURRENT,
        ) == 1 || Settings.Secure.getIntForUser(
            context.contentResolver,
            "advanced_reboot_secured",
            0,
            UserHandle.USER_CURRENT,
        ) == 1

    fun visualStyle(context: Context): Int {
        val explicit = Settings.Secure.getIntForUser(
            context.contentResolver,
            SETTING_VISUAL_STYLE,
            -1,
            UserHandle.USER_CURRENT,
        )
        if (explicit in 0..2) return explicit
        return PrismSystemTheme.powerMenu()?.visualStyle ?: STYLE_PRISM_GLASS
    }

    fun columns(context: Context): Int {
        val explicit = Settings.Secure.getIntForUser(
            context.contentResolver,
            SETTING_COLUMNS,
            0,
            UserHandle.USER_CURRENT,
        )
        if (explicit in 2..4) return explicit
        return (PrismSystemTheme.powerMenu()?.columns ?: 4).coerceIn(2, 4)
    }

    fun slideToConfirm(context: Context): Boolean {
        val explicit = Settings.Secure.getIntForUser(
            context.contentResolver,
            SETTING_SLIDE_CONFIRM,
            -1,
            UserHandle.USER_CURRENT,
        )
        if (explicit == 0) return false
        if (explicit == 1) return true
        return PrismSystemTheme.powerMenu()?.slideToConfirm ?: true
    }

    fun showEditButton(context: Context): Boolean {
        val explicit = Settings.Secure.getIntForUser(
            context.contentResolver,
            SETTING_SHOW_EDIT,
            -1,
            UserHandle.USER_CURRENT,
        )
        if (explicit == 0) return false
        if (explicit == 1) return true
        return PrismSystemTheme.powerMenu()?.showEditButton ?: true
    }

    fun useGlass(context: Context): Boolean {
        val explicit = Settings.Secure.getIntForUser(
            context.contentResolver,
            SETTING_USE_GLASS,
            -1,
            UserHandle.USER_CURRENT,
        )
        if (explicit == 0) return false
        if (explicit == 1) return true
        return PrismSystemTheme.powerMenu()?.useGlass ?: true
    }

    internal fun resolveGlassParams(context: Context): PrismGlassParams? {
        if (!useGlass(context)) return null
        return PrismGlassConfig.paramsForPowerMenu()
    }

    fun cornerRadiusDp(context: Context): Int {
        val explicit = Settings.Secure.getIntForUser(
            context.contentResolver,
            SETTING_CORNER_DP,
            0,
            UserHandle.USER_CURRENT,
        )
        if (explicit > 0) return explicit.coerceIn(8, 36)
        return (PrismSystemTheme.powerMenu()?.cornerRadiusDp ?: 24).coerceIn(8, 36)
    }

    fun dimAlpha(context: Context): Float {
        val explicit = Settings.Secure.getIntForUser(
            context.contentResolver,
            SETTING_DIM_PCT,
            -1,
            UserHandle.USER_CURRENT,
        )
        if (explicit >= 0) return (explicit.coerceIn(0, 85) / 100f)
        return (PrismSystemTheme.powerMenu()?.dimAlpha ?: 0.42f).coerceIn(0f, 0.85f)
    }

    fun prismAccentColor(): Int? = PrismSystemTheme.powerMenu()?.accentColor
}
