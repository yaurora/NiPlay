package com.shilapi.ntda3usb

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast

/**
 * One-tap switch of the NTDA3 USB OTG port to device (gadget) mode. Shown on
 * the launcher via the Launcher.apk whitelist (assets/white.txt). Idempotent:
 * never flips an already-active gadget port back to host.
 */
class UsbDeviceModeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val appContext = applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        Thread(
            {
                val message = switchMessage(appContext)
                Log.i(TAG, message)
                mainHandler.post {
                    Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
                }
            },
            "ntda3usb-switch",
        ).start()
        finish()
    }

    private fun switchMessage(context: Context): String = try {
        val result = UsbDeviceMode.ensureDeviceMode(context = context)
        when {
            !result.toggled && result.verified -> context.getString(R.string.usb_mode_already_device)
            result.toggled && result.verified -> context.getString(R.string.usb_mode_switched)
            result.toggled -> context.getString(R.string.usb_mode_toggle_unverified)
            else -> context.getString(R.string.usb_mode_switch_rejected, result.detail)
        }
    } catch (e: Exception) {
        context.getString(
            R.string.usb_mode_switch_failed,
            e.message ?: e.javaClass.simpleName,
        )
    }

    private companion object {
        const val TAG = "NiPlayUSB"
    }
}
