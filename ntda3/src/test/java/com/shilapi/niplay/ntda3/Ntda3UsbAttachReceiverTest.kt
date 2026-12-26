package com.shilapi.niplay.ntda3

import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
class Ntda3UsbAttachReceiverTest {

    private fun device(vendor: Int): UsbDevice =
        ReflectionHelpers.newInstance(UsbDevice::class.java).apply {
            ReflectionHelpers.setField(this, "mName", "/dev/bus/usb/001/002")
            ReflectionHelpers.setField(this, "mVendorId", vendor)
            ReflectionHelpers.setField(this, "mProductId", 0x12a8)
        }

    private fun attach(vendor: Int): Intent =
        Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device(vendor))

    @Test
    fun appleAttachLaunchesTheCarPlayActivity() {
        val context = RuntimeEnvironment.getApplication()

        Ntda3UsbAttachReceiver().onReceive(context, attach(0x05ac))

        val launched = shadowOf(context).nextStartedActivity
        assertEquals(NiPlayActivity::class.java.name, launched.component?.className)
        assertEquals(UsbManager.ACTION_USB_DEVICE_ATTACHED, launched.action)
        assertEquals(0x05ac, launched.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)?.vendorId)
    }

    @Test
    fun nonAppleDeviceDoesNotLaunch() {
        val context = RuntimeEnvironment.getApplication()

        Ntda3UsbAttachReceiver().onReceive(context, attach(0x1a86))

        assertNull(shadowOf(context).nextStartedActivity)
    }

    @Test
    fun attachWithoutDeviceExtraDoesNotLaunch() {
        val context = RuntimeEnvironment.getApplication()

        Ntda3UsbAttachReceiver().onReceive(
            context,
            Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        )

        assertNull(shadowOf(context).nextStartedActivity)
    }

    @Test
    fun repeatedAttachForwardsTheSameIdempotentLaunch() {
        val context = RuntimeEnvironment.getApplication()

        Ntda3UsbAttachReceiver().onReceive(context, attach(0x05ac))
        Ntda3UsbAttachReceiver().onReceive(context, attach(0x05ac))

        val first = shadowOf(context).nextStartedActivity
        val second = shadowOf(context).nextStartedActivity
        // De-duplication happens in the singleTask activity (onNewIntent ->
        // handleLaunchIntent guards on isWiredControllerRunning); the receiver
        // only has to keep delivering the SAME payload with CLEAR_TOP so the
        // second start collapses into the existing task instead of stacking.
        for (launched in listOf(first, second)) {
            assertEquals(UsbManager.ACTION_USB_DEVICE_ATTACHED, launched.action)
            assertEquals(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
                launched.flags and (Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
            assertEquals(0x05ac, launched.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)?.vendorId)
        }
    }
}
