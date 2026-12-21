/*
 * Copyright (C) 2022 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.settingslib.spa.framework.theme

import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.android.settingslib.spa.framework.common.SpaEnvironmentFactory
import org.prismengine.core.BaselineMd3eArchetype
import org.prismengine.core.applyPrismFonts
import org.prismengine.core.resolvePrismColorScheme
import org.prismengine.core.resolvePrismFontFamily
import org.prismengine.runtime.PackSnapshot
import org.prismengine.runtime.PrismThemePublication
import org.prismengine.runtime.archetype

/**
 * The Material 3 Theme for Settings, overlaid by PrismEngine when active.
 */
@Composable
fun SettingsTheme(content: @Composable () -> Unit) {
    val isDarkTheme = isSystemInDarkTheme()
    val context = LocalContext.current
    val updates = remember(context.applicationContext) {
        PrismThemePublication.observe(context.applicationContext)
    }
    val snapshot by updates.collectAsState(initial = PackSnapshot())
    val pack = snapshot.pack
    val slice = remember(pack, context.packageName) {
        pack?.resolveForApp(context.packageName)
    }
    val forceHost = remember(context) {
        runCatching {
            Settings.Secure.getInt(context.contentResolver, "prism_settings_force_host", 0) != 0
        }.getOrDefault(false)
    }
    val resolvedArchetype = remember(snapshot, context.packageName) {
        runCatching { snapshot.archetype(context.packageName) }.getOrDefault(BaselineMd3eArchetype)
    }
    val isBaselinePack = pack == null || pack.manifest.id == BaselineMd3eArchetype.ID
    val archetype = if (forceHost && isBaselinePack) BaselineMd3eArchetype else resolvedArchetype
    val baseColorScheme = materialColorScheme(isDarkTheme)
    val followHostColors = remember(context) {
        runCatching {
            Settings.Secure.getInt(context.contentResolver, "prism_follow_system_colors", 1) != 0
        }.getOrDefault(true)
    }
    val effectiveColorScheme = if (slice != null) {
        resolvePrismColorScheme(
            slice.appearance,
            isDarkTheme,
            hostColorScheme = baseColorScheme,
            followHostColors = followHostColors,
        )
    } else {
        baseColorScheme
    }
    val baseTypography = rememberSettingsTypography()
    val effectiveTypography = if (pack != null && slice != null) {
        val bodyFont = remember(pack, slice.appearance.font) {
            resolvePrismFontFamily(slice.appearance.font, pack::resource)
        }
        val displayFont = remember(pack, slice.appearance.displayFont) {
            resolvePrismFontFamily(slice.appearance.displayFont, pack::resource)
        }
        remember(baseTypography, bodyFont, displayFont) {
            applyPrismFonts(baseTypography, bodyFont, displayFont)
        }
    } else {
        baseTypography
    }

    MaterialTheme(
        colorScheme = effectiveColorScheme,
        typography = effectiveTypography,
    ) {
        CompositionLocalProvider(
            LocalPrismSpaAppearance provides slice?.appearance,
            LocalPrismSpaArchetype provides archetype,
            LocalPrismSpaPackId provides pack?.manifest?.id,
            LocalPrismSpaForceHost provides forceHost,
            LocalContentColor provides MaterialTheme.colorScheme.onSurface,
        ) {
            content()
        }
    }
}

val isSpaExpressiveEnabled by lazy {
    SpaEnvironmentFactory.optionalInstance?.isSpaExpressiveEnabled ?: true
}
