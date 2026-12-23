// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism.lyrics

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.plugins.DarkIconDispatcher
import com.android.systemui.plugins.statusbar.StatusBarStateController
import com.android.systemui.statusbar.StatusBarState
import com.android.systemui.statusbar.policy.KeyguardStateController
import javax.inject.Inject

/**
 * Coordinates lifecycle, keyguard/doze visibility, dark-icon tinting, and view attachment
 * for both the native Lockscreen Music/Lyrics overlay and the Status Bar live lyric slot.
 *
 * Mount from SystemUI containers with single-line calls:
 * - `hostController.attachToLockscreen(lockscreenRoot)`
 * - `hostController.attachToStatusBar(statusBarLeftContainer)`
 */
@SysUISingleton
class NextLyricsHostController @Inject constructor(
    private val repository: NextLyricsRepository,
    private val statusBarStateController: StatusBarStateController,
    private val keyguardStateController: KeyguardStateController,
    private val darkIconDispatcher: DarkIconDispatcher,
) {
    private var lockscreenView: NextLockscreenMusicOverlayView? = null
    private var statusBarView: NextStatusBarLyricView? = null
    private var listenersRegistered = false

    private val statusBarStateListener = object : StatusBarStateController.StateListener {
        override fun onStateChanged(newState: Int) {
            updateKeyguardAndDozeState()
        }

        override fun onDozingChanged(isDozing: Boolean) {
            lockscreenView?.setDozing(isDozing)
            updateKeyguardAndDozeState()
        }
    }

    private val keyguardCallback = object : KeyguardStateController.Callback {
        override fun onKeyguardShowingChanged() {
            updateKeyguardAndDozeState()
        }
    }

    /** Idempotently attaches [NextLockscreenMusicOverlayView] into a lockscreen root container. */
    fun attachToLockscreen(container: ViewGroup): NextLockscreenMusicOverlayView {
        ensureListenersRegistered()
        val existing = lockscreenView
        if (existing != null && existing.parent === container) {
            updateKeyguardAndDozeState()
            return existing
        }
        detachLockscreen()

        val view = NextLockscreenMusicOverlayView(container.context).apply {
            attachRepository(repository)
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        container.addView(view, lp)
        lockscreenView = view
        updateKeyguardAndDozeState()
        return view
    }

    fun detachLockscreen() {
        val view = lockscreenView ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        lockscreenView = null
    }

    /**
     * Idempotently attaches [NextStatusBarLyricView] into a status bar container and
     * registers it with [DarkIconDispatcher].
     */
    fun attachToStatusBar(
        container: ViewGroup,
        insertIndex: Int = -1,
    ): NextStatusBarLyricView {
        ensureListenersRegistered()
        val existing = statusBarView
        if (existing != null && existing.parent === container) {
            return existing
        }
        detachStatusBar()

        val view = NextStatusBarLyricView(container.context).apply {
            attachRepository(repository)
        }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        if (insertIndex in 0..container.childCount) {
            container.addView(view, insertIndex, lp)
        } else {
            container.addView(view, lp)
        }
        darkIconDispatcher.addDarkReceiver(view)
        statusBarView = view
        return view
    }

    fun detachStatusBar() {
        val view = statusBarView ?: return
        darkIconDispatcher.removeDarkReceiver(view)
        (view.parent as? ViewGroup)?.removeView(view)
        statusBarView = null
    }

    /** Call from shade expansion controller to smoothly fade the lockscreen overlay during pull-down. */
    fun onShadeExpansionChanged(fraction: Float) {
        lockscreenView?.setShadeExpansion(fraction)
    }

    /**
     * Call when lockscreen notification count changes so the overlay automatically switches
     * into notification-safe compact pill mode instead of overlapping notifications.
     */
    fun onLockscreenNotificationCountChanged(visibleNotificationCount: Int) {
        lockscreenView?.setCompactForNotifications(visibleNotificationCount > 0)
    }

    fun destroy() {
        detachLockscreen()
        detachStatusBar()
        if (listenersRegistered) {
            statusBarStateController.removeCallback(statusBarStateListener)
            keyguardStateController.removeCallback(keyguardCallback)
            listenersRegistered = false
        }
    }

    private fun ensureListenersRegistered() {
        if (listenersRegistered) return
        listenersRegistered = true
        statusBarStateController.addCallback(statusBarStateListener)
        keyguardStateController.addCallback(keyguardCallback)
    }

    private fun updateKeyguardAndDozeState() {
        val state = statusBarStateController.state
        val onKeyguard = keyguardStateController.isShowing &&
            (state == StatusBarState.KEYGUARD || state == StatusBarState.SHADE_LOCKED)
        val isDozing = statusBarStateController.isDozing

        lockscreenView?.setKeyguardShowing(onKeyguard)
        lockscreenView?.setDozing(isDozing)

        // Hide status-bar single-line lyric while full lockscreen lyric overlay is active.
        statusBarView?.let { sbv ->
            if (onKeyguard && repository.config.value.effectiveLockscreenEnabled) {
                if (sbv.visibility == View.VISIBLE) sbv.visibility = View.GONE
            }
        }
    }
}
