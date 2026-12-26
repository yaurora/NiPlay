package com.shilapi.xcertplay.orchestration

import android.content.Context
import android.content.ContextWrapper
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Looper
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayListenerIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2UsbSession
import com.shilapi.xcertplay.transport.Iap2WirelessIdentification
import com.shilapi.xcertplay.transport.IphoneUsbHost
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayControllerLifecycleAuditTest {
    @Test
    fun concurrentAutomaticRestartsCoalesceToSingleFlightAndEmitTerminalStatusWhenCapped() {
        val statuses = Collections.synchronizedList(mutableListOf<CarPlayStatus>())
        val controller = newWirelessController(maxAutomaticWirelessRestarts = 2) { statuses += it }
        try {
            val failures = getField(controller, "wirelessRestartFailures") as AtomicInteger
            assertEquals(0, failures.get())

            // Burst of 3 concurrent restartWireless() calls must coalesce to 1 in-flight restart.
            val startGate = CountDownLatch(1)
            val threads = (0 until 3).map {
                Thread {
                    startGate.await()
                    controller.javaClass.getDeclaredMethod("restartWireless")
                        .apply { isAccessible = true }
                        .invoke(controller)
                }.apply { start() }
            }
            startGate.countDown()
            threads.forEach { it.join(2_000) }

            assertEquals(1, failures.get())

            // When budget hits cap and no failure has been reported yet, explicit terminal Failed status is emitted.
            failures.set(2)
            val resetPending = controller.javaClass.getDeclaredField("pendingAutomaticRestartGeneration")
                .apply { isAccessible = true }
            synchronized(getField(controller, "wirelessRestartLock")) {
                resetPending.set(controller, null)
            }
            controller.javaClass.getDeclaredMethod("restartWireless")
                .apply { isAccessible = true }
                .invoke(controller)

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                if (synchronized(statuses) { statuses.any { it is CarPlayStatus.Failed } }) break
                Thread.sleep(15)
            }
            val failed = synchronized(statuses) { statuses.filterIsInstance<CarPlayStatus.Failed>() }
            assertEquals(1, failed.size)
            assertTrue(failed.single().message.contains("restart limit reached"))
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun staleGenerationOnStatusDropsStatusPostedAfterGenerationAdvances() {
        val statuses = Collections.synchronizedList(mutableListOf<CarPlayStatus>())
        val controller = newWirelessController { statuses += it }
        try {
            val wirelessGeneration = getField(controller, "wirelessGeneration") as AtomicInteger
            val onStatusMethod = CarPlayController::class.java
                .getDeclaredMethod("onStatus", CarPlayStatus::class.java, Integer::class.java)
                .apply { isAccessible = true }

            wirelessGeneration.set(5)
            // Post a failure tagged with generation 5, then advance generation to 6 before Looper drains.
            onStatusMethod.invoke(controller, CarPlayStatus.Failed("stale tunnel closed"), 5)
            wirelessGeneration.set(6)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("Stale generation=5 status must be ignored", statuses.isEmpty())

            onStatusMethod.invoke(controller, CarPlayStatus.ControlEnded, 6)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(CarPlayStatus.ControlEnded), statuses)
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun wirelessSessionListenerOnTransportErrorMarksFailureAndTearsDownWirelessResources() {
        val transportErrors = Collections.synchronizedList(mutableListOf<String>())
        val controller = newWirelessController(
            listener = object : AirPlaySessionListener {
                override fun onTransportError(message: String) {
                    transportErrors += message
                }
            },
        )
        try {
            val wirelessSessionListenerMethod = CarPlayController::class.java.getDeclaredMethod(
                "wirelessSessionListener",
                Int::class.javaPrimitiveType,
                FirstTcpWatchdog::class.java,
            ).apply { isAccessible = true }

            val phaseField = controller.javaClass.getDeclaredField("phase").apply { isAccessible = true }
            val wirelessPhase = phaseField.type.enumConstants!!.first { it.toString() == "WIRELESS" }
            phaseField.set(controller, wirelessPhase)
            val generation = (getField(controller, "wirelessGeneration") as AtomicInteger).incrementAndGet()
            setField(controller, "wirelessRuntimeIdentification", newWirelessConfig().identification)
            val watchdog = FirstTcpWatchdog(
                listener = AirPlayListenerIdentity(generation),
                schedule = { _, _ -> { } },
                onTimeout = {},
                log = {},
            )
            val listener = wirelessSessionListenerMethod.invoke(controller, generation, watchdog) as AirPlaySessionListener

            listener.onTransportError("fatal socket failure")

            assertEquals(listOf("fatal socket failure"), transportErrors)
            assertTrue((getField(controller, "wirelessFailureReported") as AtomicBoolean).get())
            // closeWirelessStack clears wirelessRuntimeIdentification asynchronously.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline && getNullableField(controller, "wirelessRuntimeIdentification") != null) {
                Thread.sleep(15)
            }
            assertNull(getNullableField(controller, "wirelessRuntimeIdentification"))
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    @Test
    fun doRequestIphonePermissionDeduplicatesBurstAndOpenDataPathsSkipsDuringWiredRestart() {
        val controller = newWiredController()
        try {
            val mockHost = mock(IphoneUsbHost::class.java)
            val device = mock(UsbDevice::class.java)
            `when`(device.deviceName).thenReturn("/dev/bus/usb/001/002")
            `when`(device.deviceId).thenReturn(1002)

            val requestCalls = AtomicInteger(0)
            `when`(mockHost.requestPermission(safeAny(device), anyBoolean())).thenAnswer {
                requestCalls.incrementAndGet()
                IphoneUsbHost.PermissionRequest.Requested(device, afterMissingUiAdbFailure = false)
            }

            // Capture openDataPaths callback and verify wiredRestartInProgress closes new session cleanly.
            val openCallbackRef = AtomicReference<(IphoneUsbHost.Iap2SessionResult) -> Unit>()
            doAnswer { invocation ->
                @Suppress("UNCHECKED_CAST")
                openCallbackRef.set(invocation.getArgument(2) as (IphoneUsbHost.Iap2SessionResult) -> Unit)
                Unit
            }.`when`(mockHost).openIap2UsbSessionAsync(safeAny(device), safeAny(Executor { }), safeAny({}))

            setField(controller, "iphoneHost\$delegate", lazyOf(mockHost))

            // 1. Wrong phase must ignore permission request.
            val phaseField = controller.javaClass.getDeclaredField("phase").apply { isAccessible = true }
            val phases = phaseField.type.enumConstants!!
            val phaseControl = phases.first { it.toString() == "CONTROL" }
            val phaseIphone = phases.first { it.toString() == "IPHONE" }
            phaseField.set(controller, phaseControl)

            val doReqMethod = CarPlayController::class.java.getDeclaredMethod(
                "doRequestIphonePermission",
                UsbDevice::class.java,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            doReqMethod.invoke(controller, device, true)
            assertEquals(0, requestCalls.get())

            // 2. Duplicate calls in Phase.IPHONE for same device key run requestPermission only once.
            phaseField.set(controller, phaseIphone)
            doReqMethod.invoke(controller, device, true)
            doReqMethod.invoke(controller, device, true)
            assertEquals(1, requestCalls.get())

            // 3. Denied clears activePermissionDeviceKey cleanly so subsequent attempt succeeds.
            val onPermMethod = CarPlayController::class.java.getDeclaredMethod(
                "onIphonePermission",
                IphoneUsbHost.PermissionResult::class.java,
            ).apply { isAccessible = true }
            onPermMethod.invoke(controller, IphoneUsbHost.PermissionResult.Denied(device))
            assertNull(getNullableField(controller, "activePermissionDeviceKey"))
            doReqMethod.invoke(controller, device, true)
            assertEquals(2, requestCalls.get())

            // 4. openDataPaths async Connected callback closes session cleanly when wiredRestartInProgress is true.
            val openMethod = CarPlayController::class.java
                .getDeclaredMethod("openDataPaths", UsbDevice::class.java)
                .apply { isAccessible = true }
            val mockUsbSession = mock(Iap2UsbSession::class.java)
            openMethod.invoke(controller, device)
            (getField(controller, "wiredRestartInProgress") as AtomicBoolean).set(true)
            openCallbackRef.get()!!.invoke(IphoneUsbHost.Iap2SessionResult.Connected(mockUsbSession))
            org.mockito.Mockito.verify(mockUsbSession).close()
            assertNull(getNullableField(controller, "mux"))
        } finally {
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
        }
    }

    private fun newWirelessConfig(maxAutomaticWirelessRestarts: Int = 1) = CarPlayRuntimeConfig(
        mfiTarget = MfiTarget.LOCAL,
        transport = CarPlayTransport.WIRELESS,
        identification = Iap2IdentificationConfig(
            name = "test",
            modelIdentifier = "test",
            manufacturer = "test",
            serialNumber = "test",
            firmwareVersion = "1",
            hardwareVersion = "1",
            wireless = Iap2WirelessIdentification("AA:BB:CC:DD:EE:FF", "DiPlay"),
        ),
        maxAutomaticWirelessRestarts = maxAutomaticWirelessRestarts,
    )

    private fun newWirelessController(
        maxAutomaticWirelessRestarts: Int = 1,
        listener: AirPlaySessionListener = object : AirPlaySessionListener {},
        onStatus: (CarPlayStatus) -> Unit = {},
    ): CarPlayController = CarPlayController(
        RuntimeEnvironment.getApplication(),
        newWirelessConfig(maxAutomaticWirelessRestarts),
        AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480)),
        AirPlayIdentity.generate(),
        PairingStore(),
        listener,
        object : AirPlayMediaHandler {},
        onStatus,
    )

    private fun newWiredController(): CarPlayController {
        val base = RuntimeEnvironment.getApplication()
        val usb = mock(UsbManager::class.java)
        val wrapped = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? =
                if (name == Context.USB_SERVICE) usb else super.getSystemService(name)
        }
        return CarPlayController(
            wrapped,
            CarPlayRuntimeConfig(
                mfiTarget = MfiTarget.LOCAL,
                transport = CarPlayTransport.WIRED,
                identification = Iap2IdentificationConfig(
                    name = "test",
                    modelIdentifier = "test",
                    manufacturer = "test",
                    serialNumber = "test",
                    firmwareVersion = "1",
                    hardwareVersion = "1",
                    carPlayUsbInterfaceNumber = 3,
                ),
            ),
            AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480)),
            AirPlayIdentity.generate(),
            PairingStore(),
            object : AirPlaySessionListener {},
            object : AirPlayMediaHandler {},
            {},
        )
    }

    private fun <T> safeAny(fallback: T): T {
        any<T>()
        return fallback
    }

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun getField(target: Any, name: String): Any =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)!!

    private fun getNullableField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
}
