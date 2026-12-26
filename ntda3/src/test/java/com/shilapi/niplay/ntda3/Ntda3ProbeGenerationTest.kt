package com.shilapi.niplay.ntda3

import android.hardware.usb.UsbDevice
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import com.shilapi.xcertplay.transport.IphoneUsbHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.withSettings
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.io.Closeable

@RunWith(RobolectricTestRunner::class)
class Ntda3ProbeGenerationTest {
    @Test
    fun resultFromPreviousProbeCannotOpenThePreviousDevice() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val callbacks = mutableListOf<(IphoneUsbHost.PermissionResult) -> Unit>()
            val first = mock(UsbDevice::class.java).also { `when`(it.deviceId).thenReturn(1) }
            val second = mock(UsbDevice::class.java).also { `when`(it.deviceId).thenReturn(2) }
            var discoveries = 0
            val usbHost = mock(IphoneUsbHost::class.java, withSettings().defaultAnswer { invocation ->
                when (invocation.method.name) {
                    "registerPermissionReceiver" -> {
                        callbacks += invocation.arguments[0] as (IphoneUsbHost.PermissionResult) -> Unit
                        Closeable {}
                    }
                    "discover" -> if (++discoveries == 1) listOf(first) else listOf(second)
                    "requestPermission" -> IphoneUsbHost.PermissionRequest.Requested(invocation.arguments[0] as UsbDevice)
                    else -> null
                }
            })
            NiPlayActivity::class.java.getDeclaredField("usbHost").apply { isAccessible = true }
                .set(activity, usbHost)

            findProbeButton(activity).performClick()
            waitFor { permissionRequests(usbHost) == 1 }
            stopProbe(activity)
            findProbeButton(activity).performClick()
            waitFor { permissionRequests(usbHost) == 2 }

            callbacks[0](IphoneUsbHost.PermissionResult.Granted(first))
            assertTrue(openSessionDevices(usbHost).isEmpty())
            callbacks[1](IphoneUsbHost.PermissionResult.Granted(second))
            waitFor { openSessionDevices(usbHost).isNotEmpty() }
            assertEquals(listOf(second), openSessionDevices(usbHost))
            activity.finish()
        }
    }

    private fun permissionRequests(usbHost: IphoneUsbHost): Int =
        mockingDetails(usbHost).invocations.count { it.method.name == "requestPermission" }

    private fun openSessionDevices(usbHost: IphoneUsbHost): List<UsbDevice> =
        mockingDetails(usbHost).invocations.filter { it.method.name == "openIap2UsbSessionAsync" }
            .map { it.arguments[0] as UsbDevice }

    private fun stopProbe(activity: NiPlayActivity) {
        NiPlayActivity::class.java.getDeclaredMethod("stopProbe").apply { isAccessible = true }.invoke(activity)
    }

    private fun findProbeButton(activity: NiPlayActivity): Button = findButton(
        activity.findViewById(android.R.id.content), "Probe wired USB",
    )

    private fun findButton(root: View, text: String): Button {
        if (root is Button && root.text.toString() == text) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                runCatching { return findButton(root.getChildAt(index), text) }
            }
        }
        throw AssertionError("Button not found")
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(condition())
    }
}
