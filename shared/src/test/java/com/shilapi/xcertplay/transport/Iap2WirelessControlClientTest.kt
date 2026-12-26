package com.shilapi.xcertplay.transport

import com.shilapi.xcertplay.iap2.message.Iap2Messages
import com.shilapi.xcertplay.iap2.message.Iap2WirelessMessages
import com.shilapi.xcertplay.iap2.message.Iap2WirelessSessionParameters
import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationClient
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationException
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.mfi.MfiInvalidDataException
import com.shilapi.xcertplay.iap2.wire.Iap2Parameter
import com.shilapi.xcertplay.iap2.wire.Iap2ParameterList
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class Iap2WirelessControlClientTest {
    @Test
    fun transportFailureDuringIdentifyFailsWithTheReachedStage() {
        val session = mock(Iap2Session::class.java)
        `when`(session.awaitReady(anyLong())).thenReturn(true)
        val failure = IOException("AirPlay iAP tunnel is closed")
        var receives = 0
        `when`(session.recv(anyLong())).thenAnswer {
            if (receives++ == 0) Iap2Frame(0x1d00, ByteArray(0)) else throw failure
        }
        val client = Iap2WirelessControlClient(session, mock(Iap2MfiAuthenticationClient::class.java))

        val error = assertThrows(Iap2WirelessControlException::class.java) {
            client.run(identification(), endpoint(), timeoutMillis = 60_000)
        }

        assertEquals(Iap2WirelessControlStage.IDENTIFYING, error.stage)
        assertTrue(error.message!!, error.message!!.contains("IDENTIFYING"))
        assertTrue(error.message!!, error.message!!.contains("AirPlay iAP tunnel is closed"))
        assertSame(failure, error.cause)
    }

    @Test
    fun readyIdentifyMfiWiFiConfigurationAndStartSessionHappenInOrder() {
        val sent = mutableListOf<Iap2Frame>()
        val session = mock(Iap2Session::class.java)
        `when`(session.awaitReady(anyLong())).thenReturn(true)
        doAnswer { invocation ->
            sent += invocation.getArgument<Iap2Frame>(0)
            null
        }.`when`(session).send(anyFrame(), anyLong())
        val script = ArrayDeque(
            listOf(
                Iap2Frame(0x1d00, ByteArray(0)),
                Iap2Frame(0x1d02, ByteArray(0)),
                Iap2Frame(0xaa00, ByteArray(0)),
                Iap2Messages.buildRaw(0xaa02) { bytes(0, byteArrayOf(9, 8, 7)) },
                Iap2Frame(0xaa05, ByteArray(0)),
                Iap2Frame(0x5702, ByteArray(0)),
                Iap2Frame(0x4300, ByteArray(0)),
            ),
        )
        `when`(session.recv(anyLong())).thenAnswer { if (script.isEmpty()) null else script.removeFirst() }
        `when`(session.isClosed).thenAnswer { script.isEmpty() }
        var readyAtSends = -1
        var wifiConfigAtSends = -1
        var startSessionAtSends = -1
        val client = Iap2WirelessControlClient(session, Iap2MfiAuthenticationClient(fakeAuthenticator()))

        val result = client.run(
            identification(),
            endpoint(),
            timeoutMillis = 60_000,
            onReady = { readyAtSends = sent.size },
            onWifiConfigSent = { wifiConfigAtSends = sent.size },
            onStartSessionSent = { startSessionAtSends = sent.size },
        )

        val subscriptions = Iap2WiredControlClient.subscriptions()
        assertEquals(
            listOf(0x1d01, 0xaa01, 0xaa03) +
                subscriptions.map { it.messageId } + listOf(0x5703, 0x4301),
            sent.map { it.messageId },
        )
        // Ready fires after identification, the certificate exchange and the current subscriptions.
        assertEquals(3 + subscriptions.size, readyAtSends)
        assertEquals(subscriptions.size + 4, wifiConfigAtSends)
        assertEquals(subscriptions.size + 5, startSessionAtSends)
        assertEquals(Iap2WirelessControlTerminal.CHANNEL_CLOSED, result.terminal)
        assertEquals(Iap2WirelessControlStage.CARPLAY_START_SENT, result.stage)
        assertEquals(1, result.wifiConfigurationsSent)
        assertEquals(1, result.carPlayStartSessionsSent)
    }

    @Test
    fun transportFailureAfterStartSessionCarriesTheStartStage() {
        val session = mock(Iap2Session::class.java)
        `when`(session.awaitReady(anyLong())).thenReturn(true)
        val failure = IOException("AirPlay iAP tunnel is closed")
        val script = ArrayDeque(
            listOf(
                Iap2Frame(0x1d00, ByteArray(0)),
                Iap2Frame(0x1d02, ByteArray(0)),
                Iap2Frame(0x4300, ByteArray(0)),
            ),
        )
        `when`(session.recv(anyLong())).thenAnswer {
            if (script.isEmpty()) throw failure else script.removeFirst()
        }
        `when`(session.isClosed).thenReturn(false)
        val client = Iap2WirelessControlClient(session, mock(Iap2MfiAuthenticationClient::class.java))

        val error = assertThrows(Iap2WirelessControlException::class.java) {
            client.run(identification(), endpoint(), timeoutMillis = 60_000)
        }

        assertEquals(Iap2WirelessControlStage.CARPLAY_START_SENT, error.stage)
        assertSame(failure, error.cause)
    }

    @Test
    fun authenticationFailureKeepsItsTypedStage() {
        val session = mock(Iap2Session::class.java)
        `when`(session.awaitReady(anyLong())).thenReturn(true)
        val script = ArrayDeque(
            listOf(
                Iap2Frame(0x1d00, ByteArray(0)),
                Iap2Frame(0x1d02, ByteArray(0)),
                Iap2Frame(0xaa04, ByteArray(0)),
            ),
        )
        `when`(session.recv(anyLong())).thenAnswer { if (script.isEmpty()) null else script.removeFirst() }
        `when`(session.isClosed).thenReturn(false)
        val client = Iap2WirelessControlClient(session, Iap2MfiAuthenticationClient(fakeAuthenticator()))

        val error = assertThrows(Iap2MfiAuthenticationException::class.java) {
            client.run(identification(), endpoint(), timeoutMillis = 60_000)
        }

        assertTrue(error.message!!, error.message!!.contains("AuthenticationFailed"))
    }

    @Test
    fun mfiInvalidDataFailureKeepsItsTypedStage() {
        val session = mock(Iap2Session::class.java)
        `when`(session.awaitReady(anyLong())).thenReturn(true)
        val script = ArrayDeque(
            listOf(
                Iap2Frame(0x1d00, ByteArray(0)),
                Iap2Frame(0x1d02, ByteArray(0)),
            ),
        )
        `when`(session.recv(anyLong())).thenAnswer { if (script.isEmpty()) null else script.removeFirst() }
        `when`(session.isClosed).thenReturn(false)
        val authenticator = object : MfiAuthenticator {
            override fun protocolMajor(): Int = 3
            override fun readCertificate(maximumOutputLength: Int): ByteArray =
                throw MfiInvalidDataException("bad certificate")
            override fun signChallenge(challenge: ByteArray): ByteArray = byteArrayOf(4, 5, 6)
        }
        val client = Iap2WirelessControlClient(session, Iap2MfiAuthenticationClient(authenticator))

        val error = assertThrows(MfiInvalidDataException::class.java) {
            client.run(identification(), endpoint(), timeoutMillis = 60_000)
        }

        assertTrue(error.message!!, error.message!!.contains("bad certificate"))
    }

    private fun fakeAuthenticator(): MfiAuthenticator = object : MfiAuthenticator {
        override fun protocolMajor(): Int = 3
        override fun readCertificate(maximumOutputLength: Int): ByteArray = byteArrayOf(1, 2, 3)
        override fun signChallenge(challenge: ByteArray): ByteArray = byteArrayOf(4, 5, 6)
    }

    /**
     * Registers a wildcard [Iap2Frame] matcher and yields a dummy frame. The matcher call itself
     * returns null while stubbing, which Kotlin's null-safety check on the inferred generic would
     * turn into an NPE; only the registered matcher matters to Mockito, never the return value.
     */
    private fun anyFrame(): Iap2Frame {
        any(Iap2Frame::class.java)
        return Iap2Frame(0, ByteArray(0))
    }

    @Test
    fun thePreStartSessionBudgetNoLongerAppliesAfterStartSessionWasSent() {
        val session = mock(Iap2Session::class.java)
        `when`(session.awaitReady(anyLong())).thenReturn(true)
        val script = ArrayDeque(
            listOf(
                Iap2Frame(0x1d00, ByteArray(0)),
                Iap2Frame(0x1d02, ByteArray(0)),
                Iap2Frame(0x4300, ByteArray(0)),
            ),
        )
        val failure = IOException("tunnel closed after StartSession")
        `when`(session.recv(anyLong())).thenAnswer {
            if (script.isNotEmpty()) {
                script.removeFirst()
            } else {
                // Wait past the pre-StartSession budget before the transport fails: the pre-start
                // deadline must not abort a link whose StartSession was already sent.
                Thread.sleep(300)
                throw failure
            }
        }
        `when`(session.isClosed).thenReturn(false)
        val client = Iap2WirelessControlClient(session, mock(Iap2MfiAuthenticationClient::class.java))

        val error = assertThrows(Iap2WirelessControlException::class.java) {
            client.run(identification(), endpoint(), timeoutMillis = 200)
        }

        assertEquals(Iap2WirelessControlStage.CARPLAY_START_SENT, error.stage)
        assertSame(failure, error.cause)
        assertFalse(
            "the pre-start budget must not fire after StartSession: ${error.message}",
            error.message!!.contains("StartSession was not sent within"),
        )
    }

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
        val client = Iap2WirelessControlClient(session, mock(Iap2MfiAuthenticationClient::class.java))
        val identification = Iap2IdentificationConfig(
            name = "test",
            modelIdentifier = "test",
            manufacturer = "test",
            serialNumber = "test",
            firmwareVersion = "1",
            hardwareVersion = "1",
            wireless = Iap2WirelessIdentification("AA:BB:CC:DD:EE:FF", "LIVI"),
        )

        val error = assertThrows(IphoneUsbException.TimedOut::class.java) {
            client.run(identification, endpoint(), timeoutMillis = 20)
        }

        assertTrue(error.message!!, error.message!!.contains("Wireless"))
        assertTrue(error.message!!, error.message!!.contains("SUBSCRIBED"))
        assertTrue(error.message!!, error.message!!.contains("20ms"))
    }

    @Test fun startSessionEventRequiresSuccessfulSendAndFollowsTheWrite() {
        var sent = false
        var events = 0
        sendStartSession(endpoint(), { frame ->
            assertEquals(0x4301, frame.messageId)
            sent = true
        }, { event ->
            assertTrue(sent)
            assertTrue(event.sentAtNanos > 0)
            events++
        })
        assertEquals(1, events)
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            sendStartSession(endpoint(), { throw java.io.IOException("write failed") }, { events++ })
        }
        assertEquals(1, events)
    }

    @Test fun availabilityFlagsDoNotExportTransportIdentifiers() {
        val wireless = Iap2ParameterList.of(
            Iap2Parameter(0, byteArrayOf(1)),
            Iap2Parameter(1, "Jane's iPhone\u0000".encodeToByteArray()),
        ).encode()
        val frame = Iap2Frame(0x4300, Iap2ParameterList.of(Iap2Parameter(1, wireless)).encode())
        assertEquals("iap2 availability wired=unknown wireless=true themeAssets=unknown",
            Iap2WirelessControlClient.carPlayAvailabilityDiagnostic(frame))
        val malformed = Iap2Frame(0x4300, byteArrayOf(0))
        val diagnostic = Iap2WirelessControlClient.carPlayAvailabilityDiagnostic(malformed)
        assertTrue(diagnostic.contains("decode=failed"))
        assertFalse(diagnostic.contains("Jane"))
    }

    @Test
    fun accessoryWiFiConfigurationMatchesLiviVector() {
        val frame = Iap2WirelessControlClient.accessoryWiFiConfiguration(endpoint())

        assertEquals(
            "404000275703000900014c49564900000e00027365637265743132330000050003030005000424",
            frame.encodedFrame().hex(),
        )
    }

    @Test
    fun carPlayStartSessionMatchesLiviWirelessVector() {
        val frame = Iap2WirelessControlClient.carPlayStartSession(endpoint())

        assertEquals(
            "40400060430100350001000900004c49564900000e000173656372657431323300000500022400100003" +
                "3139322e3136382e322e31000005000403000800020000c000000a00036465762d3100000b000461" +
                "61626263630000080005312e3000",
            frame.encodedFrame().hex(),
        )
    }

    @Test
    fun wirelessIdentificationAdvertisesTransportComponentsWithoutUsbHost() {
        val config = Iap2IdentificationConfig(
            name = "LIVI",
            modelIdentifier = "LIVI",
            manufacturer = "LIVI",
            serialNumber = "0123456",
            firmwareVersion = "1.0.0",
            hardwareVersion = "1.0",
            wireless = Iap2WirelessIdentification(
                bluetoothMac = "AA:BB:CC:DD:EE:FF",
                ssid = "LIVI",
            ),
        )
        val parameters = parameters(
            Iap2IdentificationClient.identificationInformation(config).payload,
        )

        assertNull(parameters.firstOrNull { it.id == 16 })
        assertArrayEquals(byteArrayOf(0), parameters.single { it.id == 8 }.payload)

        val bluetooth = parameters(parameters.single { it.id == 17 }.payload)
        assertEquals("blue\u0000", bluetooth.single { it.id == 1 }.payload.decodeToString())
        assertArrayEquals(
            byteArrayOf(0xaa.toByte(), 0xbb.toByte(), 0xcc.toByte(), 0xdd.toByte(), 0xee.toByte(), 0xff.toByte()),
            bluetooth.single { it.id == 3 }.payload,
        )

        val wireless = parameters(parameters.single { it.id == 24 }.payload)
        assertEquals("LIVI\u0000", wireless.single { it.id == 1 }.payload.decodeToString())

        val sent = u16Values(parameters.single { it.id == 6 }.payload)
        val received = u16Values(parameters.single { it.id == 7 }.payload)
        assertTrue(0x5703 in sent)
        assertTrue(0x4301 in sent)
        assertFalse(0xae03 in sent)
        assertTrue(0x4300 in received)
        assertTrue(0x4e0d in received)
        assertTrue(0x4e0e in received)
        assertTrue(0x5702 in received)
    }

    @Test
    fun wirelessCarPlayUpdateReadsBooleanAvailability() {
        val frame = Iap2Frame(
            0x4e0d,
            Iap2ParameterList.of(Iap2Parameter(0, byteArrayOf(1))).encode(),
        )

        assertTrue(Iap2WirelessMessages.wirelessCarPlayAvailability(frame))
    }

    @Test
    fun wiredIdentificationKeepsCarPlayStartSessionDeclaration() {
        val config = Iap2IdentificationConfig(
            name = "wired",
            modelIdentifier = "wired",
            manufacturer = "test",
            serialNumber = "1",
            firmwareVersion = "1.0",
            hardwareVersion = "1.0",
            carPlayUsbInterfaceNumber = 4,
        )
        val parameters = parameters(
            Iap2IdentificationClient.identificationInformation(config).payload,
        )

        assertTrue(0x4301 in u16Values(parameters.single { it.id == 6 }.payload))
        assertTrue(0x4300 in u16Values(parameters.single { it.id == 7 }.payload))
    }

    @Test fun apHintIsEncodedOnlyInWifiConfigurationAndDoesNotChangeReceiverStartIdentity() {
        val ap = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55)
        val configured = endpoint(ap)
        ap[0] = 0x04 // Input mutation must not change the endpoint snapshot.
        val frame = Iap2WirelessControlClient.accessoryWiFiConfiguration(configured)
        assertArrayEquals(byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55), parameters(frame.payload).single { it.id == 0 }.payload)
        assertArrayEquals(Iap2WirelessControlClient.carPlayStartSession(endpoint()).encodedFrame(),
            Iap2WirelessControlClient.carPlayStartSession(configured).encodedFrame())
        assertNull(parameters(Iap2WirelessControlClient.accessoryWiFiConfiguration(endpoint()).payload).firstOrNull { it.id == 0 })
    }

    @Test fun sameLanHintDoesNotLeakIntoSubsequentP2pFrames() {
        val p2p = endpoint()
        val before = Iap2WirelessControlClient.accessoryWiFiConfiguration(p2p).encodedFrame()
        val lan = endpoint(byteArrayOf(2, 3, 4, 5, 6, 7))
        repeat(2) {
            assertEquals(listOf(0, 1, 2, 3, 4), parameters(Iap2WirelessControlClient.accessoryWiFiConfiguration(lan).payload).map { it.id })
        }
        assertArrayEquals(before, Iap2WirelessControlClient.accessoryWiFiConfiguration(endpoint()).encodedFrame())
        assertEquals(listOf(1, 2, 3, 4), parameters(Iap2WirelessControlClient.accessoryWiFiConfiguration(endpoint()).payload).map { it.id })
    }

    @Test fun openNetworkEncodesAnEmptyCredentialInBothBootstrapMessages() {
        val open = Iap2WirelessCarPlayEndpoint("Guest", "", 36, Iap2WirelessSecurity.NONE,
            listOf("fe80::1234"), 7000, "dev-1", "aabbcc", "1.0")
        val configuration = parameters(Iap2WirelessControlClient.accessoryWiFiConfiguration(open).payload)
        assertArrayEquals(byteArrayOf(0), configuration.single { it.id == 2 }.payload)
        assertArrayEquals(byteArrayOf(0), configuration.single { it.id == 3 }.payload)
        val start = parameters(Iap2WirelessControlClient.carPlayStartSession(open).payload)
        val wireless = parameters(start.single { it.id == 1 }.payload)
        assertArrayEquals(byteArrayOf(0), wireless.single { it.id == 1 }.payload)
        assertArrayEquals(byteArrayOf(0), wireless.single { it.id == 4 }.payload)
    }

    @Test fun securedSessionStillRejectsAnEmptyCredential() {
        assertThrows(IllegalArgumentException::class.java) {
            Iap2WirelessSessionParameters("Guest", "", 36, listOf("fe80::1234"), 2)
        }
    }

    @Test fun supersededTunnelSkipsStoppingLocationProviderWhenShouldStopLocationOnExitIsFalse() {
        val locationProvider = mock(Iap2LocationProvider::class.java)
        val session = mock(Iap2Session::class.java)
        `when`(session.awaitReady(anyLong())).thenReturn(true)
        var receives = 0
        `when`(session.recv(anyLong())).thenAnswer {
            when (receives++) {
                0 -> Iap2Frame(0x1d00, ByteArray(0))
                1 -> Iap2Frame(0x1d02, ByteArray(0))
                else -> null
            }
        }
        `when`(session.isClosed).thenAnswer { receives > 2 }
        val client = Iap2WirelessControlClient(session, mock(Iap2MfiAuthenticationClient::class.java))

        client.run(
            identification = identification(),
            endpoint = endpoint(),
            timeoutMillis = 5_000,
            locationProvider = locationProvider,
            shouldStopLocationOnExit = { false },
        )
        org.mockito.Mockito.verify(locationProvider, org.mockito.Mockito.never()).stop()

        receives = 0
        `when`(session.isClosed).thenAnswer { receives > 2 }
        client.run(
            identification = identification(),
            endpoint = endpoint(),
            timeoutMillis = 5_000,
            locationProvider = locationProvider,
            shouldStopLocationOnExit = { true },
        )
        org.mockito.Mockito.verify(locationProvider).stop()
    }

    @Test
    fun runtimeTunnelIsExemptFromPreStartSessionDeadlineAfterSubscribedWhenRequireStartSessionIsFalse() {
        val nowMillis = java.util.concurrent.atomic.AtomicLong(0L)
        fun createClientAndDrive(requireStartSession: Boolean): Iap2WirelessControlResult {
            nowMillis.set(0L)
            val session = mock(Iap2Session::class.java)
            `when`(session.awaitReady(anyLong())).thenReturn(true)
            val script = ArrayDeque(
                listOf(
                    Iap2Frame(0x1d00, ByteArray(0)),
                    Iap2Frame(0x1d02, ByteArray(0)),
                    Iap2Frame(0xaa00, ByteArray(0)),
                    Iap2Messages.buildRaw(0xaa02) { bytes(0, byteArrayOf(9, 8, 7)) },
                    Iap2Frame(0xaa05, ByteArray(0)),
                ),
            )
            var idlePolls = 0
            `when`(session.recv(anyLong())).thenAnswer {
                if (script.isNotEmpty()) {
                    script.removeFirst()
                } else {
                    idlePolls++
                    // Advance fake clock past PreStartSessionDeadline (60s) while no 0x4300 arrives.
                    nowMillis.addAndGet(35_000L)
                    null
                }
            }
            `when`(session.isClosed).thenAnswer { idlePolls >= 3 }
            val client = Iap2WirelessControlClient(
                session = session,
                mfi = Iap2MfiAuthenticationClient(fakeAuthenticator()),
                nowNanos = { nowMillis.get() * 1_000_000L },
            )
            return client.run(
                identification = identification(),
                endpoint = endpoint(),
                timeoutMillis = Iap2WirelessControlClient.NO_TIMEOUT_MILLIS,
                requireStartSession = requireStartSession,
            )
        }

        val exempt = createClientAndDrive(requireStartSession = false)
        assertEquals(Iap2WirelessControlTerminal.CHANNEL_CLOSED, exempt.terminal)
        assertEquals(Iap2WirelessControlStage.SUBSCRIBED, exempt.stage)

        val enforced = assertThrows(IphoneUsbException.TimedOut::class.java) {
            createClientAndDrive(requireStartSession = true)
        }
        assertTrue(enforced.message!!.contains("StartSession was not sent within"))
    }

    private fun identification(): Iap2IdentificationConfig = Iap2IdentificationConfig(
        name = "test",
        modelIdentifier = "test",
        manufacturer = "test",
        serialNumber = "test",
        firmwareVersion = "1",
        hardwareVersion = "1",
        wireless = Iap2WirelessIdentification("AA:BB:CC:DD:EE:FF", "LIVI"),
    )

    private fun endpoint(ap: ByteArray? = null): Iap2WirelessCarPlayEndpoint = Iap2WirelessCarPlayEndpoint(
        ssid = "LIVI",
        passphrase = "secret123",
        channel = 36,
        security = Iap2WirelessSecurity.WPA3_TRANSITION,
        ipAddresses = listOf("192.168.2.1"),
        airPlayPort = 49152,
        deviceIdentifier = "dev-1",
        publicKey = "aabbcc",
        sourceVersion = "1.0",
        accessPointBssid = ap,
    )

    private fun u16Values(bytes: ByteArray): List<Int> =
        List(bytes.size / 2) { index ->
            ((bytes[index * 2].toInt() and 0xff) shl 8) or (bytes[index * 2 + 1].toInt() and 0xff)
        }

    private fun parameters(bytes: ByteArray) = Iap2ParameterList.parse(bytes).asList()

    private fun ByteArray.hex(): String =
        joinToString(separator = "") { "%02x".format(it.toInt() and 0xff) }
}
