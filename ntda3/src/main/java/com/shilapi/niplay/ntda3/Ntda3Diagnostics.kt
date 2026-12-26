package com.shilapi.niplay.ntda3

import android.content.Context
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode

/** One row of the diagnostics stage list; the label is always shown with the state. */
internal enum class DiagnosticStageState(val labelRes: Int, val color: Int) {
    WAITING(R.string.settings_stage_waiting, Ntda3UiTokens.MUTED),
    RUNNING(R.string.settings_stage_running, Ntda3UiTokens.STATUS_CONNECTING),
    DONE(R.string.settings_stage_done, Ntda3UiTokens.STATUS_ACTIVE),
    FAILED(R.string.settings_stage_failed, Ntda3UiTokens.STATUS_FAILURE),
}

internal class DiagnosticStage(val labelRes: Int, val state: DiagnosticStageState)

internal class DiagnosticsReport(
    val stages: List<DiagnosticStage>,
    val failure: String?,
    val firstFrame: String?,
)

/**
 * Turns the engine's own reports into the diagnostics page: which stage the attempt reached, the
 * last actionable failure, and the first-frame timing. It never claims a stage the engine did not
 * report, and a missing value stays missing.
 */
internal object Ntda3Diagnostics {
    /** The one definition of the stage rows: the page and the report both read it. */
    val STAGE_LABELS = listOf(
        R.string.settings_stage_link,
        R.string.settings_stage_iphone,
        R.string.settings_stage_session,
        R.string.settings_stage_first_frame,
    )

    /** The furthest stage this status belongs to; null for states that are not a stage. */
    fun stageOf(status: CarPlayStatus): Int? = when (status) {
        CarPlayStatus.DiscoveringMfi, CarPlayStatus.WaitingForMfi, CarPlayStatus.RequestingMfiPermission,
        CarPlayStatus.MfiReady, CarPlayStatus.StartingHotspot, is CarPlayStatus.HotspotReady,
        CarPlayStatus.WaitingForPairedIphone, CarPlayStatus.ConnectingBluetooth -> 0
        CarPlayStatus.DiscoveringIphone, CarPlayStatus.WaitingForIphone, is CarPlayStatus.IphoneNotListed,
        CarPlayStatus.RequestingIphonePermission, CarPlayStatus.WaitingForReenumeration,
        CarPlayStatus.SelectingConfiguration, CarPlayStatus.OpeningDataPaths, CarPlayStatus.Pairing,
        CarPlayStatus.ConnectingControl -> 1
        CarPlayStatus.RunningControl, CarPlayStatus.AttachingNetwork, CarPlayStatus.RunningWireless,
        CarPlayStatus.WirelessActive, CarPlayStatus.WirelessActiveFallback -> 2
        CarPlayStatus.ControlEnded, is CarPlayStatus.Failed -> null
    }

    /** Monotonic within one attempt; a teardown clears it so the next attempt starts from the link. */
    fun advanceReachedStage(current: Int, status: CarPlayStatus): Int =
        if (status == CarPlayStatus.ControlEnded) -1
        else stageOf(status)?.let { maxOf(current, it) } ?: current

    fun report(
        context: Context,
        status: CarPlayStatus?,
        sessionActive: Boolean,
        reachedStage: Int,
        firstFrame: String?,
        transport: CarPlayTransport,
        wirelessMode: WirelessHotspotMode,
    ): DiagnosticsReport {
        val failed = status is CarPlayStatus.Failed
        val reached = when {
            failed -> maxOf(reachedStage, 0)
            sessionActive -> STAGE_LABELS.lastIndex
            else -> reachedStage
        }
        val stages = STAGE_LABELS.mapIndexed { index, label ->
            val state = when {
                // A decoded first frame is a fact: it stays Done even if the session fails later.
                index == STAGE_LABELS.lastIndex && firstFrame != null -> DiagnosticStageState.DONE
                index < reached -> DiagnosticStageState.DONE
                index > reached -> DiagnosticStageState.WAITING
                failed -> DiagnosticStageState.FAILED
                else -> DiagnosticStageState.RUNNING
            }
            DiagnosticStage(label, state)
        }
        return DiagnosticsReport(
            stages = stages,
            failure = if (failed) Ntda3StatusText.forStatus(context, status, transport, wirelessMode) else null,
            firstFrame = firstFrame,
        )
    }
}
