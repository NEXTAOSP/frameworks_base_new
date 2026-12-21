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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.android.settingslib.spa.framework.theme.LocalPrismSpaArchetype
import com.android.settingslib.spa.framework.theme.LocalPrismSpaForceHost
import com.android.settingslib.spa.framework.theme.LocalPrismSpaPackId
import com.android.settingslib.spa.framework.theme.PrismSpaCapture
import com.android.settingslib.spa.framework.theme.PrismSpaCollector
import com.android.settingslib.spa.framework.theme.SettingsDimension
import com.android.settingslib.spa.framework.theme.settingsBackground
import com.android.settingslib.spa.framework.theme.shouldDelegateSpaToPrismHost
import org.prismengine.core.PrismHost
import org.prismengine.core.PrismShell

@Composable
fun HomeScaffold(title: String, content: @Composable () -> Unit) {
    val archetype = LocalPrismSpaArchetype.current
    val packId = LocalPrismSpaPackId.current
    val forceHost = LocalPrismSpaForceHost.current
    if (shouldDelegateSpaToPrismHost(archetype, packId, forceHost)) {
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
            PrismHost(
                shell = PrismShell(
                    title = title,
                    sections = sections,
                    selectedSection = effectiveSelected,
                    onSelectSection = { selectedSection = it },
                ),
                archetype = archetype,
                modifier = Modifier.fillMaxSize(),
            )
            return
        }
        if (!collector.captureCompleted) {
            return
        }
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(color = MaterialTheme.colorScheme.settingsBackground)
            .systemBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        Text(
            text = title,
            modifier = Modifier.padding(SettingsDimension.itemPadding),
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.headlineMedium,
        )

        content()
    }
}
