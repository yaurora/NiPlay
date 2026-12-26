package com.shilapi.xcertplay.network

import java.net.DatagramSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** Best-effort IP TOS/DSCP tagging so WMM-capable Wi-Fi drivers can prioritize CarPlay media. */
object SocketQos {
    enum class TrafficClass(val dscpByte: Int, val label: String) {
        /** DSCP EF (46) -> WMM AC_VO. */
        AUDIO_VOICE(0xB8, "audio-ef"),
        /** DSCP AF41 (34) -> WMM AC_VI. */
        VIDEO(0x88, "video-af41"),
        /** DSCP CS6 (48) -> WMM AC_VO. */
        CONTROL(0xC0, "control-cs6"),
    }

    private val reportedFailures = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    fun configure(
        socket: Socket,
        trafficClass: TrafficClass,
        diagnostic: (String) -> Unit = {},
    ): Boolean = apply("tcp", trafficClass, diagnostic) {
        socket.trafficClass = trafficClass.dscpByte
    }

    fun configure(
        socket: DatagramSocket,
        trafficClass: TrafficClass,
        diagnostic: (String) -> Unit = {},
    ): Boolean = apply("udp", trafficClass, diagnostic) {
        socket.trafficClass = trafficClass.dscpByte
    }

    private inline fun apply(
        kind: String,
        trafficClass: TrafficClass,
        diagnostic: (String) -> Unit,
        setter: () -> Unit,
    ): Boolean = try {
        setter()
        true
    } catch (error: Exception) {
        val key = "$kind:${trafficClass.label}:${error.javaClass.simpleName}"
        if (reportedFailures.add(key)) {
            runCatching {
                diagnostic(
                    "Socket QoS unavailable kind=$kind class=${trafficClass.label} " +
                        "tos=0x${trafficClass.dscpByte.toString(16)} error=${error.javaClass.simpleName}",
                )
            }
        }
        false
    }

    internal fun resetDiagnosticsForTest() {
        reportedFailures.clear()
    }
}
