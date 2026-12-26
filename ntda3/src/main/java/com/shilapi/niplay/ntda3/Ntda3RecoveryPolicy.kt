package com.shilapi.niplay.ntda3

import com.shilapi.xcertplay.orchestration.CarPlayStatus

/** Which terminal states may trigger an automatic reconnect. */
object Ntda3RecoveryPolicy {
    fun shouldRecover(status: CarPlayStatus): Boolean = when (status) {
        is CarPlayStatus.ControlEnded -> true
        is CarPlayStatus.Failed -> !status.wifiResetRequired &&
            !status.message.contains("permission was denied")
        else -> false
    }
}
