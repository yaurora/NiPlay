package com.shilapi.xcertplay.transport

import java.util.UUID

/** A vendor Bluetooth transport used when AOSP's BluetoothManager is absent. */
interface DirectBluetoothBackend : java.io.Closeable {
    fun localAddress(): String
    fun selectRemoteAddress(): String
    fun connect(address: String, uuid: UUID): BlockingDuplexByteStream

    /** Releases active bootstrap links on handoff without unbinding the underlying service. */
    fun releaseBootstrap() {}

    /** Cancels an in-flight bootstrap [connect] attempt without unbinding the underlying service. */
    fun cancelBootstrap() {
        releaseBootstrap()
    }

    /** Optional hook invoked once orphaned vendor RFCOMM/socket slots have been cleared during [connect]. */
    fun setSlotsClearedListener(listener: (() -> Unit)?) {}
}
