// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.android.systemui.doze.DozeLog
import com.android.systemui.doze.DozeMachine

/**
 * Native Ambient AOD Wallpaper controller ported from PixelMotionSuite / Cheese-nya aod-wallpaper
 * and parameterized by Prism Engine's `system.motion.v1` (`ambientAod`).
 *
 * Priority:
 * 1. System `doze_always_on` must be enabled (otherwise never activates).
 * 2. Explicit user `Settings.Secure.aurora_aod_wallpaper_enabled` (0/1) always wins.
 * 3. Active Prism theme pack `system/motion.json` `ambientAod.enabled` when user has not overridden.
 * 4. Default off (preserves stock AOD until opted in by user or theme).
 */
object PrismAodWallpaperController {
    private const val TAG = "PrismAodWallpaper"

    const val KEY_ENABLED = "aurora_aod_wallpaper_enabled"
    const val KEY_DIM = "aurora_aod_wallpaper_dim"
    const val KEY_GAIN = "aurora_aod_wallpaper_gain"

    private const val DEFAULT_TIMEOUT_MS = 10_000L
    private const val DEFAULT_SCRIM_ALPHA = 0.8984375f
    private const val DEFAULT_BRIGHTNESS_FLOOR = 0.025f

    private val handler = Handler(Looper.getMainLooper())
    private var pendingBlank: Runnable? = null
    private var activeMachine: DozeMachine? = null
    private var activeContext: Context? = null

    @JvmStatic
    fun isEnabled(context: Context?): Boolean {
        if (context == null) return false
        val cr = context.contentResolver
        val alwaysOn = Settings.Secure.getIntForUser(
            cr, Settings.Secure.DOZE_ALWAYS_ON, 0, android.os.UserHandle.USER_CURRENT
        ) == 1
        val transientAod = Settings.Secure.getIntForUser(
            cr, "aurora_aod_screen_off_animation", 1, android.os.UserHandle.USER_CURRENT
        ) != 0
        if (!alwaysOn && !transientAod) return false
        val userVal = Settings.Secure.getIntForUser(
            cr, KEY_ENABLED, -1, android.os.UserHandle.USER_CURRENT
        )
        if (userVal == 0) return false
        if (userVal == 1) return true
        return PrismSystemTheme.isActive() && (PrismSystemTheme.ambientAod()?.enabled == true)
    }

    @JvmStatic
    fun scrimBehindAlpha(context: Context?): Float {
        if (!isEnabled(context)) return -1f
        val dimEnabled = Settings.Secure.getIntForUser(
            context!!.contentResolver, KEY_DIM, 1, android.os.UserHandle.USER_CURRENT
        ) == 1
        if (!dimEnabled) return 0f
        return PrismSystemTheme.ambientAod()?.scrimAlpha ?: DEFAULT_SCRIM_ALPHA
    }

    @JvmStatic
    fun clampDozeBrightness(context: Context?, requested: Float): Float {
        if (context == null || !isEnabled(context)) return requested
        val gainEnabled = Settings.Secure.getIntForUser(
            context.contentResolver, KEY_GAIN, 1, android.os.UserHandle.USER_CURRENT
        ) == 1
        if (!gainEnabled) return requested
        val floor = PrismSystemTheme.ambientAod()?.brightnessFloor ?: DEFAULT_BRIGHTNESS_FLOOR
        if (floor <= 0f || requested < 0f || requested >= floor) return requested
        return floor
    }

    @JvmStatic
    fun onDreamingStarted(context: Context?, machine: DozeMachine?) {
        cancelTimeout()
        if (context == null || machine == null) return
        activeContext = context.applicationContext
        if (!isEnabled(activeContext)) return
        activeMachine = machine
    }

    @JvmStatic
    fun onDreamingStopped() {
        cancelTimeout()
        activeMachine = null
    }

    @JvmStatic
    fun onStateTransition(
        machine: DozeMachine?,
        oldState: DozeMachine.State?,
        newState: DozeMachine.State?,
        pulseReason: Int,
    ) {
        val context = activeContext
        if (context == null || machine == null) return
        if (!isEnabled(context)) {
            cancelTimeout()
            return
        }
        activeMachine = machine
        when (newState) {
            DozeMachine.State.DOZE_AOD -> scheduleTimeout(context, machine)
            DozeMachine.State.DOZE_REQUEST_PULSE -> {
                val pickupToAod = PrismSystemTheme.ambientAod()?.pickupToAod ?: true
                if (pickupToAod && oldState == DozeMachine.State.DOZE
                    && pulseReason == DozeLog.REASON_SENSOR_PICKUP) {
                    handler.post {
                        if (activeMachine === machine && isEnabled(context)) {
                            machine.requestState(DozeMachine.State.DOZE_AOD)
                        }
                    }
                }
            }
            DozeMachine.State.DOZE,
            DozeMachine.State.FINISH -> cancelTimeout()
            else -> Unit
        }
    }

    private fun scheduleTimeout(context: Context, machine: DozeMachine) {
        cancelTimeout()
        val alwaysOn = Settings.Secure.getIntForUser(
            context.contentResolver,
            Settings.Secure.DOZE_ALWAYS_ON,
            0,
            android.os.UserHandle.USER_CURRENT,
        ) == 1
        // When persistent Always-On is OFF, DozeScreenBrightness already owns the
        // aurora_aod_active_timeout_sec fade-out -> State.DOZE transition. Avoid dual timers.
        if (!alwaysOn) return
        val userSec = Settings.Secure.getIntForUser(
            context.contentResolver,
            "aurora_aod_active_timeout_sec",
            -1,
            android.os.UserHandle.USER_CURRENT,
        )
        val timeoutMs = when {
            userSec in 3..60 -> userSec * 1000L
            else -> PrismSystemTheme.ambientAod()?.timeoutMs?.toLong() ?: DEFAULT_TIMEOUT_MS
        }
        if (timeoutMs <= 0L) return
        val task = Runnable {
            if (activeMachine === machine && isEnabled(context)) {
                Log.d(TAG, "AOD wallpaper timeout (${timeoutMs}ms) reached; requesting DOZE")
                runCatching { machine.requestState(DozeMachine.State.DOZE) }
            }
        }
        pendingBlank = task
        handler.postDelayed(task, timeoutMs)
    }

    private fun cancelTimeout() {
        pendingBlank?.let { handler.removeCallbacks(it) }
        pendingBlank = null
    }
}
