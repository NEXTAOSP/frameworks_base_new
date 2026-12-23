// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism.lyrics

import android.service.notification.StatusBarNotification
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dump.DumpManager
import java.io.PrintWriter
import javax.inject.Inject

/**
 * Process-wide bridge allowing both Dagger-managed controllers and plain Android/XML views
 * (Lockscreen overlay, StatusBar slot, NotificationListener, Doze) to reach [NextLyricsRepository]
 * without tight coupling or Xposed hooks.
 */
object NextLyricsRuntime {
    @Volatile
    private var repository: NextLyricsRepository? = null

    @JvmStatic
    fun install(repo: NextLyricsRepository) {
        repository = repo
    }

    @JvmStatic
    fun get(): NextLyricsRepository? = repository

    @JvmStatic
    fun onNotificationPosted(sbn: StatusBarNotification?) {
        repository?.onNotificationPosted(sbn)
    }

    @JvmStatic
    fun onNotificationRemoved(sbn: StatusBarNotification?) {
        repository?.onNotificationRemoved(sbn)
    }
}

/**
 * SystemUI [CoreStartable] that initializes [NextLyricsRepository] at boot and registers
 * it with [DumpManager] and [NextLyricsRuntime].
 */
@SysUISingleton
class NextLyricsStartable @Inject constructor(
    private val repository: NextLyricsRepository,
    private val dumpManager: DumpManager,
) : CoreStartable {

    override fun start() {
        NextLyricsRuntime.install(repository)
        repository.start()
        dumpManager.registerNormalDumpable("NextLyricsRepository", repository)
    }

    override fun dump(pw: PrintWriter, args: Array<out String>) {
        repository.dump(pw, args)
    }
}
