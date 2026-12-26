package com.shilapi.niplay.ntda3

import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.shilapi.xcertplay.transport.IphoneUsbMatcher
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/**
 * Emulator-verifiable half of the cold-attach path: the non-exported receiver starts
 * NiPlayActivity for an Apple device only. The instrumentation runs with the target
 * app's UID. API 24 declares USB_DEVICE_ATTACHED a PROTECTED broadcast, so the test
 * cannot sendBroadcast it (SecurityException) and invokes the receiver directly with
 * the exact intent payload the system would deliver. Verified here: Apple-only
 * routing, missing-extra safety, and the activity launch. NOT verified here: that the
 * real firmware delivers this broadcast to non-exported receivers — one logcat line
 * on the head unit answers that.
 */
@RunWith(AndroidJUnit4::class)
class UsbAttachReceiverTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun finishLeftoverNiPlay() {
        onMain { finishAllNiPlayOnMain() }
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (onMain { findAllNiPlayOnMain().isEmpty() }) return
            Thread.sleep(100)
        }
        assertTrue("leftover NiPlayActivity should finish between tests", onMain { findAllNiPlayOnMain().isEmpty() })
    }

    @Test
    fun appleAttachLaunchesNiPlay() {
        sendAttach(device(vendorId = IphoneUsbMatcher.APPLE_VENDOR_ID))

        assertNotNull("NiPlayActivity should start for an Apple device", awaitNiPlay())
    }

    @Test
    fun nonAppleDeviceDoesNotLaunchNiPlay() {
        sendAttach(device(vendorId = 0x1234))

        Thread.sleep(2_000)
        assertNull("NiPlayActivity must not start for a non-Apple device", onMain { findAllNiPlayOnMain().firstOrNull() })
    }

    @Test
    fun attachWithoutDeviceExtraDoesNotLaunchNiPlayAndDoesNotCrash() {
        sendAttach(device = null)

        Thread.sleep(2_000)
        assertNull("NiPlayActivity must not start without EXTRA_DEVICE", onMain { findAllNiPlayOnMain().firstOrNull() })
    }

    private fun sendAttach(device: UsbDevice?) {
        val intent = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).setPackage(context.packageName)
        device?.let { intent.putExtra(UsbManager.EXTRA_DEVICE, it) }
        Ntda3UsbAttachReceiver().onReceive(context, intent)
    }

    /**
     * The framework UsbDevice constructor is hidden and its arity varies by API level,
     * so build one reflectively: prefer the six-argument form, else fill the first
     * constructor by parameter type (name, vendorId, productId, then zeros).
     */
    private fun device(vendorId: Int): UsbDevice {
        val type = UsbDevice::class.java
        runCatching {
            type.getDeclaredConstructor(
                String::class.java,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
                .newInstance("/dev/bus/usb/001/002", vendorId, 0x12a8, 0, 0, 0)
        }.getOrNull()?.let { return it as UsbDevice }

        val constructor = type.declaredConstructors.first().apply { isAccessible = true }
        val args = constructor.parameterTypes.map { parameter ->
            when (parameter) {
                String::class.java -> "/dev/bus/usb/001/002"
                Int::class.javaPrimitiveType -> vendorId
                else -> 0
            }
        }.toTypedArray()
        return constructor.newInstance(*args) as UsbDevice
    }

    private fun awaitNiPlay(): NiPlayActivity? {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            onMain { findAllNiPlayOnMain().firstOrNull() }?.let { return it }
            Thread.sleep(100)
        }
        return null
    }

    /** The lifecycle monitor may only be touched on the main thread. */
    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<T>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { result.set(block()) }
        return result.get()
    }

    private fun findAllNiPlayOnMain(): List<NiPlayActivity> {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        return Stage.values().filter { it != Stage.DESTROYED }.flatMap { stage ->
            monitor.getActivitiesInStage(stage).filterIsInstance<NiPlayActivity>()
        }
    }

    private fun finishAllNiPlayOnMain() {
        findAllNiPlayOnMain().forEach { it.finish() }
    }
}
