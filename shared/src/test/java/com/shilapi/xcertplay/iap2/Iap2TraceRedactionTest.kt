package com.shilapi.xcertplay.iap2

import com.shilapi.xcertplay.iap2.message.Iap2CarPlayMessages
import com.shilapi.xcertplay.iap2.message.Iap2ControlMessages
import com.shilapi.xcertplay.iap2.message.Iap2WirelessMessages
import com.shilapi.xcertplay.iap2.message.Iap2WirelessSessionParameters
import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.iap2.trace.Iap2FrameFormatter
import com.shilapi.xcertplay.iap2.trace.Iap2TraceDirection
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.iap2.wire.Iap2Parameter
import com.shilapi.xcertplay.iap2.wire.Iap2ParameterList
import com.shilapi.xcertplay.transport.Iap2CsmChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock

class Iap2TraceRedactionTest {
    @Test
    fun wifiConfigurationRedactsPassphraseAndRawBodyWhileKeepingSsid() {
        val secret = "SuperSecretPass99"
        val frame = Iap2WirelessMessages.accessoryWiFiConfiguration(
            ssid = "CarPlayAP",
            passphrase = secret,
            channel = 36,
            securityType = 2,
            bssid = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55),
        )

        val formatted = Iap2FrameFormatter.format(Iap2TraceDirection.TX, "wireless", frame)

        assertFalse("passphrase leaked in formatted output: $formatted", formatted.contains(secret))
        assertFalse("passphrase hex leaked in raw-body: $formatted", formatted.contains("53 75 70 65 72"))
        assertTrue(formatted.contains("[1] SSID: \"CarPlayAP\""))
        assertTrue(formatted.contains("[2] passphrase: <redacted>"))
        assertTrue(formatted.contains("raw-body=<redacted ${frame.payload.size} B>"))
    }

    @Test
    fun wirelessStartSessionRedactsPassphraseAndRawBody() {
        val secret = "WirelessSecret42"
        val frame = Iap2CarPlayMessages.startSession(
            airPlayPort = 7000,
            publicKey = "pub",
            sourceVersion = "1.0",
            wireless = Iap2WirelessSessionParameters(
                ssid = "CarPlay5G",
                passphrase = secret,
                channel = 36,
                ipAddresses = listOf("192.168.49.1"),
                securityType = 2,
            ),
        )

        val formatted = Iap2FrameFormatter.format(Iap2TraceDirection.TX, "wireless", frame)

        assertFalse("passphrase leaked in formatted output: $formatted", formatted.contains(secret))
        assertTrue(formatted.contains("[0] SSID: \"CarPlay5G\""))
        assertTrue(formatted.contains("[1] passphrase: <redacted>"))
        assertTrue(formatted.contains("raw-body=<redacted ${frame.payload.size} B>"))
    }

    @Test
    fun malformedSensitiveBodiesStillRedactRawBody() {
        val malformedWifi = Iap2Frame(0x5703, "SecretRaw!".encodeToByteArray())
        val formattedWifi = Iap2FrameFormatter.format(Iap2TraceDirection.TX, "wireless", malformedWifi)
        assertFalse(formattedWifi.contains("53 65 63 72"))
        assertTrue(formattedWifi.contains("raw-body=<redacted ${malformedWifi.payload.size} B>"))

        val malformedWirelessStart = Iap2Frame(
            0x4301,
            Iap2ParameterList.of(Iap2Parameter(1, "SecretRaw!".encodeToByteArray())).encode(),
        )
        val formattedStart = Iap2FrameFormatter.format(Iap2TraceDirection.TX, "wireless", malformedWirelessStart)
        assertFalse(formattedStart.contains("53 65 63 72"))
        assertTrue(formattedStart.contains("raw-body=<redacted ${malformedWirelessStart.payload.size} B>"))
    }

    @Test
    fun sessionSuppressesLocationInformationWhenVerboseTraceDisabled() {
        val channel = mock(Iap2CsmChannel::class.java)
        var verbose = false
        val traces = mutableListOf<String>()
        val session = Iap2Session.wrap(
            channel = channel,
            traceContext = "wired",
            onTrace = { traces += it },
            traceVerboseFrames = { verbose },
        )

        val gpsFrame = Iap2ControlMessages.locationInformation("\$GPGGA,123519\r\n")
        val availFrame = Iap2Frame(0x4300, ByteArray(0))

        session.send(gpsFrame)
        assertEquals("0xFFFB must not emit trace when traceVerboseFrames=false", 0, traces.size)

        session.send(availFrame)
        assertEquals(1, traces.size)
        assertTrue(traces.single().contains("0x4300"))

        verbose = true
        session.send(gpsFrame)
        assertEquals(2, traces.size)
        assertTrue(traces.last().contains("0xfffb LocationInformation"))
        assertTrue(traces.last().contains("GPGGA"))
    }

    @Test
    fun wifiInformationRedactsPassphraseAndRawBodyWhileKeepingSsid() {
        val secret = "PhoneHotspotSecret42"
        val payload = Iap2ParameterList.of(
            Iap2Parameter(0, byteArrayOf(0)),
            Iap2Parameter(1, byteArrayOf(2)),
            Iap2Parameter(2, "iPhoneAP\u0000".toByteArray(Charsets.UTF_8)),
            Iap2Parameter(3, "$secret\u0000".toByteArray(Charsets.UTF_8)),
        ).encode()
        val frame = Iap2Frame(0x5701, payload)

        val formatted = Iap2FrameFormatter.format(Iap2TraceDirection.RX, "wireless", frame)

        assertFalse("passphrase leaked in formatted output: $formatted", formatted.contains(secret))
        assertFalse("passphrase hex leaked in raw-body: $formatted", formatted.contains("50 68 6f 6e 65"))
        assertTrue(formatted.contains("[2] SSID: \"iPhoneAP\""))
        assertTrue(formatted.contains("[3] passphrase: <redacted>"))
        assertTrue(formatted.contains("raw-body=<redacted ${frame.payload.size} B>"))
    }
}
