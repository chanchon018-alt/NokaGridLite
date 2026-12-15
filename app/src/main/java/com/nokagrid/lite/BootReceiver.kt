package com.nokagrid.lite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences(GridService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean("auto_boot", false) && prefs.getBoolean("was_running", false)) {
            try {
                context.startForegroundService(Intent(context, GridService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
