package com.shilapi.xcertplay.network

import java.net.DatagramSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SocketQosTest {
    @Before
    fun reset() {
        SocketQos.resetDiagnosticsForTest()
    }

    @Test
    fun trafficClassBytesMatchWmmDscpAssignments() {
        assertEquals(0xB8, SocketQos.TrafficClass.AUDIO_VOICE.dscpByte)
        assertEquals(0x88, SocketQos.TrafficClass.VIDEO.dscpByte)
        assertEquals(0xC0, SocketQos.TrafficClass.CONTROL.dscpByte)
    }

    @Test
    fun configuresTcpAndUdpSocketsWithExpectedTrafficClass() {
        var tcpValue = -1
        val tcp = object : Socket() {
            override fun setTrafficClass(tc: Int) { tcpValue = tc }
        }
        var udpValue = -1
        val udp = object : DatagramSocket(null as SocketAddress?) {
            override fun setTrafficClass(tc: Int) { udpValue = tc }
        }
        val diagnostics = mutableListOf<String>()

        assertTrue(SocketQos.configure(tcp, SocketQos.TrafficClass.VIDEO) { diagnostics += it })
        assertTrue(SocketQos.configure(udp, SocketQos.TrafficClass.AUDIO_VOICE) { diagnostics += it })
        assertEquals(0x88, tcpValue)
        assertEquals(0xB8, udpValue)
        assertTrue(diagnostics.isEmpty())
    }

    @Test
    fun unsupportedOrFailingTrafficClassDegradesGracefullyAndDeduplicatesDiagnostics() {
        val failingTcp = object : Socket() {
            override fun setTrafficClass(tc: Int) { throw SocketException("not supported") }
        }
        val failingUdp = object : DatagramSocket(null as SocketAddress?) {
            override fun setTrafficClass(tc: Int) { throw UnsupportedOperationException("blocked") }
        }
        val diagnostics = mutableListOf<String>()

        assertFalse(SocketQos.configure(failingTcp, SocketQos.TrafficClass.CONTROL) { diagnostics += it })
        assertFalse(SocketQos.configure(failingTcp, SocketQos.TrafficClass.CONTROL) { diagnostics += it })
        assertFalse(SocketQos.configure(failingUdp, SocketQos.TrafficClass.AUDIO_VOICE) { diagnostics += it })
        assertFalse(SocketQos.configure(failingUdp, SocketQos.TrafficClass.AUDIO_VOICE) { diagnostics += it })

        assertEquals(2, diagnostics.size)
        assertTrue(diagnostics[0].contains("kind=tcp class=control-cs6 tos=0xc0 error=SocketException"))
        assertTrue(diagnostics[1].contains("kind=udp class=audio-ef tos=0xb8 error=UnsupportedOperationException"))

        SocketQos.resetDiagnosticsForTest()
        assertFalse(SocketQos.configure(failingTcp, SocketQos.TrafficClass.CONTROL) { diagnostics += it })
        assertEquals(3, diagnostics.size)
    }
}
