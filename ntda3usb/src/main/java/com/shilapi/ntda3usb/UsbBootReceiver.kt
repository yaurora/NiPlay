package com.shilapi.ntda3usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Puts the USB OTG port back into device (gadget) mode after every boot, so
 * adb on the bench unit survives reboots. The MCU resets the port to host
 * mode during boot; only the factory diagnose UI re-sends the switch by hand.
 */
class UsbBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        context.startService(Intent(context, UsbDeviceModeService::class.java))
    }
}
