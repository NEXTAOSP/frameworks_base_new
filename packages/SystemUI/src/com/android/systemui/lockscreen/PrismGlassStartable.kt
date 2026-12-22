// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.lockscreen

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.android.systemui.CoreStartable
import com.android.systemui.broadcast.BroadcastDispatcher
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.prism.PrismGlassConfig
import javax.inject.Inject

/**
 * Hot-reloads the Prism liquid-glass optics and ColorOS-style fluid clock parameters when
 * `THEME_CHANGED` is broadcast.
 */
@SysUISingleton
class PrismGlassStartable @Inject constructor(
    private val broadcastDispatcher: BroadcastDispatcher,
) : CoreStartable {
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            PrismGlassConfig.reload()
        }
    }

    override fun start() {
        broadcastDispatcher.registerReceiver(receiver, IntentFilter(ACTION_THEME_CHANGED))
    }

    companion object {
        private const val ACTION_THEME_CHANGED = "org.prismengine.action.THEME_CHANGED"
    }
}
