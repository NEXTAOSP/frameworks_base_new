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

package com.android.settingslib.spa.widget.scaffold

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.settingslib.spa.framework.compose.LocalNavController
import com.android.settingslib.spa.framework.theme.LocalPrismSpaArchetype
import com.android.settingslib.spa.framework.theme.LocalPrismSpaForceHost
import com.android.settingslib.spa.framework.theme.LocalPrismSpaPackId
import com.android.settingslib.spa.framework.theme.PrismSpaCapture
import com.android.settingslib.spa.framework.theme.PrismSpaCollector
import com.android.settingslib.spa.framework.theme.PrismSpaHost
import com.android.settingslib.spa.framework.theme.SettingsTheme
import com.android.settingslib.spa.framework.theme.shouldDelegateSpaToPrismHost
import com.android.settingslib.spa.widget.preference.Preference
import com.android.settingslib.spa.widget.preference.PreferenceModel
import org.prismengine.core.NodeLabel
import org.prismengine.core.PrismNode
import org.prismengine.core.PrismShell

/**
 * A [Scaffold] which content is scrollable and wrapped in a [Column].
 *
 * For example, this is for the pages with some preferences and is scrollable when the items out of
 * the screen.
 */
@Composable
fun RegularScaffold(
    title: String,
    isFirstLayerPageWhenEmbedded: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable () -> Unit,
) {
    val archetype = LocalPrismSpaArchetype.current
    val packId = LocalPrismSpaPackId.current
    val forceHost = LocalPrismSpaForceHost.current
    if (shouldDelegateSpaToPrismHost(archetype, packId, forceHost)) {
        val navController = LocalNavController.current
        val collector = remember { PrismSpaCollector() }
        PrismSpaCapture(
            collector = collector,
            defaultSectionTitle = title,
            content = content,
        )
        val sections = collector.sections
        if (sections.isNotEmpty()) {
            var selectedSection by remember { mutableStateOf(sections.first().id) }
            val effectiveSelected =
                if (sections.any { it.id == selectedSection }) selectedSection
                else sections.first().id
            val commands = remember(navController) {
                listOf(
                    PrismNode.Action(
                        label = NodeLabel(id = "spa_nav_back", title = "Back"),
                        invoke = { navController.navigateBack() },
                    )
                )
            }
            PrismSpaHost(
                shell = PrismShell(
                    title = title,
                    sections = sections,
                    selectedSection = effectiveSelected,
                    onSelectSection = { selectedSection = it },
                    commands = commands,
                ),
                modifier = Modifier.fillMaxSize(),
            )
            return
        }
        if (!collector.captureCompleted) {
            return
        }
    }
    SettingsScaffold(title, isFirstLayerPageWhenEmbedded, actions) { paddingValues ->
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Spacer(Modifier.height(paddingValues.calculateTopPadding()))
            content()
            Spacer(Modifier.height(paddingValues.calculateBottomPadding()))
        }
    }
}

@Preview
@Composable
private fun RegularScaffoldPreview() {
    SettingsTheme {
        RegularScaffold(title = "Display") {
            Preference(object : PreferenceModel {
                override val title = "Item 1"
            })
            Preference(object : PreferenceModel {
                override val title = "Item 2"
            })
        }
    }
}
