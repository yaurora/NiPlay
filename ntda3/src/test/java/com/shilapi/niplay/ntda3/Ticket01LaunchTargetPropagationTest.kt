package com.shilapi.niplay.ntda3

import android.content.Context
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class Ticket01LaunchTargetPropagationTest {
    private lateinit var identityDirectory: File

    @Before
    fun setUp() {
        identityDirectory = File.createTempFile("mfi-t01-", "").apply {
            delete()
            mkdirs()
        }
        File(identityDirectory, "certificate.p7b").writeBytes(byteArrayOf(1, 2, 3))
        File(identityDirectory, "identity.pk8").writeBytes(byteArrayOf(4, 5, 6))
    }

    @After
    fun tearDown() {
        identityDirectory.deleteRecursively()
    }

    @Test
    fun startAndForceReconnectPropagateStage0TargetAddressAndConsumeHintOnce() {
        var clock = 10_000L
        val configs = mutableListOf<CarPlayRuntimeConfig>()
        val controllers = mutableListOf<CarPlayController>()
        val session = Ntda3CarPlaySession(
            context = context(),
            onStatus = {},
            onFirstFrame = {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
            controllerFactory = { runtime, _, _, _, _, _, _ ->
                configs += runtime
                mock(CarPlayController::class.java).also(controllers::add)
            },
            hotspotBackends = listOf(noopHotspotBackend()),
            vendorSeams = Ntda3VendorSeams(hsaeLoader = { ClassLoader.getSystemClassLoader() }),
            settingsProvider = { Ntda3Settings(preferredBluetoothAddress = "AA:AA:AA:AA:AA:AA") },
            clockMillis = { clock },
        )

        session.start(
            800,
            480,
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.WIFI_P2P,
            targetBluetoothAddress = "11:22:33:44:55:66",
        )
        assertEquals("11:22:33:44:55:66", configs.last().wirelessBluetoothDeviceAddress)
        assertEquals("11:22:33:44:55:66", session.currentSessionBluetoothTargetAddress())
        assertEquals(AnwBluetoothLaunchHint("11:22:33:44:55:66", 10_000L), session.consumeBluetoothLaunchHint())
        assertNull(session.consumeBluetoothLaunchHint())

        clock = 25_000L
        session.forceReconnect(
            800,
            480,
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.WIFI_P2P,
            targetBluetoothAddress = "99:88:77:66:55:44",
        )
        assertEquals("99:88:77:66:55:44", configs.last().wirelessBluetoothDeviceAddress)
        assertEquals("99:88:77:66:55:44", session.currentSessionBluetoothTargetAddress())
        assertEquals(AnwBluetoothLaunchHint("99:88:77:66:55:44", 25_000L), session.consumeBluetoothLaunchHint())

        clock = 30_000L
        session.reconnect(
            800,
            480,
            transport = CarPlayTransport.WIRELESS,
            hotspotMode = WirelessHotspotMode.WIFI_P2P,
            targetBluetoothAddress = "DE:AD:BE:EF:00:01",
        )
        assertEquals("DE:AD:BE:EF:00:01", session.currentSessionBluetoothTargetAddress())
        assertEquals(AnwBluetoothLaunchHint("DE:AD:BE:EF:00:01", 30_000L), session.consumeBluetoothLaunchHint())
        verify(controllers.last()).reconnectIphone()

        session.close()
        assertNull(session.currentSessionBluetoothTargetAddress())
        assertNull(session.consumeBluetoothLaunchHint())
    }

    private fun context(): Context = RuntimeEnvironment.getApplication()

    private fun noopHotspotBackend() = object : HotspotBackend {
        override fun start(): Boolean = false
        override fun prepareWifiDirect(): Boolean = true
        override fun readCredentials() = null
    }
}
