package com.shilapi.niplay.ntda3

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Opens the wired CarPlay host after a head-unit reboot. */
class Ntda3BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val enabled = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(START_WITH_CAR, false)
        if (!enabled) return
        val launch = Intent(context, NiPlayActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(START_WITH_CAR, true)
        }
        context.startActivity(launch)
    }

    companion object {
        const val START_WITH_CAR = "start_with_car"
        private const val PREFERENCES = "niplay_carplay"
    }
}
