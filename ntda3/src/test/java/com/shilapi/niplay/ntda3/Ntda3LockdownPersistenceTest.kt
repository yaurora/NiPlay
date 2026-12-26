package com.shilapi.niplay.ntda3

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import java.util.concurrent.TimeUnit
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.transport.LockdownPairRecord
import java.io.File
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class Ntda3LockdownPersistenceTest {
    private lateinit var identityDirectory: File

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
        app.getSharedPreferences(Ntda3AirPlayPersistence.PREFERENCES, 0).edit().clear().commit()
        Ntda3AirPlayPersistence.clearLockdownRecord(app)
        identityDirectory = LocalMfiAuthenticationClient.directory(app)
        identityDirectory.mkdirs()
    }

    @After
    fun tearDown() {
        Ntda3AirPlayPersistence.clearLockdownRecord(RuntimeEnvironment.getApplication())
        identityDirectory.deleteRecursively()
    }

    @Test
    fun lockdownRecordRoundTripsAtomicallyClearsAndToleratesCorruptFile() {
        val app = RuntimeEnvironment.getApplication()
        assertFalse(Ntda3AirPlayPersistence.hasLockdownRecord(app))
        assertNull(Ntda3AirPlayPersistence.loadLockdownRecord(app))

        val record = sampleRecord()
        Ntda3AirPlayPersistence.saveLockdownRecord(app, record)
        assertTrue(Ntda3AirPlayPersistence.hasLockdownRecord(app))
        assertTrue(File(app.filesDir, "niplay_lockdown_pair.bin").isFile)

        val loaded = Ntda3AirPlayPersistence.loadLockdownRecord(app)
        assertNotNull(loaded)
        loaded!!
        assertEquals(record.hostId, loaded.hostId)
        assertEquals(record.systemBuid, loaded.systemBuid)
        assertEquals(record.wifiMacAddress, loaded.wifiMacAddress)
        assertArrayEquals(record.devicePublicKeyPem, loaded.devicePublicKeyPem)
        assertArrayEquals(record.deviceCertificatePem, loaded.deviceCertificatePem)
        assertArrayEquals(record.hostPrivateKeyPem, loaded.hostPrivateKeyPem)
        assertArrayEquals(record.hostCertificatePem, loaded.hostCertificatePem)
        assertArrayEquals(record.rootPrivateKeyPem, loaded.rootPrivateKeyPem)
        assertArrayEquals(record.rootCertificatePem, loaded.rootCertificatePem)

        // Corrupt bytes return null instead of crashing.
        File(app.filesDir, "niplay_lockdown_pair.bin").writeBytes(byteArrayOf(0x01, 0x02, 0x03))
        assertNull(Ntda3AirPlayPersistence.loadLockdownRecord(app))

        Ntda3AirPlayPersistence.clearLockdownRecord(app)
        assertFalse(Ntda3AirPlayPersistence.hasLockdownRecord(app))
        assertNull(Ntda3AirPlayPersistence.loadLockdownRecord(app))
    }

    @Test
    fun normalizeLocalBluetoothMacFiltersZerosAndInvalidStrings() {
        assertNull(AnwSocketClient.normalizeLocalBluetoothMac(null))
        assertNull(AnwSocketClient.normalizeLocalBluetoothMac(""))
        assertNull(AnwSocketClient.normalizeLocalBluetoothMac("00:00:00:00:00:00"))
        assertNull(AnwSocketClient.normalizeLocalBluetoothMac("not-a-mac"))
        assertEquals(
            "12:34:56:AB:CD:EF",
            AnwSocketClient.normalizeLocalBluetoothMac("  12:34:56:ab:cd:ef "),
        )
    }

    @Test
    fun wiredSessionAdvertisesBtMacOnlyWhenEnabledAndMacAvailableWithoutBlockingFallback() {
        val context = RuntimeEnvironment.getApplication()
        var capturedRuntime: CarPlayRuntimeConfig? = null
        val diagnostics = mutableListOf<String>()

        fun startWired(enabled: Boolean, btMac: String?) {
            val session = Ntda3CarPlaySession(
                context = context,
                onStatus = {},
                onFirstFrame = {},
                installIdentity = { identityDirectory },
                sinkFactory = { _, _ -> mock(com.shilapi.xcertplay.media.AndroidMediaSink::class.java) },
                onTransportDiagnostic = diagnostics::add,
                controllerFactory = { runtime: CarPlayRuntimeConfig, _: AirPlayConfig, _: AirPlayIdentity,
                    _: PairingStore, _: AirPlaySessionListener, _: CarPlayMediaEngine, _: (CarPlayStatus) -> Unit ->
                    capturedRuntime = runtime
                    mock(CarPlayController::class.java)
                },
                settingsProvider = { Ntda3Settings(wiredWirelessPairingEnabled = enabled) },
                localBluetoothMacReader = { btMac },
            )
            session.start(800, 480, CarPlayTransport.WIRED)
            session.close()
        }

        startWired(enabled = false, btMac = "12:34:56:AB:CD:EF")
        assertNull(capturedRuntime!!.identification.wiredWirelessPairingBluetoothMac)

        startWired(enabled = true, btMac = "12:34:56:AB:CD:EF")
        assertEquals("12:34:56:AB:CD:EF", capturedRuntime!!.identification.wiredWirelessPairingBluetoothMac)

        // Missing BT MAC must never abort wired USB identification.
        diagnostics.clear()
        startWired(enabled = true, btMac = null)
        assertNull(capturedRuntime!!.identification.wiredWirelessPairingBluetoothMac)
        assertTrue(diagnostics.any { it.contains("unavailable") })
    }

    @Test
    fun connectionPageShowsWiredOptionsOnlyInWiredModeAndClearsTrustRecord() {
        val app = RuntimeEnvironment.getApplication()
        Ntda3AirPlayPersistence.saveLockdownRecord(app, sampleRecord())

        mockConstruction(Ntda3CarPlaySession::class.java) { mock, _ ->
            org.mockito.Mockito.`when`(mock.isCarPlayActive).thenReturn(true)
            org.mockito.Mockito.`when`(mock.reportedTransport).thenReturn(CarPlayTransport.WIRED)
            org.mockito.Mockito.`when`(mock.reportedHotspotMode).thenReturn(WirelessHotspotMode.MANUAL)
        }.use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            findButton(root, activity.getString(R.string.niplay_connection_settings)).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val connectionPage = field<ViewGroup>(activity, "connectionPage")
            val wiredPanel = field<ViewGroup>(activity, "wiredOptionsPanel")
            val clearBtn = field<Button>(activity, "clearLockdownRecordButton")
            val btSwitch = field<CheckBox>(activity, "wiredWirelessPairingSwitch")

            // Initially WIRED is active: panel visible and clear trust enabled.
            assertEquals(View.VISIBLE, wiredPanel.visibility)
            assertTrue(clearBtn.isEnabled)
            assertFalse(btSwitch.isChecked)

            // Switching to WIRELESS must hide wiredOptionsPanel cleanly.
            findButton(connectionPage, activity.getString(R.string.settings_transport_wireless)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.GONE, wiredPanel.visibility)

            // Switching back to WIRED restores panel and exercises pairing toggle + trust clear.
            findButton(connectionPage, activity.getString(R.string.settings_transport_wired)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, wiredPanel.visibility)

            btSwitch.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(Ntda3SettingsStore(activity).wiredWirelessPairingEnabled)

            clearBtn.performClick()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                if (!Ntda3AirPlayPersistence.hasLockdownRecord(activity) && !clearBtn.isEnabled) break
                Thread.sleep(20)
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(Ntda3AirPlayPersistence.hasLockdownRecord(activity))
            assertFalse(clearBtn.isEnabled)
            activity.finish()
        }
    }

    @Test
    fun loadPairingsPopulatesMemoryWithoutRewritingPrefsAndUsesApplicationContext() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences(Ntda3AirPlayPersistence.PREFERENCES, Context.MODE_PRIVATE)
        val initialStore = Ntda3AirPlayPersistence.loadPairings(app)
        val testKey = ByteArray(32) { it.toByte() }
        initialStore.save("peer-1", testKey)

        var prefWrites = 0
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> prefWrites++ }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            val wrappedActivityLike = object : ContextWrapper(app) {
                override fun getApplicationContext(): Context = app
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                    throw AssertionError("Must read via applicationContext, not wrapper/activity")
                }
            }
            val reloaded = Ntda3AirPlayPersistence.loadPairings(wrappedActivityLike)
            assertEquals(0, prefWrites)
            assertArrayEquals(testKey, reloaded.get("peer-1"))
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    private fun sampleRecord(): LockdownPairRecord = LockdownPairRecord.restore(
        hostId = "HOST-1234",
        systemBuid = "BUID-5678",
        wifiMacAddress = "02:11:22:33:44:55",
        devicePublicKeyPem = byteArrayOf(1, 2, 3),
        deviceCertificatePem = byteArrayOf(4, 5, 6),
        hostPrivateKeyPem = byteArrayOf(7, 8, 9),
        hostCertificatePem = byteArrayOf(10, 11, 12),
        rootPrivateKeyPem = byteArrayOf(13, 14, 15),
        rootCertificatePem = byteArrayOf(16, 17, 18),
    )

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NiPlayActivity, name: String): T =
        NiPlayActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private fun findButton(root: View, text: String): Button {
        if (root is Button && root.text.toString() == text) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                runCatching { return findButton(root.getChildAt(index), text) }
            }
        }
        throw AssertionError("Button not found: $text")
    }
}
