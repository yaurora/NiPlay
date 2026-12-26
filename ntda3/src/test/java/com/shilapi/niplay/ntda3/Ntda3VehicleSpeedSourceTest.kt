package com.shilapi.niplay.ntda3

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.transport.VehicleGear
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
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
class Ntda3VehicleSpeedSourceTest {
    private lateinit var identityDirectory: File

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
        app.getSharedPreferences(Ntda3AirPlayPersistence.PREFERENCES, 0).edit().clear().commit()
        identityDirectory = LocalMfiAuthenticationClient.directory(app)
        identityDirectory.mkdirs()
    }

    @After
    fun tearDown() {
        identityDirectory.deleteRecursively()
    }

    @Test
    fun convertsKmhToMetersPerSecondDrainsClearsAndDiagnosesMissingSpeed() {
        var now = 10_000L
        var currentSignals: VehicleSignals? = null
        val source = Ntda3VehicleSpeedSource({ currentSignals }, elapsedRealtimeMillis = { now })

        // Missing signals report diagnostic reason and drain null.
        source.sampleOnce()
        assertNull(source.drain())
        assertTrue(source.status()!!.contains("no vehicle signals"))

        // Negative sentinel or null speed produces diagnostic.
        currentSignals = VehicleSignals(speedKmh = -1)
        source.sampleOnce()
        assertNull(source.drain())
        assertTrue(source.status()!!.contains("65H.AUTO_SPEED unavailable"))

        // Valid 72 km/h -> 20.0 m/s DRIVE.
        currentSignals = VehicleSignals(speedKmh = 72)
        source.sampleOnce()
        now += 500L
        currentSignals = VehicleSignals(speedKmh = 36)
        source.sampleOnce()

        assertNull(source.status())
        val reading = source.drain()!!
        assertEquals(VehicleGear.DRIVE, reading.gear)
        assertEquals(2, reading.samples.size)
        assertEquals(20.0, reading.samples[0].metersPerSecond, 0.001)
        assertEquals(10.0, reading.samples[1].metersPerSecond, 0.001)
        assertEquals(10_500L, reading.samples[1].elapsedMillis)
        assertNull(source.drain())
    }

    @Test
    fun infersAllFourGearsFromUngatedSignalsWithoutTouchingGatedGear() {
        assertEquals(
            VehicleGear.REVERSE,
            Ntda3VehicleSpeedSource.inferVehicleGear(
                VehicleSignals(speedKmh = 0, reverseBinderState = true, gear = 1),
            ),
        )
        assertEquals(
            VehicleGear.REVERSE,
            Ntda3VehicleSpeedSource.inferVehicleGear(
                VehicleSignals(speedKmh = 10, reverseState = 1, gear = 1),
            ),
        )
        assertEquals(
            VehicleGear.PARK,
            Ntda3VehicleSpeedSource.inferVehicleGear(
                VehicleSignals(speedKmh = 0, handbrakeState = 1, gear = 4),
            ),
        )
        assertEquals(
            VehicleGear.PARK,
            Ntda3VehicleSpeedSource.inferVehicleGear(
                VehicleSignals(speedKmh = 0, parkState = 1),
            ),
        )
        assertEquals(
            VehicleGear.DRIVE,
            Ntda3VehicleSpeedSource.inferVehicleGear(
                VehicleSignals(speedKmh = 18, handbrakeState = 1, gear = 1),
            ),
        )
        assertEquals(
            VehicleGear.NEUTRAL,
            Ntda3VehicleSpeedSource.inferVehicleGear(
                VehicleSignals(speedKmh = 0, handbrakeState = 0, parkState = 0, reverseState = 0),
            ),
        )
    }

    @Test
    fun sampleBufferIsBoundedAndStopClearsPendingSamples() {
        var now = 1_000L
        val source = Ntda3VehicleSpeedSource(
            vehicleSignalsProvider = { VehicleSignals(speedKmh = 36) },
            elapsedRealtimeMillis = { now++ },
        )
        repeat(30) { source.sampleOnce() }
        val drained = source.drain()!!
        assertEquals(Ntda3VehicleSpeedSource.MAX_BUFFERED_SAMPLES, drained.samples.size)
        assertEquals(1_010L, drained.samples.first().elapsedMillis)

        source.sampleOnce()
        source.stop()
        assertNull(source.drain())
    }

    @Test
    fun sessionAppliesShareLocationFlagToRuntimeAndIdentificationConfigs() {
        val context: Context = RuntimeEnvironment.getApplication()
        var capturedRuntime: CarPlayRuntimeConfig? = null
        fun newSession(shareLocation: Boolean) = Ntda3CarPlaySession(
            context = context,
            onStatus = {},
            onFirstFrame = {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(com.shilapi.xcertplay.media.AndroidMediaSink::class.java) },
            controllerFactory = { runtime: CarPlayRuntimeConfig, _: AirPlayConfig, _: AirPlayIdentity,
                _: PairingStore, _: AirPlaySessionListener, _: CarPlayMediaEngine, _: (com.shilapi.xcertplay.orchestration.CarPlayStatus) -> Unit ->
                capturedRuntime = runtime
                mock(CarPlayController::class.java)
            },
            settingsProvider = { Ntda3Settings(shareLocationToIphone = shareLocation) },
        )

        val enabledSession = newSession(true)
        enabledSession.start(800, 480, CarPlayTransport.WIRED)
        assertNotNull(capturedRuntime)
        assertTrue(capturedRuntime!!.locationReportingEnabled)
        assertTrue(capturedRuntime!!.identification.locationInformationEnabled)
        assertTrue(capturedRuntime!!.identification.vehicleSpeedEnabled)
        enabledSession.close()

        val disabledSession = newSession(false)
        disabledSession.start(800, 480, CarPlayTransport.WIRED)
        assertEquals(false, capturedRuntime!!.locationReportingEnabled)
        assertEquals(false, capturedRuntime!!.identification.locationInformationEnabled)
        assertEquals(false, capturedRuntime!!.identification.vehicleSpeedEnabled)
        disabledSession.close()
    }

    @Test
    fun togglingLocationShareInVehiclePageTriggersReconnectBanner() {
        mockConstruction(Ntda3CarPlaySession::class.java) { mock, _ ->
            org.mockito.Mockito.`when`(mock.isCarPlayActive).thenReturn(true)
        }.use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            NiPlayActivity::class.java.getDeclaredMethod("showVehicle").apply { isAccessible = true }.invoke(activity)
            shadowOf(Looper.getMainLooper()).idle()

            val vehiclePage = field<ViewGroup>(activity, "vehiclePage")
            val toggle = findCheckBox(vehiclePage, activity.getString(R.string.settings_location_share_title))
            assertTrue(toggle.isChecked)
            toggle.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(false, Ntda3SettingsStore(activity).shareLocationToIphone)
            assertEquals(View.VISIBLE, reconnectBanner(vehiclePage, activity).visibility)
            activity.finish()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NiPlayActivity, name: String): T =
        NiPlayActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private fun findCheckBox(root: View, description: String): CheckBox {
        if (root is CheckBox && root.contentDescription?.toString() == description) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                runCatching { return findCheckBox(root.getChildAt(index), description) }
            }
        }
        throw AssertionError("CheckBox not found: $description")
    }

    private fun reconnectBanner(root: ViewGroup, activity: NiPlayActivity): View {
        val title = activity.getString(R.string.settings_reconnect_banner)
        fun find(node: View): View? {
            if (node is ViewGroup) {
                for (i in 0 until node.childCount) {
                    val child = node.getChildAt(i)
                    if (child is android.widget.TextView && child.text.toString() == title) return node
                    find(child)?.let { return it }
                }
            }
            return null
        }
        return find(root) ?: throw AssertionError("Reconnect banner not found")
    }
}
