package com.shilapi.xcertplay.airplay

import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayMediaEngineIapTunnelTest {
    private val handled = mutableListOf<BlockingDuplexByteStream>()

    @Test
    fun type130DataStreamInstallsTheTunnelAndHandsItToTheRegisteredHandler() = withSession { session ->
        val engine = CarPlayMediaEngine(object : MediaSink {})
        engine.setIapTunnelHandler { stream ->
            handled += stream
            true
        }

        val response = engine.onDataStream(session, iapDataStreamSetup())

        assertEquals(130, response?.get("type"))
        assertTrue("tunnel dataPort advertised", (response?.get("dataPort") as? Int ?: 0) > 0)
        assertTrue("the handler must not run before the SETUP response is sent", handled.isEmpty())

        engine.onSetupResponseSent(session)

        assertEquals(1, handled.size)
    }

    @Test
    fun type130IsNotAcceptedThroughTheLegacyFallbackBeforeTheWirelessHandlerIsReady() = withSession { session ->
        val engine = CarPlayMediaEngine(object : MediaSink {})
        engine.setIapTunnelHandlerRequired(true)

        assertNull(engine.onDataStream(session, iapDataStreamSetup()))
        assertTrue(handled.isEmpty())
    }

    @Test
    fun aNewSessionGetsATunnelHandlerAfterThePreviousSessionWasLost() {
        val engine = CarPlayMediaEngine(object : MediaSink {})
        engine.setIapTunnelHandler { stream ->
            handled += stream
            true
        }
        withSession { first ->
            assertNotNull(engine.onDataStream(first, iapDataStreamSetup()))
            engine.onSetupResponseSent(first)
            assertEquals(1, handled.size)
            engine.onSessionClosed(first)
        }
        withSession { second ->
            assertNotNull(
                "the tunnel handler must survive the previous session's loss",
                engine.onDataStream(second, iapDataStreamSetup()),
            )
            engine.onSetupResponseSent(second)
            assertEquals(2, handled.size)
        }
    }

    @Test
    fun type130ReportsListeningAndAPeerConnectionOnlyAfterTheSocketIsAccepted() {
        val logs = CopyOnWriteArrayList<String>()
        withSession(loggingListener(logs)) { session ->
            val engine = CarPlayMediaEngine(object : MediaSink {})
            engine.setIapTunnelHandler { true }

            val response = engine.onDataStream(session, iapDataStreamSetup())
            val port = response?.get("dataPort") as Int

            assertTrue("listener reported: $logs",
                tunnelLogs(logs, "listener bound port=$port").isNotEmpty())
            assertTrue("the wireless handler owns the tunnel: $logs",
                tunnelLogs(logs, "accepts the wireless iAP2 handler").isNotEmpty())
            assertTrue("listening is not a peer connection: $logs",
                tunnelLogs(logs, "peer connected").isEmpty())

            Socket(InetAddress.getByName("127.0.0.1"), port).use { }
            awaitTunnelLog(logs, "peer connected")

            assertTrue("no address in the tunnel diagnostics: $logs",
                tunnelLogs(logs, "127.0.0.1").isEmpty())
            assertTrue("no payload bytes in the tunnel diagnostics: $logs",
                tunnelLogs(logs, "hex=").isEmpty())
            engine.onSetupResponseSent(session)
        }
    }

    @Test
    fun theLegacySinkReportsItsOwnAcceptanceAndThePeerConnection() {
        val logs = CopyOnWriteArrayList<String>()
        withSession(loggingListener(logs)) { session ->
            val engine = CarPlayMediaEngine(object : MediaSink {})

            val response = engine.onDataStream(session, iapDataStreamSetup())
            val port = response?.get("dataPort") as Int

            assertTrue("the legacy sink owns the tunnel: $logs",
                tunnelLogs(logs, "accepts the legacy sink").isNotEmpty())
            assertTrue("listening is not a peer connection: $logs",
                tunnelLogs(logs, "peer connected").isEmpty())

            Socket(InetAddress.getByName("127.0.0.1"), port).use { }
            awaitTunnelLog(logs, "peer connected")
        }
    }

    @Test
    fun aRepeatedType130SetupReplacesTheLegacyListenerInsteadOfLeakingIt() {
        withSession { session ->
            val engine = CarPlayMediaEngine(object : MediaSink {})

            val first = engine.onDataStream(session, iapDataStreamSetup())?.get("dataPort") as Int
            assertTrue("the first legacy listener accepts a peer", connects(first))

            val second = engine.onDataStream(session, iapDataStreamSetup())?.get("dataPort") as Int

            assertEquals("the replaced listener must be closed", false, connects(first))
            assertTrue("the current listener still accepts a peer", connects(second))
        }
    }

    /** True when the advertised data port accepts a TCP connection; a closed listener refuses it. */
    private fun connects(port: Int): Boolean = try {
        Socket(InetAddress.getByName("127.0.0.1"), port).use { true }
    } catch (_: IOException) {
        false
    }

    private fun loggingListener(logs: MutableList<String>) = object : AirPlaySessionListener {
        override fun onDebugLog(message: String) {
            logs += message
        }
    }

    /** Only the tunnel's own diagnostics; unrelated session lines are out of this test's scope. */
    private fun tunnelLogs(logs: List<String>, fragment: String): List<String> =
        logs.filter { it.contains("AirPlay iAP tunnel") && it.contains(fragment) }

    /** The accept thread reports the peer; wait for it instead of assuming when it ran. */
    private fun awaitTunnelLog(logs: List<String>, fragment: String) {
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            if (tunnelLogs(logs, fragment).isNotEmpty()) return
            Thread.sleep(10)
        }
        assertTrue("expected a tunnel log containing '$fragment', saw $logs", false)
    }

    private fun iapDataStreamSetup(): Map<String, Any?> = mapOf(
        "type" to 130L,
        "clientTypeUUID" to "E9459FD0-BCAD-4C45-820F-1E72447EF2F2",
        "seed" to 1L,
    )

    /** A session whose control peer is 127.0.0.1, with a pair-verify shared secret installed. */
    private fun withSession(
        listener: AirPlaySessionListener = object : AirPlaySessionListener {},
        block: (AirPlaySession) -> Unit,
    ) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { control ->
            val client = Socket(InetAddress.getByName("127.0.0.1"), control.localPort)
            val accepted = control.accept()
            val session = AirPlaySession(
                socket = client,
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
            session.pairVerify.installVerifiedSecretForTest(ByteArray(32) { 1 })
            try {
                block(session)
            } finally {
                session.close()
                accepted.close()
            }
        }
    }
}
