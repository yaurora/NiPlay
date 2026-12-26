package com.shilapi.niplay.ntda3

import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.ConnectionFailureCause
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS")
class Ntda3DiagnosticsTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun everyStageReportMapsToItsStage() {
        assertEquals(0, Ntda3Diagnostics.stageOf(CarPlayStatus.MfiReady))
        assertEquals(0, Ntda3Diagnostics.stageOf(CarPlayStatus.ConnectingBluetooth))
        assertEquals(1, Ntda3Diagnostics.stageOf(CarPlayStatus.Pairing))
        assertEquals(1, Ntda3Diagnostics.stageOf(CarPlayStatus.ConnectingControl))
        assertEquals(2, Ntda3Diagnostics.stageOf(CarPlayStatus.RunningControl))
        assertEquals(2, Ntda3Diagnostics.stageOf(CarPlayStatus.AttachingNetwork))
        assertNull(Ntda3Diagnostics.stageOf(CarPlayStatus.ControlEnded))
        assertNull(Ntda3Diagnostics.stageOf(CarPlayStatus.Failed("boom")))
    }

    @Test
    fun reachedStageOnlyMovesForwardUntilTheSessionEnds() {
        var reached = -1
        reached = Ntda3Diagnostics.advanceReachedStage(reached, CarPlayStatus.MfiReady)
        assertEquals(0, reached)
        reached = Ntda3Diagnostics.advanceReachedStage(reached, CarPlayStatus.Pairing)
        assertEquals(1, reached)
        reached = Ntda3Diagnostics.advanceReachedStage(reached, CarPlayStatus.WaitingForMfi)
        assertEquals("a late report for an earlier stage must not rewind", 1, reached)
        assertEquals(-1, Ntda3Diagnostics.advanceReachedStage(reached, CarPlayStatus.ControlEnded))
    }

    @Test
    fun aBootstrapMilestoneLeavesLaterStagesWaiting() {
        val report = report(status = CarPlayStatus.Pairing, reachedStage = 1)

        assertEquals(listOf("Done", "In progress", "Waiting", "Waiting"), states(report))
        assertNull(report.failure)
        assertNull(report.firstFrame)
    }

    @Test
    fun aFailureMarksTheStageItReachedAndKeepsTheGuidance() {
        val report = report(status = CarPlayStatus.Failed("hotspot off",
            knownCause = ConnectionFailureCause.CAR_HOTSPOT_OFF), reachedStage = 0,
            transport = CarPlayTransport.WIRELESS, mode = WirelessHotspotMode.MANUAL)

        assertEquals(listOf("Failed", "Waiting", "Waiting", "Waiting"), states(report))
        assertTrue(report.failure!!.contains(context.getString(R.string.niplay_guidance_car_hotspot_off)))
    }

    @Test
    fun aLiveSessionCompletesTheStagesAndFirstFrameCompletesTheLast() {
        val live = report(status = CarPlayStatus.AttachingNetwork, reachedStage = 2, sessionActive = true)
        assertEquals(listOf("Done", "Done", "Done", "In progress"), states(live))

        val decoded = report(status = CarPlayStatus.AttachingNetwork, reachedStage = 2, sessionActive = true,
            firstFrame = "First frame in 900 ms after session start")
        assertEquals(listOf("Done", "Done", "Done", "Done"), states(decoded))
        assertEquals("First frame in 900 ms after session start", decoded.firstFrame)
    }

    @Test
    fun aDecodedFirstFrameStaysDoneWhenTheSessionFailsAfterwards() {
        val report = report(status = CarPlayStatus.Failed("transport dropped"), reachedStage = 2,
            firstFrame = "First frame in 900 ms after session start")

        assertEquals(listOf("Done", "Done", "Failed", "Done"), states(report))
        assertTrue(report.failure!!.contains("transport dropped"))
    }

    @Test
    fun nothingReportedMeansEveryStageIsWaiting() {
        val report = report(status = null, reachedStage = -1)

        assertEquals(listOf("Waiting", "Waiting", "Waiting", "Waiting"), states(report))
        assertNull(report.failure)
    }

    private fun report(
        status: CarPlayStatus?,
        reachedStage: Int,
        sessionActive: Boolean = false,
        transport: CarPlayTransport = CarPlayTransport.WIRED,
        mode: WirelessHotspotMode = WirelessHotspotMode.WIFI_P2P,
        firstFrame: String? = null,
    ) = Ntda3Diagnostics.report(context, status, sessionActive, reachedStage, firstFrame, transport, mode)

    private fun states(report: DiagnosticsReport) =
        report.stages.map { context.getString(it.state.labelRes) }
}
