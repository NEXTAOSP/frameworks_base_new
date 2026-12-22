/*
 * Copyright (C) 2026 The PenguinOS Project
 * Copyright (C) 2026 The AuroraAOSP Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.volume.dialog.domain.interactor

import android.content.Context
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.volume.StyledVolumePanelLooks
import com.android.systemui.volume.VolumePanelLook
import com.android.systemui.volume.dialog.dagger.scope.VolumeDialogScope
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@VolumeDialogScope
class VolumeDialogExpansionInteractor
@Inject
constructor(
    @Application context: Context,
    volumePanelLooks: StyledVolumePanelLooks,
    expandedAudioTileDetailsFeatureInteractor: ExpandedAudioTileDetailsFeatureInteractor,
) {
    val look: VolumePanelLook? =
        if (expandedAudioTileDetailsFeatureInteractor.isEnabled()) {
            null
        } else {
            volumePanelLooks.current(context)
        }

    private val _isExpanded = MutableStateFlow(false)
    val isExpanded: StateFlow<Boolean> = _isExpanded.asStateFlow()

    fun toggle() {
        _isExpanded.value = !_isExpanded.value
    }
}
