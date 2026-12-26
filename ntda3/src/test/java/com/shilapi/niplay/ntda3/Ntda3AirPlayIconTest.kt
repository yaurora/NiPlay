package com.shilapi.niplay.ntda3

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Ntda3AirPlayIconTest {
    private lateinit var identityDirectory: File

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
        app.getSharedPreferences(Ntda3AirPlayPersistence.PREFERENCES, 0).edit().clear().commit()
        Ntda3AirPlayIcon.clearCacheForTest()
        identityDirectory = LocalMfiAuthenticationClient.directory(app)
        identityDirectory.mkdirs()
    }

    @After
    fun tearDown() {
        Ntda3AirPlayIcon.clearCacheForTest()
        identityDirectory.deleteRecursively()
    }

    @Test
    fun loadsValidSquarePngUpTo192PxAndCachesResult() {
        val context = RuntimeEnvironment.getApplication()
        val first = Ntda3AirPlayIcon.load(context)
        assertNotNull(first)
        first!!
        assertEquals(first.widthPixels, first.heightPixels)
        assertTrue(first.widthPixels in 1..Ntda3AirPlayIcon.MAX_SIZE_PX)
        assertTrue(first.data.isNotEmpty())
        assertTrue(Ntda3AirPlayIcon.hasPngHeader(first.data))
        assertSame(first, Ntda3AirPlayIcon.load(context))

        // Rectangular input scales into a bounded square PNG; oversized (>192) requests return null cleanly.
        val nonSquare = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
        }
        val fitted = Ntda3AirPlayIcon.encodeSquarePng(nonSquare, 120)
        assertNotNull(fitted)
        assertEquals(120, fitted!!.widthPixels)
        assertEquals(120, fitted.heightPixels)
        assertTrue(Ntda3AirPlayIcon.hasPngHeader(fitted.data))

        val oversized = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        assertNull(Ntda3AirPlayIcon.encodeSquarePng(oversized, 193))
        oversized.recycle()
    }

    @Test
    fun sessionAdvertisesOemIconDisablesAutoHomeLaunchAndForwardsHostUiRequest() {
        val context = RuntimeEnvironment.getApplication()
        var capturedAirPlay: AirPlayConfig? = null
        var capturedRuntime: CarPlayRuntimeConfig? = null
        var capturedListener: AirPlaySessionListener? = null
        var hostUiCalls = 0
        val session = Ntda3CarPlaySession(
            context = context,
            onStatus = {},
            onFirstFrame = {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(com.shilapi.xcertplay.media.AndroidMediaSink::class.java) },
            controllerFactory = { runtime: CarPlayRuntimeConfig, airPlay: AirPlayConfig, _: AirPlayIdentity,
                _: PairingStore, listener: AirPlaySessionListener, _: CarPlayMediaEngine, _: (CarPlayStatus) -> Unit ->
                capturedRuntime = runtime
                capturedAirPlay = airPlay
                capturedListener = listener
                mock(CarPlayController::class.java)
            },
            onHostUiRequested = { hostUiCalls++ },
        )

        session.start(800, 480, CarPlayTransport.WIRED)
        assertNotNull(capturedAirPlay)
        assertEquals(1, capturedAirPlay!!.icons.size)
        val icon = capturedAirPlay!!.icons.single()
        assertEquals(icon.widthPixels, icon.heightPixels)
        assertTrue(icon.widthPixels in 1..Ntda3AirPlayIcon.MAX_SIZE_PX)
        assertFalse(capturedRuntime!!.launchSystemHomeOnHostUiRequest)

        capturedListener!!.onHostUiRequested(mock(AirPlaySession::class.java))
        assertEquals(1, hostUiCalls)
        session.close()
    }

    @Test
    fun handleCarPlayHostUiRequestRespectsActionAndNeverDropsActiveSession() {
        mockConstruction(Ntda3CarPlaySession::class.java) { mock, _ ->
            `when`(mock.isCarPlayActive).thenReturn(true)
        }.use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().start().get()
            val session = construction.constructed().last()
            val controls = NiPlayActivity::class.java.getDeclaredField("controls")
                .apply { isAccessible = true }.get(activity) as View
            val hideSettings = NiPlayActivity::class.java.getDeclaredMethod("hideSettings")
                .apply { isAccessible = true }

            // Switch to CAR_HOME in Vehicle preferences (must NOT trigger reconnect banner).
            NiPlayActivity::class.java.getDeclaredMethod("showVehicle").apply { isAccessible = true }.invoke(activity)
            shadowOf(Looper.getMainLooper()).idle()
            val vehiclePage = NiPlayActivity::class.java.getDeclaredField("vehiclePage")
                .apply { isAccessible = true }.get(activity) as ViewGroup
            findButton(vehiclePage, activity.getString(R.string.settings_oem_button_car_home)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(Ntda3OemButtonAction.CAR_HOME, Ntda3SettingsStore(activity).oemButtonAction)
            assertFalse(
                NiPlayActivity::class.java.getDeclaredField("reconnectNeeded")
                    .apply { isAccessible = true }.getBoolean(activity),
            )

            // CAR_HOME launches CATEGORY_HOME without closing session.
            hideSettings.invoke(activity)
            activity.handleCarPlayHostUiRequest()
            shadowOf(Looper.getMainLooper()).idle()
            val startedHome: Intent = shadowOf(activity).nextStartedActivity
            assertNotNull(startedHome)
            assertEquals(Intent.ACTION_MAIN, startedHome.action)
            assertTrue(startedHome.hasCategory(Intent.CATEGORY_HOME))
            verify(session, never()).close()
            verify(session, never()).stopForReconnect(false)

            // NIPLAY_HOME reveals NiPlay settings home overlay without starting CATEGORY_HOME or closing session.
            Ntda3SettingsStore(activity).oemButtonAction = Ntda3OemButtonAction.NIPLAY_HOME
            controls.visibility = View.GONE
            activity.handleCarPlayHostUiRequest()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, controls.visibility)
            assertEquals("HOME", NiPlayActivity::class.java.getDeclaredField("currentPage")
                .apply { isAccessible = true }.get(activity).toString())
            assertNull(shadowOf(activity).nextStartedActivity)
            verify(session, never()).close()
            activity.finish()
        }
    }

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
