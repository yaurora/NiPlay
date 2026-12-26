package com.shilapi.niplay.ntda3

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.ConnectionFailureCause
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w1280dp-h720dp")
class Ntda3DiagnosticsUiTest {
    @Before
    fun clearPreferences() {
        RuntimeEnvironment.getApplication().getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
    }

    @Test
    fun theConnectionEntryOpensTheDiagnosticsPageWithTheProbe() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            reportingSession(construction.constructed().last())
            openConnection(activity)

            findButton(root(activity), activity.getString(R.string.settings_diagnostics_open)).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(View.VISIBLE, view(activity, "diagnosticsPage").visibility)
            assertEquals(View.GONE, view(activity, "connectionPage").visibility)
            assertEquals(View.VISIBLE, view(activity, "probeButton").visibility)
            activity.finish()
        }
    }

    @Test
    fun aDiagnosticMessageNeverLeavesTheCurrentPageButReachesTheLog() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            openConnection(activity)

            NiPlayActivity::class.java.getDeclaredMethod("showDiagnostic", String::class.java)
                .apply { isAccessible = true }.invoke(activity, "Same LAN: Enter the router name")
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(View.VISIBLE, view(activity, "connectionPage").visibility)
            assertEquals(View.GONE, view(activity, "homePage").visibility)
            assertTrue((view(activity, "statusView") as TextView).text.toString()
                .contains("Same LAN: Enter the router name"))
            val line = view(activity, "diagnosticStatusLine") as TextView
            assertEquals(View.VISIBLE, line.visibility)
            assertEquals("Same LAN: Enter the router name", line.text.toString())
            activity.finish()
        }
    }

    @Test
    fun anwDiagnosticsStayInTheLogWithoutReplacingConnectionGuidance() {
        lateinit var primary: (String) -> Unit
        lateinit var diagnostic: (String) -> Unit
        val activity = mockConstruction(Ntda3CarPlaySession::class.java) { _, construction ->
            @Suppress("UNCHECKED_CAST")
            primary = construction.arguments()[1] as (String) -> Unit
            @Suppress("UNCHECKED_CAST")
            diagnostic = construction.arguments()[6] as (String) -> Unit
        }.use { construction ->
            Robolectric.buildActivity(NiPlayActivity::class.java).setup().get().also {
                reportingSession(construction.constructed().last())
            }
        }
        lateinit var anwDiagnostic: (String) -> Unit
        val anwIntent = android.content.Intent(AnwSocketClient.ACTION)
            .setPackage("com.anwsdk.service")
        val anwResolve = android.content.pm.ResolveInfo().apply {
            serviceInfo = android.content.pm.ServiceInfo().apply {
                packageName = "com.anwsdk.service"
                name = "com.anwsdk.service.AnwPhoneLinkService"
            }
        }
        @Suppress("DEPRECATION")
        shadowOf(activity.packageManager).addResolveInfoForIntent(anwIntent, anwResolve)
        mockConstruction(AnwSocketClient::class.java) { _, construction ->
            @Suppress("UNCHECKED_CAST")
            anwDiagnostic = construction.arguments()[2] as (String) -> Unit
        }.use {
            mockConstruction(CarPlayController::class.java).use { controllers ->
                val session = Ntda3CarPlaySession(activity, primary, {},
                    installIdentity = { activity.filesDir },
                    sinkFactory = { _, _ -> mock(AndroidMediaSink::class.java) },
                    onTransportDiagnostic = diagnostic,
                    vendorSeams = Ntda3VendorSeams(hsaeLoader = { throw IllegalStateException("not available") }))
                session.start(800, 480)
                val controller = controllers.constructed().single()
                @Suppress("UNCHECKED_CAST")
                val report = mockingDetails(controller).invocations.first { it.method.name == "attachUi" }
                    .arguments[1] as (CarPlayStatus) -> Unit
                report(CarPlayStatus.Failed("opaque failure"))
                shadowOf(Looper.getMainLooper()).idle()
                val line = view(activity, "diagnosticStatusLine") as TextView
                val guidance = line.text.toString()
                assertTrue(guidance.startsWith("CarPlay could not start. Check the connection"))

                anwDiagnostic("role=LISTEN_SPP result=TIMEOUT")
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(guidance, line.text.toString())
                openDiagnostics(activity)
                assertEquals(View.VISIBLE, view(activity, "diagnosticsPage").visibility)
                assertTrue((view(activity, "statusView") as TextView).text.toString()
                    .contains("role=LISTEN_SPP result=TIMEOUT"))
                session.close()
            }
        }
        activity.finish()
    }

    @Test
    fun aSameLanValidationFailureIsVisibleOnTheConnectionPage() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            reportingSession(construction.constructed().last())
            openConnection(activity)

            findButton(root(activity), activity.getString(R.string.niplay_same_lan)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            findButton(view(activity, "connectionPage"), activity.getString(R.string.niplay_start_carplay)).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(View.VISIBLE, view(activity, "connectionPage").visibility)
            val line = view(activity, "diagnosticStatusLine") as TextView
            assertEquals(View.VISIBLE, line.visibility)
            assertTrue(line.text.toString().contains(activity.getString(R.string.niplay_router_name_required)))
            activity.finish()
        }
    }

    @Test
    fun theProbeKeepsTheDriverOnTheDiagnosticsPage() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            reportingSession(construction.constructed().last())
            openDiagnostics(activity)

            findButton(root(activity), activity.getString(R.string.niplay_probe_wired_usb)).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(View.VISIBLE, view(activity, "diagnosticsPage").visibility)
            assertEquals(View.GONE, view(activity, "homePage").visibility)
            activity.finish()
        }
    }

    @Test
    fun theStageListShowsWhatTheSessionReported() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = reportingSession(construction.constructed().last())

            statusObserver(session).invoke(CarPlayStatus.Pairing)
            shadowOf(Looper.getMainLooper()).idle()
            openDiagnostics(activity)

            assertTrue(anyTextViewContains(root(activity), activity.getString(R.string.settings_stage_done)))
            assertTrue(anyTextViewContains(root(activity), activity.getString(R.string.settings_stage_running)))
            assertTrue(anyTextViewContains(root(activity), activity.getString(R.string.settings_stage_waiting)))
            activity.finish()
        }
    }

    @Test
    fun theLastFailureKeepsItsActionableGuidance() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = reportingSession(construction.constructed().last())
            `when`(session.reportedTransport).thenReturn(CarPlayTransport.WIRELESS)
            `when`(session.reportedHotspotMode).thenReturn(WirelessHotspotMode.MANUAL)

            statusObserver(session).invoke(CarPlayStatus.MfiReady)
            statusObserver(session).invoke(CarPlayStatus.Failed("hotspot off"))
            shadowOf(Looper.getMainLooper()).idle()
            openDiagnostics(activity)

            val failure = view(activity, "lastFailureView") as TextView
            assertEquals(View.VISIBLE, failure.visibility)
            assertTrue(failure.text.toString().contains(activity.getString(R.string.niplay_guidance_hotspot)))
            assertTrue(anyTextViewContains(root(activity), activity.getString(R.string.settings_stage_failed)))
            activity.finish()
        }
    }

    @Test
    fun theFirstFrameTimingIsReportedAsAFact() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            reportingSession(construction.constructed().last())

            NiPlayActivity::class.java.getDeclaredMethod("showFirstFrame", Long::class.java)
                .apply { isAccessible = true }.invoke(activity, 1234L)
            shadowOf(Looper.getMainLooper()).idle()
            openDiagnostics(activity)

            val firstFrame = view(activity, "firstFrameView") as TextView
            assertEquals(View.VISIBLE, firstFrame.visibility)
            assertEquals(activity.getString(R.string.niplay_first_frame_session_format, 1234L),
                firstFrame.text.toString())
            assertEquals(View.GONE, view(activity, "diagnosticStatusLine").visibility)
            activity.finish()
        }
    }

    @Test
    fun anEndedSessionDoesNotKeepTheOldFirstFrameTiming() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = reportingSession(construction.constructed().last())
            NiPlayActivity::class.java.getDeclaredMethod("showFirstFrame", Long::class.java)
                .apply { isAccessible = true }.invoke(activity, 1234L)
            shadowOf(Looper.getMainLooper()).idle()

            statusObserver(session).invoke(CarPlayStatus.ControlEnded)
            shadowOf(Looper.getMainLooper()).idle()
            openDiagnostics(activity)

            assertEquals(activity.getString(R.string.settings_diagnostics_none),
                (view(activity, "firstFrameView") as TextView).text.toString())
            assertEquals(activity.getString(R.string.settings_diagnostics_none),
                (view(activity, "lastFailureView") as TextView).text.toString())
            activity.finish()
        }
    }

    @Test
    fun technicalDiagnosticsStayOutOfTheHeaderBanner() {
        lateinit var onStatus: (String) -> Unit
        lateinit var onTechnical: (String) -> Unit
        val activity = mockConstruction(Ntda3CarPlaySession::class.java) { _, construction ->
            @Suppress("UNCHECKED_CAST")
            onStatus = construction.arguments()[1] as (String) -> Unit
            @Suppress("UNCHECKED_CAST")
            onTechnical = construction.arguments()[6] as (String) -> Unit
        }.use { construction ->
            Robolectric.buildActivity(NiPlayActivity::class.java).setup().get().also {
                reportingSession(construction.constructed().last())
            }
        }

        onTechnical("Audio: decoder stats audioType=media codec=AAC_LC")
        onTechnical("Vehicle events unavailable: InvocationTargetException")
        shadowOf(Looper.getMainLooper()).idle()

        val line = view(activity, "diagnosticStatusLine") as TextView
        assertEquals(View.GONE, line.visibility)
        val logText = (view(activity, "statusView") as TextView).text.toString()
        assertTrue(logText.contains("Audio: decoder stats"))
        assertTrue(logText.contains("Vehicle events unavailable"))

        onStatus("Same LAN: Enter the router name")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, line.visibility)
        assertEquals("Same LAN: Enter the router name", line.text.toString())
        activity.finish()
    }

    @Test
    fun theLogKeepsEveryLineInOrder() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val log = view(activity, "statusView") as TextView

            val show = NiPlayActivity::class.java.getDeclaredMethod("showDiagnostic", String::class.java)
                .apply { isAccessible = true }
            show.invoke(activity, "first line")
            show.invoke(activity, "second line")
            shadowOf(Looper.getMainLooper()).idle()

            val text = log.text.toString()
            assertTrue(text.indexOf("first line") < text.indexOf("second line"))
            assertTrue(text.contains("first line"))
            activity.finish()
        }
    }

    private fun openConnection(activity: NiPlayActivity) {
        findButton(root(activity), activity.getString(R.string.niplay_connection_settings)).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun openDiagnostics(activity: NiPlayActivity) {
        findButton(root(activity), activity.getString(R.string.settings_diagnostics_open)).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun reportingSession(session: Ntda3CarPlaySession) = session.apply {
        `when`(reportedTransport).thenReturn(CarPlayTransport.WIRED)
        `when`(reportedHotspotMode).thenReturn(WirelessHotspotMode.WIFI_P2P)
    }

    private fun statusObserver(session: Ntda3CarPlaySession): (CarPlayStatus) -> Unit =
        mockingDetails(session).invocations.first { it.method.name == "observeStatus" }
            .arguments.first() as (CarPlayStatus) -> Unit

    private fun root(activity: NiPlayActivity) = activity.findViewById<ViewGroup>(android.R.id.content)

    private fun view(activity: NiPlayActivity, field: String): View =
        NiPlayActivity::class.java.getDeclaredField(field).apply { isAccessible = true }.get(activity) as View

    private fun anyTextViewContains(root: View, text: String): Boolean {
        if (root is TextView && root.text.toString().contains(text)) return true
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                if (anyTextViewContains(root.getChildAt(index), text)) return true
            }
        }
        return false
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
