package com.anipresence.presence

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.anipresence.data.SettingsStore

/**
 * Restarts pinned automation after reboot: a user-applied custom
 * presence, or Apps RPC with selected apps. Never starts anything for
 * plain media presence (that resumes via the notification listener
 * when playback resumes).
 */
class PresenceBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val settings = SettingsStore(context.applicationContext)
        val appsActive = settings.appsRpcEnabled && settings.selectedApps().isNotEmpty()
        if (settings.customActive || appsActive) {
            PresenceService.start(context.applicationContext)
        }
    }
}
