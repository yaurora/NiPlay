package com.shilapi.xcertplay.orchestration

import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.mfi.MfiCertificateType
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2WirelessCarPlayEndpoint
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.io.IOException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyMap
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayControllerP2P3PolishTest {
    @Test
    fun fallbackAudioClaimUsesStartupTimerAndIsCancelledOnCloseWithoutSpawningSleepingThread() {
        val controller = newController()
        val session = mock(AirPlaySession::class.java)
        `when`(session.isClosed).thenReturn(false)
        `when`(session.hasMainAudioSetup()).thenReturn(false)
        `when`(session.sendCommand(anyMap())).thenReturn(true)

        try {
            val scheduleMethod = CarPlayController::class.java
                .getDeclaredMethod("scheduleFallbackMainAudioClaim", AirPlaySession::class.java)
                .apply { isAccessible = true }
            val timerField = CarPlayController::class.java
                .getDeclaredField("startupTimer")
                .apply { isAccessible = true }
            val activeSessionField = CarPlayController::class.java
                .getDeclaredField("activeSession")
                .apply { isAccessible = true }
            activeSessionField.set(controller, session)

            scheduleMethod.invoke(controller, session)
            val timer = timerField.get(controller) as ScheduledThreadPoolExecutor
            assertEquals(1, timer.queue.size)
            assertFalse(
                Thread.getAllStackTraces().keys.any { it.name == "carplay-audio-claim" },
            )

            controller.close()
            assertTrue(controller.awaitClosed(2_000))
            Thread.sleep(750)
            verify(session, never()).sendCommand(anyMap())
        } finally {
            controller.close()
            controller.awaitClosed(2_000)
        }
    }

    @Test
    fun startWirelessTunnelControlAcceptsEarlyTunnelBeforeRfcommCsmOpensWhenRuntimeConfigReady() {
        val controller = newController()
        try {
            val endpoint = Iap2WirelessCarPlayEndpoint(
                ssid = "DIRECT-test",
                passphrase = "test-password",
                channel = 36,
                security = Iap2WirelessSecurity.WPA_WPA2,
                ipAddresses = listOf("192.168.49.1"),
                airPlayPort = 7000,
                deviceIdentifier = "02:00:00:00:00:02",
                publicKey = AirPlayIdentity.generate().publicKeyHex,
                sourceVersion = "366.0",
            )
            val mfiAuth = object : MfiAuthenticator {
                override val certificateType: MfiCertificateType = MfiCertificateType.MFI
                override fun protocolMajor(): Int = 3
                override fun readCertificate(maximumOutputLength: Int): ByteArray = ByteArray(1)
                override fun signChallenge(challenge: ByteArray): ByteArray = ByteArray(1)
            }
            val mfiSession = MfiSession(mfiAuth, null)
            setField(controller, "mfiSession", mfiSession)
            setField(controller, "wirelessRuntimeIdentification", newControllerConfig().identification)
            setField(controller, "wirelessAirPlayEndpoint", endpoint)
            // Explicitly keep csm == null to model an early type-130 tunnel opened before RFCOMM finishes.
            assertNull(getFieldOrNull(controller, "csm"))

            val streamClosed = AtomicBoolean(false)
            val closedLatch = java.util.concurrent.CountDownLatch(1)
            val earlyStream = object : BlockingDuplexByteStream {
                override fun send(data: ByteArray) = Unit

                override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
                    closedLatch.await(timeoutMillis.coerceAtLeast(1), java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (streamClosed.get()) throw IOException("closed")
                    return null
                }

                override fun close() {
                    streamClosed.set(true)
                    closedLatch.countDown()
                }
            }
            val startTunnel = CarPlayController::class.java
                .getDeclaredMethod("startWirelessTunnelControl", BlockingDuplexByteStream::class.java)
                .apply { isAccessible = true }
            val accepted = startTunnel.invoke(controller, earlyStream) as Boolean
            assertTrue("Early type-130 tunnel must be accepted before csm/RFCOMM completes", accepted)
            controller.close()
            assertTrue(controller.awaitClosed(2_000))
            assertTrue(streamClosed.get())
        } finally {
            controller.close()
            controller.awaitClosed(2_000)
        }
    }

    private fun newControllerConfig() = CarPlayRuntimeConfig(
        mfiTarget = MfiTarget.LOCAL,
        transport = CarPlayTransport.WIRELESS,
        identification = Iap2IdentificationConfig(
            name = "test",
            modelIdentifier = "test",
            manufacturer = "test",
            serialNumber = "test",
            firmwareVersion = "1",
            hardwareVersion = "1",
            carPlayUsbInterfaceNumber = 3,
        ),
    )

    private fun newController() = CarPlayController(
        RuntimeEnvironment.getApplication(),
        newControllerConfig(),
        AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480)),
        AirPlayIdentity.generate(),
        PairingStore(),
        object : AirPlaySessionListener {},
        object : AirPlayMediaHandler {},
        {},
    )

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun getFieldOrNull(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
}
