package com.shilapi.ntda3usb

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import android.util.Log

/**
 * Runs the delayed post-boot USB OTG device-mode check in a short-lived background
 * Service rather than inside a BroadcastReceiver's ~10s goAsync() ANR window.
 */
class UsbDeviceModeService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val appContext = applicationContext
        Thread(
            {
                try {
                    ensureDeviceModeAfterBoot(appContext)
                } finally {
                    stopSelfResult(startId)
                }
            },
            "ntda3usb-boot",
        ).start()
        return START_NOT_STICKY
    }

    private fun ensureDeviceModeAfterBoot(context: Context) {
        // Enumeration to the host completes a few seconds after BOOT_COMPLETED.
        SystemClock.sleep(BOOT_SETTLE_DELAY_MS)
        val first = UsbDeviceMode.ensureDeviceMode(context = context)
        if (first.verified) {
            if (first.toggled) Log.i(TAG, "usb switched to device mode at boot: ${first.detail}")
            return
        }
        // Never issue a second toggle if a toggle already ran (blind toggle risk).
        if (first.toggled) {
            Log.w(TAG, "boot switch did not verify after toggle; refusing retry: ${first.detail}")
            return
        }
        // If sysfs wasn't ready yet or diagnose binder was still coming up, re-check once later.
        Log.w(TAG, "boot check incomplete (${first.detail}); re-checking once")
        SystemClock.sleep(RETRY_DELAY_MS)
        val retry = UsbDeviceMode.ensureDeviceMode(context = context)
        Log.i(TAG, "boot re-check result toggled=${retry.toggled} verified=${retry.verified} detail=${retry.detail}")
    }

    private companion object {
        const val TAG = "NiPlayUSB"
        const val BOOT_SETTLE_DELAY_MS = 8_000L
        const val RETRY_DELAY_MS = 10_000L
    }
}
