package com.shilapi.niplay.ntda3

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.shilapi.xcertplay.transport.IphoneUsbMatcher

/**
 * Starts the wired CarPlay host when an iPhone is plugged in.
 *
 * The head unit's UsbSettingsManager broadcasts USB_DEVICE_ATTACHED before it
 * resolves an activity for the same action (API19_FINDINGS.md F12), so a
 * receiver gets the attach event without depending on activity resolution or
 * on whatever confirm dialog the resolver picks. Re-delivering the broadcast
 * to NiPlayActivity produces the same intent the activity filter would have;
 * singleTask + onNewIntent keep a repeated attach from restarting a running
 * session, so a resolver that also fires is harmless.
 */
class Ntda3UsbAttachReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        } ?: return
        if (device.vendorId != IphoneUsbMatcher.APPLE_VENDOR_ID) return
        context.startActivity(Intent(context, NiPlayActivity::class.java).apply {
            action = UsbManager.ACTION_USB_DEVICE_ATTACHED
            putExtra(UsbManager.EXTRA_DEVICE, device)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        })
    }
}
