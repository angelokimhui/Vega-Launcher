package com.quicklauncher.app.recents

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.quicklauncher.app.launcherApp

/** Restarts the recents overlay service + root helper after a reboot when the feature is on. */
class RecentsBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        runCatching {
            if (context.launcherApp.settings.recentsGestureEnabled.value) {
                RecentsManager.sync(context)
            }
        }
    }
}
