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

import android.app.NotificationManager
import android.app.StatusBarManager
import android.app.UiModeManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.LauncherApps
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.ColorDisplayManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import com.android.internal.util.ScreenshotHelper
import com.android.internal.util.ScreenshotRequest
import com.android.systemui.qs.QSHost
import com.android.systemui.statusbar.CommandQueue
import dagger.Lazy

/**
 * Executes SystemUI-hosted keymapper actions delegated from `system_server`:
 * - Any QS tile toggle (active `QSHost` tile, transient `createTile` fallback, plus direct
 *   hardware/system fallback for core tiles even when not added to QS panel or screen-off)
 * - App Shortcuts (`LauncherApps.startShortcut`)
 * - Full & partial screenshots (`ScreenshotHelper`)
 * - Power menu (`CommandQueue.handleShowGlobalActionsMenu`)
 * - Shade / Quick Settings expansion (`StatusBarManager`)
 * - 3-state Alert Slider toast feedback
 */
class AuroraKeyActionExecutor(
    private val context: Context,
    private val mainHandler: Handler,
    private val qsHostLazy: Lazy<QSHost>,
    private val commandQueueLazy: Lazy<CommandQueue>,
) {
    private val screenshotHelper = ScreenshotHelper(context)
    private var torchEnabled = false

    fun execute(actionType: String, actionArg: String) {
        mainHandler.post {
            runCatching {
                when (actionType) {
                    "qs_tile" -> toggleQsTile(actionArg)
                    "shortcut" -> launchAppShortcut(actionArg)
                    "screenshot" -> screenshotHelper.takeScreenshot(
                        WindowManager.ScreenshotSource.SCREENSHOT_KEY_OTHER,
                        mainHandler,
                        null,
                    )
                    "screenshot_partial" -> takePartialScreenshot()
                    "power_menu" -> triggerPowerMenu()
                    "split_screen" -> triggerSplitScreen()
                    "expand_notifications" -> {
                        context.getSystemService(StatusBarManager::class.java)
                            ?.expandNotificationsPanel()
                    }
                    "expand_qs" -> {
                        context.getSystemService(StatusBarManager::class.java)
                            ?.expandSettingsPanel(null)
                    }
                    "ringer_banner" -> showRingerToast(actionArg.toIntOrNull())
                    else -> Log.d(TAG, "Unhandled SystemUI action: $actionType")
                }
            }.onFailure {
                Log.w(TAG, "SystemUI key action failed: $actionType ($actionArg)", it)
            }
        }
    }

    private fun toggleQsTile(spec: String) {
        if (spec.isBlank()) return
        val host = qsHostLazy.get()
        val existing = host.tiles.firstOrNull {
            it.tileSpec == spec || it.tileSpec.equals(spec, ignoreCase = true)
        }
        if (existing != null) {
            existing.click(null)
            return
        }
        // Fallback 1: Direct system toggle for core built-in tiles (works even if removed from QS
        // panel or triggered while screen is off).
        if (toggleBuiltinDirectly(spec.lowercase())) {
            return
        }
        // Fallback 2: Ask QSHost to instantiate a transient tile via reflection and click it.
        val clickedTransient = runCatching {
            val createMethod = host.javaClass.methods.firstOrNull {
                it.name == "createTile" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == String::class.java
            } ?: return@runCatching false
            val tile = createMethod.invoke(host, spec) as? com.android.systemui.plugins.qs.QSTile
                ?: return@runCatching false
            tile.setListening(this, true)
            mainHandler.postDelayed({
                runCatching { tile.click(null) }
                mainHandler.postDelayed({
                    runCatching {
                        tile.setListening(this, false)
                        tile.destroy()
                    }
                }, 400L)
            }, 120L)
            true
        }.getOrDefault(false)

        if (!clickedTransient) {
            Toast.makeText(context, "QS Tile unavailable: $spec", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleBuiltinDirectly(spec: String): Boolean {
        return when (spec) {
            "flashlight" -> runCatching {
                val cm = context.getSystemService(CameraManager::class.java) ?: return false
                val camId = cm.cameraIdList.firstOrNull { id ->
                    cm.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } ?: return false
                torchEnabled = !torchEnabled
                cm.setTorchMode(camId, torchEnabled)
                true
            }.getOrDefault(false)
            "wifi" -> runCatching {
                val wm = context.getSystemService(WifiManager::class.java) ?: return false
                @Suppress("DEPRECATION")
                wm.setWifiEnabled(!wm.isWifiEnabled)
                true
            }.getOrDefault(false)
            "bt", "bluetooth" -> runCatching {
                val bm = context.getSystemService(BluetoothManager::class.java) ?: return false
                val adapter = bm.adapter ?: return false
                @Suppress("DEPRECATION")
                if (adapter.isEnabled) adapter.disable() else adapter.enable()
                true
            }.getOrDefault(false)
            "dark" -> runCatching {
                val ui = context.getSystemService(UiModeManager::class.java) ?: return false
                val isNight = ui.nightMode == UiModeManager.MODE_NIGHT_YES
                ui.nightMode = if (isNight) UiModeManager.MODE_NIGHT_NO else UiModeManager.MODE_NIGHT_YES
                true
            }.getOrDefault(false)
            "rotation" -> runCatching {
                val cr = context.contentResolver
                val cur = Settings.System.getIntForUser(
                    cr, Settings.System.ACCELEROMETER_ROTATION, 0, UserHandle.USER_CURRENT
                )
                Settings.System.putIntForUser(
                    cr, Settings.System.ACCELEROMETER_ROTATION, if (cur == 0) 1 else 0,
                    UserHandle.USER_CURRENT
                )
                true
            }.getOrDefault(false)
            "night" -> runCatching {
                val cdm = context.getSystemService(ColorDisplayManager::class.java) ?: return false
                cdm.setNightDisplayActivated(!cdm.isNightDisplayActivated)
                true
            }.getOrDefault(false)
            "dnd" -> runCatching {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return false
                val cur = nm.currentInterruptionFilter
                val next = if (cur == NotificationManager.INTERRUPTION_FILTER_ALL) {
                    NotificationManager.INTERRUPTION_FILTER_PRIORITY
                } else {
                    NotificationManager.INTERRUPTION_FILTER_ALL
                }
                nm.setInterruptionFilter(next)
                true
            }.getOrDefault(false)
            else -> false
        }
    }

    private fun takePartialScreenshot() {
        // Attempt partial/region screenshot request; fall back cleanly to standard screenshot.
        val started = runCatching {
            val typeField = WindowManager::class.java.fields.firstOrNull {
                it.name == "TAKE_SCREENSHOT_SELECTED_REGION"
            }
            val type = typeField?.getInt(null) ?: WindowManager.TAKE_SCREENSHOT_FULLSCREEN
            val req = ScreenshotRequest.Builder(
                type,
                WindowManager.ScreenshotSource.SCREENSHOT_KEY_OTHER,
            ).build()
            screenshotHelper.takeScreenshot(req, mainHandler, null)
            true
        }.getOrDefault(false)
        if (!started) {
            screenshotHelper.takeScreenshot(
                WindowManager.ScreenshotSource.SCREENSHOT_KEY_OTHER,
                mainHandler,
                null,
            )
        }
    }

    private fun triggerPowerMenu() {
        val cq = commandQueueLazy.get()
        runCatching {
            val noArg = cq.javaClass.methods.firstOrNull {
                it.name == "handleShowGlobalActionsMenu" && it.parameterTypes.isEmpty()
            }
            if (noArg != null) {
                noArg.invoke(cq)
                return
            }
            val intArg = cq.javaClass.methods.firstOrNull {
                it.name == "handleShowGlobalActionsMenu" &&
                    it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            intArg?.invoke(cq, context.displayId)
        }.onFailure {
            Log.w(TAG, "triggerPowerMenu failed", it)
        }
    }

    private fun triggerSplitScreen() {
        val cq = commandQueueLazy.get()
        runCatching {
            val m = cq.javaClass.methods.firstOrNull {
                it.name == "toggleSplitScreen" && it.parameterTypes.isEmpty()
            }
            m?.invoke(cq)
        }.onFailure {
            Log.w(TAG, "triggerSplitScreen failed", it)
        }
    }

    private fun launchAppShortcut(arg: String) {
        val sep = arg.indexOf('|')
        if (sep <= 0 || sep >= arg.length - 1) return
        val pkg = arg.substring(0, sep)
        val shortcutId = arg.substring(sep + 1)
        val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return
        launcherApps.startShortcut(pkg, shortcutId, null, null, Process.myUserHandle())
    }

    private fun showRingerToast(mode: Int?) {
        val label = when (mode) {
            AudioManager.RINGER_MODE_SILENT -> "Silent"
            AudioManager.RINGER_MODE_VIBRATE -> "Vibrate"
            AudioManager.RINGER_MODE_NORMAL -> "Ring"
            else -> return
        }
        Toast.makeText(context, label, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "AuroraKeyActionExecutor"
    }
}
