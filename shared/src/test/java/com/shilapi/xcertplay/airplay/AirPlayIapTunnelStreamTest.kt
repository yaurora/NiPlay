package com.shilapi.xcertplay.airplay

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class AirPlayIapTunnelStreamTest {
    @Test
    fun inputConnectionCloseKeepsEventChannelAvailableForOutboundIap() {
        val sent = mutableListOf<ByteArray>()
        val session = testSession()
        val bridge = AirPlayIapTunnelStream(
            session = session,
            tunnel = IapTunnel(ByteArray(32), InetAddress.getByName("127.0.0.1")),
            sendCommand = { data, _ ->
                sent += data.copyOf()
                true
            },
        )

        try {
            val port = bridge.listen()
            Socket(InetAddress.getByName("127.0.0.1"), port).use { }

            val payload = byteArrayOf(1, 2, 3)
            bridge.send(payload)

            assertTrue(sent.size == 1)
            assertArrayEquals(payload, sent.single())
        } finally {
            bridge.close()
            session.close()
        }
    }

    @Test
    fun ipv6ListenerAcceptsIpv6Loopback() {
        val bridge = AirPlayIapTunnelStream(
            session = testSession(),
            tunnel = IapTunnel(
                readKey = ByteArray(32),
                expectedPeer = InetAddress.getByName("::1"),
                bindAddress = InetAddress.getByName("::"),
            ),
            sendCommand = { _, _ -> true },
        )

        try {
            val port = bridge.listen()
            Socket(InetAddress.getByName("::1"), port).use { }
        } finally {
            bridge.close()
        }
    }

    @Test
    fun aNotReadyEventChannelFailsTheFirstSendExplicitly() {
        val session = testSession()
        val bridge = AirPlayIapTunnelStream(
            session = session,
            tunnel = IapTunnel(ByteArray(32), InetAddress.getByName("127.0.0.1")),
            sendCommand = { _, _ -> false },
        )

        try {
            val port = bridge.listen()
            Socket(InetAddress.getByName("127.0.0.1"), port).use { }

            val error = assertThrows(IOException::class.java) { bridge.send(byteArrayOf(1)) }

            assertTrue(error.message!!, error.message!!.contains("event channel not ready"))
        } finally {
            bridge.close()
            session.close()
        }
    }

    @Test
    fun laterSendsDoNotGrowTheDiagnostics() {
        val logs = CopyOnWriteArrayList<String>()
        val session = testSession(
            listener = object : AirPlaySessionListener {
                override fun onDebugLog(message: String) {
                    logs += message
                }
            },
        )
        val accepted = mutableListOf<ByteArray>()
        val bridge = AirPlayIapTunnelStream(
            session = session,
            tunnel = IapTunnel(ByteArray(32), InetAddress.getByName("127.0.0.1")),
            sendCommand = { data, _ ->
                accepted += data.copyOf()
                true
            },
            eventReady = { true },
        )

        try {
            val port = bridge.listen()
            Socket(InetAddress.getByName("127.0.0.1"), port).use { }

            repeat(12) { bridge.send(byteArrayOf(it.toByte())) }

            assertEquals("every send still reaches the tunnel", 12, accepted.size)
            assertEquals("one attempt line: $logs", 1, tunnelLogs(logs, "iAP send attempted").size)
            assertEquals("one acceptance line: $logs", 1, tunnelLogs(logs, "iAPSendMessage").size)
            assertEquals("one first-tx line: $logs", 1, tunnelLogs(logs, "first tx bytes=").size)
            assertTrue("no per-send counter: $logs", logs.none { it.contains("count=") })
        } finally {
            bridge.close()
            session.close()
        }
    }

    @Test
    fun repeatedRejectionsAlsoStayBounded() {
        val logs = CopyOnWriteArrayList<String>()
        val session = testSession(
            listener = object : AirPlaySessionListener {
                override fun onDebugLog(message: String) {
                    logs += message
                }
            },
        )
        val bridge = AirPlayIapTunnelStream(
            session = session,
            tunnel = IapTunnel(ByteArray(32), InetAddress.getByName("127.0.0.1")),
            sendCommand = { _, _ -> false },
            eventReady = { false },
        )

        try {
            val port = bridge.listen()
            Socket(InetAddress.getByName("127.0.0.1"), port).use { }

            repeat(4) {
                assertThrows(IOException::class.java) { bridge.send(byteArrayOf(1)) }
            }

            assertEquals("one rejection line: $logs", 1, tunnelLogs(logs, "send not accepted").size)
        } finally {
            bridge.close()
            session.close()
        }
    }

    @Test
    fun aFailingTraceListenerDoesNotChangeTheSendPath() {
        val session = testSession(
            listener = object : AirPlaySessionListener {
                override fun onDebugLog(message: String) {
                    throw IllegalStateException("diagnostic log is down")
                }
            },
        )
        val accepted = mutableListOf<ByteArray>()
        val bridge = AirPlayIapTunnelStream(
            session = session,
            tunnel = IapTunnel(ByteArray(32), InetAddress.getByName("127.0.0.1")),
            sendCommand = { data, _ ->
                accepted += data.copyOf()
                true
            },
        )

        try {
            val port = bridge.listen()
            Socket(InetAddress.getByName("127.0.0.1"), port).use { }

            val payload = byteArrayOf(7, 8, 9)
            bridge.send(payload)

            assertEquals(1, accepted.size)
            assertArrayEquals(payload, accepted.single())
        } finally {
            bridge.close()
            session.close()
        }
    }

    @Test
    fun peerConnectionAndTheFirstSendAreReportedAsSeparateMilestones() {
        val logs = CopyOnWriteArrayList<String>()
        val session = testSession(
            listener = object : AirPlaySessionListener {
                override fun onDebugLog(message: String) {
                    logs += message
                }
            },
        )
        val bridge = AirPlayIapTunnelStream(
            session = session,
            tunnel = IapTunnel(ByteArray(32), InetAddress.getByName("127.0.0.1")),
            sendCommand = { _, _ -> true },
            eventReady = { true },
        )

        try {
            val port = bridge.listen()
            assertTrue("listening is not a peer connection: $logs", tunnelLogs(logs, "peer connected").isEmpty())

            Socket(InetAddress.getByName("127.0.0.1"), port).use { }
            bridge.send(byteArrayOf(1, 2, 3))

            assertTrue("listener reported: $logs", tunnelLogs(logs, "listener bound port=$port").isNotEmpty())
            assertTrue("peer connection reported: $logs", tunnelLogs(logs, "peer connected").isNotEmpty())
            assertTrue("attempt reported: $logs",
                tunnelLogs(logs, "first iAP send attempted bytes=3 eventReadyBeforeSend=true snapshot")
                    .isNotEmpty())
            assertTrue("acceptance reported: $logs",
                tunnelLogs(logs, "first iAPSendMessage accepted bytes=3").isNotEmpty())
            assertTrue("ready is a pre-send snapshot, not a send result: $logs",
                tunnelLogs(logs, "snapshot").isNotEmpty())
        } finally {
            bridge.close()
            session.close()
        }
    }

    @Test
    fun aRejectedSendIsReportedAsAFailedAttemptAndNeverAsAnAcceptance() {
        val logs = CopyOnWriteArrayList<String>()
        val session = testSession(
            listener = object : AirPlaySessionListener {
                override fun onDebugLog(message: String) {
                    logs += message
                }
            },
        )
        val bridge = AirPlayIapTunnelStream(
            session = session,
            tunnel = IapTunnel(ByteArray(32), InetAddress.getByName("127.0.0.1")),
            sendCommand = { _, _ -> false },
            eventReady = { false },
        )

        try {
            val port = bridge.listen()
            Socket(InetAddress.getByName("127.0.0.1"), port).use { }

            assertThrows(IOException::class.java) { bridge.send(byteArrayOf(1)) }

            assertTrue("the rejection is reported once: $logs",
                tunnelLogs(logs,
                    "first iAP send not accepted bytes=1 eventReadyBeforeSend=false snapshot; " +
                        "cause not established").isNotEmpty())
            assertTrue("a rejected send is not an acceptance: $logs",
                tunnelLogs(logs, "iAPSendMessage").isEmpty())
        } finally {
            bridge.close()
            session.close()
        }
    }

    @Test
    fun aClosedTunnelClaimsNeitherAPeerNorAnAttempt() {
        val logs = CopyOnWriteArrayList<String>()
        val session = testSession(
            listener = object : AirPlaySessionListener {
                override fun onDebugLog(message: String) {
                    logs += message
                }
            },
        )
        val bridge = AirPlayIapTunnelStream(
            session = session,
            tunnel = IapTunnel(ByteArray(32), InetAddress.getByName("127.0.0.1")),
            sendCommand = { _, _ -> true },
            eventReady = { true },
        )
        bridge.listen()
        bridge.close()

        val error = assertThrows(IOException::class.java) { bridge.send(byteArrayOf(1)) }

        assertTrue(error.message!!, error.message!!.contains("closed"))
        assertTrue("no attempt was made: $logs", tunnelLogs(logs, "iAP send attempted").isEmpty())
        assertTrue("no acceptance was reported: $logs",
            tunnelLogs(logs, "iAPSendMessage").isEmpty())
        session.close()
    }

    /** Only the tunnel's own diagnostics: unrelated session lines are out of this test's scope. */
    private fun tunnelLogs(logs: List<String>, fragment: String): List<String> =
        logs.filter { it.contains("AirPlay iAP tunnel") && it.contains(fragment) }

    private fun testSession(
        listener: AirPlaySessionListener = object : AirPlaySessionListener {},
    ): AirPlaySession = AirPlaySession(
        socket = Socket(),
        config = AirPlayConfig(
            deviceName = "test",
            deviceId = "02:00:00:00:00:02",
            btMac = "02:00:00:00:00:01",
            sourceVersion = "1.0",
            main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
        ),
        identity = AirPlayIdentity.generate(),
        pairings = PairingStore(),
        mfi = null,
        listener = listener,
        media = object : AirPlayMediaHandler {},
    )

}
