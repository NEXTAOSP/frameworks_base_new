/*
 * Copyright (C) 2026 The AuroraAOSP Project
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

package com.android.systemui.aurora.keymapper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.UserHandle
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.qs.QSHost
import com.android.systemui.statusbar.CommandQueue
import dagger.Lazy
import javax.inject.Inject

/**
 * SystemUI entry point for Aurora KeyMapper v2 visual feedback, staged haptics, and QS/SystemUI
 * action execution.
 */
@SysUISingleton
class AuroraKeyFeedbackStartable @Inject constructor(
    private val context: Context,
    private val windowManager: WindowManager,
    @Main private val mainHandler: Handler,
    qsHostLazy: Lazy<QSHost>,
    commandQueueLazy: Lazy<CommandQueue>,
) : CoreStartable {

    private val overlay = AuroraKeyFeedbackOverlay(context, windowManager, mainHandler)
    private val haptics = AuroraKeyHaptics(context)
    private val executor = AuroraKeyActionExecutor(context, mainHandler, qsHostLazy, commandQueueLazy)

    @Volatile
    private var config: AuroraKeyFeedbackConfig = AuroraKeyFeedbackConfig()

    private val configObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            config = AuroraKeyFeedbackConfig.load(context)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                ACTION_FEEDBACK -> {
                    val keyCode = intent.getIntExtra("keycode", KeyEvent.KEYCODE_UNKNOWN)
                    val phase = intent.getStringExtra("phase") ?: "down"
                    val overrideJson = intent.getStringExtra("haptic_override")
                    val cfg = config
                    overlay.onKeyPhase(keyCode, phase, cfg.visual)
                    haptics.playPhase(cfg.haptics, phase, overrideJson)
                }
                ACTION_PREVIEW -> {
                    val keyCode = intent.getIntExtra("keycode", KeyEvent.KEYCODE_VOLUME_UP)
                    val previewRaw = intent.getStringExtra("config_json")
                    val cfg = if (!previewRaw.isNullOrEmpty()) {
                        AuroraKeyFeedbackConfig.parse(previewRaw)
                    } else {
                        AuroraKeyFeedbackConfig.load(context)
                    }
                    val waveform = intent.getStringExtra("test_waveform")
                    val intensity = intent.getFloatExtra("test_intensity", 0.75f)
                    if (!waveform.isNullOrEmpty()) {
                        haptics.playWaveform(waveform, intensity)
                    } else {
                        overlay.showPreview(keyCode, cfg.visual)
                        haptics.playPhase(cfg.haptics, "down")
                    }
                }
                ACTION_KEY_ACTION -> {
                    val type = intent.getStringExtra("action_type") ?: return
                    val arg = intent.getStringExtra("action_arg") ?: ""
                    executor.execute(type, arg)
                }
            }
        }
    }

    override fun start() {
        config = AuroraKeyFeedbackConfig.load(context)
        context.contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(AuroraKeyFeedbackConfig.SETTING_KEY),
            false,
            configObserver,
            UserHandle.USER_ALL,
        )
        val filter = IntentFilter().apply {
            addAction(ACTION_FEEDBACK)
            addAction(ACTION_PREVIEW)
            addAction(ACTION_KEY_ACTION)
        }
        context.registerReceiverAsUser(
            receiver,
            UserHandle.ALL,
            filter,
            null,
            mainHandler,
            Context.RECEIVER_EXPORTED,
        )
    }

    companion object {
        const val ACTION_FEEDBACK = "org.auroraaosp.action.KEY_FEEDBACK"
        const val ACTION_PREVIEW = "org.auroraaosp.action.KEY_FEEDBACK_PREVIEW"
        const val ACTION_KEY_ACTION = "org.auroraaosp.action.KEY_ACTION"
    }
}
