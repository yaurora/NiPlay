package com.shilapi.xcertplay.transport

import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.iap2.wire.Iap2Parameter
import com.shilapi.xcertplay.iap2.wire.Iap2ParameterList
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Iap2WiredBluetoothIdentificationTest {
    private val btMac = "12:34:56:AB:CD:EF"
    private val btMacBytes = byteArrayOf(0x12, 0x34, 0x56, 0xab.toByte(), 0xcd.toByte(), 0xef.toByte())
    private val baseConfig = Iap2IdentificationConfig(
        name = "DiPlay",
        modelIdentifier = "DiPlay",
        manufacturer = "Nissan",
        serialNumber = "test",
        firmwareVersion = "1",
        hardwareVersion = "1",
        carPlayUsbInterfaceNumber = 3,
    )
    private val wiredWithBtConfig = baseConfig.copy(wiredWirelessPairingBluetoothMac = btMac)

    @Test
    fun configValidatesMacFormatAndMutualExclusionWithWireless() {
        assertThrows(IllegalArgumentException::class.java) {
            baseConfig.copy(wiredWirelessPairingBluetoothMac = "not-a-mac")
        }
        assertThrows(IllegalArgumentException::class.java) {
            baseConfig.copy(wiredWirelessPairingBluetoothMac = "12-34-56-AB-CD-EF")
        }
        assertThrows(IllegalArgumentException::class.java) {
            Iap2IdentificationConfig(
                name = "DiPlay",
                modelIdentifier = "DiPlay",
                manufacturer = "Nissan",
                serialNumber = "test",
                firmwareVersion = "1",
                hardwareVersion = "1",
                carPlayUsbInterfaceNumber = 3,
                wireless = Iap2WirelessIdentification("AA:BB:CC:DD:EE:FF", "DiPlay"),
                wiredWirelessPairingBluetoothMac = btMac,
            )
        }
        val wirelessRole = wiredWithBtConfig.forWirelessLink(
            Iap2WirelessLinkRole.BLUETOOTH_BOOTSTRAP,
            Iap2WirelessIdentification("AA:BB:CC:DD:EE:FF", "DiPlay"),
        )
        assertNull(wirelessRole.wiredWirelessPairingBluetoothMac)
    }

    @Test
    fun wiredWithoutBluetoothMacRemainsBackwardCompatible() {
        val parameters = Iap2ParameterList.parse(
            Iap2IdentificationClient.identificationInformation(baseConfig).payload,
        )
        val received = u16Values(parameters.first(7)!!.payload)

        assertNull(parameters.first(17))
        assertFalse(0x4e0d in received)
        assertFalse(0x4e0e in received)
        val usbGroup = Iap2ParameterList.parse(parameters.first(16)!!.payload)
        assertEquals(0, u16Value(usbGroup.first(0)!!.payload))
    }

    @Test
    fun wiredWithBluetoothMacAdvertisesGroup16AndGroup17AndPairingMessages() {
        val frame = Iap2IdentificationClient.identificationInformation(wiredWithBtConfig)
        val parameters = Iap2ParameterList.parse(frame.payload)

        val usbGroup = Iap2ParameterList.parse(parameters.first(16)!!.payload)
        assertEquals(0, u16Value(usbGroup.first(0)!!.payload))
        assertArrayEquals("USBHostTransport\u0000".encodeToByteArray(), usbGroup.first(1)!!.payload)
        assertEquals(3, usbGroup.first(3)!!.payload[0].toInt() and 0xff)

        val btGroup = Iap2ParameterList.parse(parameters.first(17)!!.payload)
        assertEquals(1, u16Value(btGroup.first(0)!!.payload))
        assertArrayEquals("blue\u0000".encodeToByteArray(), btGroup.first(1)!!.payload)
        assertEquals(0, btGroup.first(2)!!.payload.size)
        assertArrayEquals(btMacBytes, btGroup.first(3)!!.payload)
        assertArrayEquals("blue\u0000".encodeToByteArray(), btGroup.first(4)!!.payload)
        assertEquals(0, btGroup.first(5)!!.payload.size)

        val received = u16Values(parameters.first(7)!!.payload)
        assertTrue(0x4e0d in received)
        assertTrue(0x4e0e in received)

        val filteredParameters = Iap2ParameterList.parse(
            Iap2IdentificationClient.identificationInformation(wiredWithBtConfig, setOf(0x4e0d)).payload,
        )
        val filteredReceived = u16Values(filteredParameters.first(7)!!.payload)
        assertFalse(0x4e0d in filteredReceived)
        assertTrue(0x4e0e in filteredReceived)
    }

    @Test
    fun exchangeFallsBackWithoutGroup17WhenRejectedForParameter17() {
        val phone = Phone(wiredWithBtConfig, start(), rejected(Iap2Parameter(17, ByteArray(0))), accepted())
        val progress = mutableListOf<String>()

        phone.identify(progress::add)

        assertEquals(2, phone.sent.size)
        val firstParams = Iap2ParameterList.parse(phone.sent[0].payload)
        val retryParams = Iap2ParameterList.parse(phone.sent[1].payload)
        assertTrue(firstParams.first(17) != null)
        assertNull(retryParams.first(17))
        assertTrue(retryParams.first(16) != null)
        assertFalse(0x4e0d in u16Values(retryParams.first(7)!!.payload))
        assertFalse(0x4e0e in u16Values(retryParams.first(7)!!.payload))
        assertTrue(progress.any { it.contains("without wired BluetoothTransport") })
    }

    @Test
    fun exchangePreservesFallbackIfIdentificationRestartsAfterGroup17Rejection() {
        val phone = Phone(
            wiredWithBtConfig,
            start(),
            rejected(Iap2Parameter(17, ByteArray(0))),
            start(),
            accepted(),
        )

        phone.identify {}

        assertEquals(3, phone.sent.size)
        assertNull(Iap2ParameterList.parse(phone.sent[2].payload).first(17))
    }

    @Test
    fun exchangeFallsBackAndOmitsMessagesOnCombinedParameter17And7Or6Rejection() {
        val phone = Phone(
            wiredWithBtConfig,
            start(),
            rejected(
                Iap2Parameter(17, ByteArray(0)),
                Iap2Parameter(7, byteArrayOf(0x4e, 0x0d, 0x43, 0x00)),
                Iap2Parameter(6, byteArrayOf(0x43, 0x01)),
            ),
            accepted(),
        )

        phone.identify {}

        assertEquals(2, phone.sent.size)
        val retryParams = Iap2ParameterList.parse(phone.sent[1].payload)
        assertNull(retryParams.first(17))
        assertFalse(0x4300 in u16Values(retryParams.first(7)!!.payload))
        assertFalse(0x4301 in u16Values(retryParams.first(6)!!.payload))
    }

    @Test
    fun exchangeStillThrowsOnSecondRejectionOrInvalidRejectionCombinations() {
        val secondRejection = Phone(
            wiredWithBtConfig,
            start(),
            rejected(Iap2Parameter(17, ByteArray(0))),
            rejected(Iap2Parameter(17, ByteArray(0))),
        )
        assertThrows(Iap2IdentificationException.Rejected::class.java) {
            secondRejection.identify {}
        }
        assertEquals(2, secondRejection.sent.size)

        val invalidCombos = listOf(
            rejected(Iap2Parameter(17, ByteArray(0)), Iap2Parameter(22, ByteArray(0))),
            rejected(Iap2Parameter(22, ByteArray(0))),
            rejected(Iap2Parameter(1, ByteArray(0))),
            rejected(Iap2Parameter(17, ByteArray(0)), Iap2Parameter(7, ByteArray(0))),
            rejected(Iap2Parameter(17, ByteArray(0)), Iap2Parameter(7, byteArrayOf(0x4e))),
            rejected(Iap2Parameter(17, ByteArray(0)), Iap2Parameter(6, byteArrayOf(0xaa.toByte(), 0x01))),
        )
        for (rejectionFrame in invalidCombos) {
            val phone = Phone(wiredWithBtConfig, start(), rejectionFrame, accepted())
            assertThrows(Iap2IdentificationException.Rejected::class.java) {
                phone.identify {}
            }
            assertEquals(1, phone.sent.size)
        }
    }

    private class Phone(
        private val config: Iap2IdentificationConfig,
        vararg replies: Iap2Frame,
    ) {
        private val queue = ArrayDeque(replies.toList())
        val sent = mutableListOf<Iap2Frame>()

        fun identify(onProgress: (String) -> Unit) = Iap2IdentificationClient.exchange(
            awaitReady = { true },
            recv = { queue.removeFirstOrNull() },
            send = { frame, _ -> sent += frame },
            config = config,
            timeoutMillis = 1_000,
            onProgress = onProgress,
        )
    }

    private fun start() = Iap2Frame(Iap2IdentificationClient.START_IDENTIFICATION, ByteArray(0))
    private fun accepted() = Iap2Frame(Iap2IdentificationClient.IDENTIFICATION_ACCEPTED, ByteArray(0))
    private fun rejected(vararg parameters: Iap2Parameter) =
        Iap2Frame(Iap2IdentificationClient.IDENTIFICATION_REJECTED, Iap2ParameterList.of(*parameters).encode())

    private fun u16Value(bytes: ByteArray): Int {
        assertEquals(2, bytes.size)
        return ((bytes[0].toInt() and 0xff) shl 8) or (bytes[1].toInt() and 0xff)
    }

    private fun u16Values(bytes: ByteArray): List<Int> =
        List(bytes.size / 2) { index ->
            ((bytes[index * 2].toInt() and 0xff) shl 8) or (bytes[index * 2 + 1].toInt() and 0xff)
        }
}
