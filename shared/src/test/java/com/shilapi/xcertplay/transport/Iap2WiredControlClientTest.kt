package com.shilapi.xcertplay.transport

import com.shilapi.xcertplay.iap2.body.Iap2BodyReader
import com.shilapi.xcertplay.iap2.catalog.Iap2Endpoints
import com.shilapi.xcertplay.iap2.message.Iap2Messages
import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.iap2.wire.Iap2ParameterList
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class Iap2WiredControlClientTest {
    @Test
    fun preStartSessionTimeoutNamesTheLastCompletedStage() {
        val session = mock(Iap2Session::class.java)
        `when`(session.awaitReady(anyLong())).thenReturn(true)
        var receives = 0
        `when`(session.recv(anyLong())).thenAnswer {
            when (receives++) {
                0 -> Iap2Frame(0x1d00, ByteArray(0))
                1 -> Iap2Frame(0x1d02, ByteArray(0))
                else -> {
                    Thread.sleep(2)
                    null
                }
            }
        }
        val client = Iap2WiredControlClient(session, mock(Iap2MfiAuthenticationClient::class.java))

        val error = assertThrows(IphoneUsbException.TimedOut::class.java) {
            client.run(
                identification = Iap2IdentificationConfig(
                    name = "test",
                    modelIdentifier = "test",
                    manufacturer = "test",
                    serialNumber = "test",
                    firmwareVersion = "1",
                    hardwareVersion = "1",
                    carPlayUsbInterfaceNumber = 3,
                ),
                endpoint = Iap2WiredCarPlayEndpoint(
                    ipv6Addresses = listOf("fe80::2"),
                    airPlayPort = 7000,
                    publicKey = "abcd",
                    sourceVersion = "1.0",
                ),
                availableCurrentMilliAmps = 2400,
                timeoutMillis = 20,
            )
        }

        assertTrue(error.message!!, error.message!!.contains("Wired"))
        assertTrue(error.message!!, error.message!!.contains("SUBSCRIBED"))
        assertTrue(error.message!!, error.message!!.contains("20ms"))
    }

    @Test
    fun carPlayStartSessionNestsAddressesInsideWiredAttributes() {
        val frame = Iap2WiredControlClient.carPlayStartSession(
            Iap2WiredCarPlayEndpoint(
                ipv6Addresses = listOf("fe80::2"),
                airPlayPort = 7000,
                deviceIdentifier = "02:00:00:00:00:02",
                publicKey = "abcd",
                sourceVersion = "1.0",
            ),
        )

        assertEquals(0x4301, frame.messageId)
        val outer = Iap2BodyReader.of(frame).list()
        val wired = outer.single { it.id == 0 }
        val addresses = Iap2ParameterList.parse(wired.payload).asList()
        assertEquals(1, addresses.size)
        assertEquals(0, addresses.single().id)
        assertArrayEquals("fe80::2\u0000".encodeToByteArray(), addresses.single().payload)
    }

    @Test
    fun powerSourceUpdateOffersTheConfiguredChargingCurrent() {
        listOf(2400, 1500, 500).forEach { milliAmps ->
            val frame = Iap2WiredControlClient.powerSourceUpdate(milliAmps)

            assertEquals(0xae03, frame.messageId)
            val current = Iap2BodyReader.of(frame).list().single { it.id == 0 }.payload
            assertArrayEquals(byteArrayOf((milliAmps shr 8).toByte(), milliAmps.toByte()), current)
        }
    }

    @Test
    fun logsWirelessPairingNotificationsAndStillForwardsToOnIncoming() {
        val updateFrame = Iap2Messages.build(Iap2Endpoints.WIRELESS_CARPLAY_UPDATE) {
            u8(0, 1)
        }
        val transportIdFrame = Iap2Messages.build(Iap2Endpoints.DEVICE_TRANSPORT_IDENTIFIER) {
            string(0, "12:34:56:AB:CD:EF")
            string(1, "usb-transport-1")
        }
        val malformedUpdate = Iap2Frame(Iap2Endpoints.WIRELESS_CARPLAY_UPDATE.id, ByteArray(0))
        val malformedTransportId = Iap2Frame(Iap2Endpoints.DEVICE_TRANSPORT_IDENTIFIER.id, byteArrayOf(0, 1))

        val incomingFrames = listOf(updateFrame, transportIdFrame, malformedUpdate, malformedTransportId)
        val script = ArrayDeque(
            listOf(
                Iap2Frame(0x1d00, ByteArray(0)),
                Iap2Frame(0x1d02, ByteArray(0)),
            ) + incomingFrames,
        )
        val session = mock(Iap2Session::class.java)
        `when`(session.awaitReady(anyLong())).thenReturn(true)
        `when`(session.recv(anyLong())).thenAnswer { script.removeFirstOrNull() }
        `when`(session.isClosed).thenAnswer { script.isEmpty() }

        val client = Iap2WiredControlClient(session, mock(Iap2MfiAuthenticationClient::class.java))
        val forwarded = mutableListOf<Iap2Frame>()
        val progress = mutableListOf<String>()

        val result = client.run(
            identification = Iap2IdentificationConfig(
                name = "test",
                modelIdentifier = "test",
                manufacturer = "test",
                serialNumber = "test",
                firmwareVersion = "1",
                hardwareVersion = "1",
                carPlayUsbInterfaceNumber = 3,
                wiredWirelessPairingBluetoothMac = "12:34:56:AB:CD:EF",
            ),
            endpoint = Iap2WiredCarPlayEndpoint(
                ipv6Addresses = listOf("fe80::2"),
                airPlayPort = 7000,
                publicKey = "abcd",
                sourceVersion = "1.0",
            ),
            availableCurrentMilliAmps = 2400,
            timeoutMillis = 5_000,
            onIncoming = { forwarded += it },
            onProgress = { progress += it },
        )

        assertEquals(Iap2WiredControlTerminal.CHANNEL_CLOSED, result.terminal)
        assertEquals(incomingFrames.size, result.forwardedFrames)
        assertEquals(incomingFrames, forwarded)
        assertTrue(progress.any { it == "iap2 rx=0x4e0d wireless-carplay-update available=true" })
        assertTrue(
            progress.any {
                it == "iap2 rx=0x4e0e device-transport-identifier bluetooth=12:34:56:AB:CD:EF usb=usb-transport-1"
            },
        )
        assertTrue(progress.any { it.startsWith("iap2 rx=0x4e0d wireless-carplay-update decode failed:") })
        assertTrue(progress.any { it.startsWith("iap2 rx=0x4e0e device-transport-identifier decode failed:") })
    }
}
