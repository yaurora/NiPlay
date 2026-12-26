package com.shilapi.ntda3widi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WidiProbeAndDiagnosticsTest {
    @Test
    fun parseArpNeighborsFiltersTargetP2pInterfaceAndIncompleteRows() {
        val sample = listOf(
            "IP address       HW type     Flags       HW address            Mask     Device",
            "192.168.49.123   0x1         0x2         aa:bb:cc:dd:ee:ff     *        p2p-wlan0-0",
            "192.168.49.124   0x1         0x0         00:00:00:00:00:00     *        p2p-wlan0-0",
            "192.168.49.125   0x1         0x0         11:22:33:44:55:66     *        p2p-wlan0-0",
            "192.168.1.50     0x1         0x2         22:33:44:55:66:77     *        wlan0",
        )

        val entries = parseArpNeighbors(sample, "p2p-wlan0-0")
        assertEquals(1, entries.size)
        assertEquals(
            ArpNeighbor(
                ipAddress = "192.168.49.123",
                macAddress = "aa:bb:cc:dd:ee:ff",
                flags = "0x2",
                device = "p2p-wlan0-0",
            ),
            entries[0],
        )
    }

    @Test
    fun redactHelpersMaskSensitiveValues() {
        assertEquals("<empty>", redactPassphrase(null))
        assertEquals("<empty>", redactPassphrase(""))
        val maskedPass = redactPassphrase("superSecret123")
        assertFalse(maskedPass.contains("superSecret123"))
        assertTrue(maskedPass.contains("14"))

        assertEquals("<none>", redactMac(null))
        assertEquals("xx:xx:xx:xx:ee:ff", redactMac("aa:bb:cc:dd:ee:ff"))
    }

    @Test
    fun probeServerHandlesHttpGetAndBareTcpConnectWithoutLeakingSecrets() {
        val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
        val hits = Collections.synchronizedList(mutableListOf<ProbeHit>())
        val twoHitsLatch = CountDownLatch(2)

        val server = WidiProbeServer(
            bindAddress = loopback,
            preferredPort = 0,
            statusSupplier = { "ssid=DIRECT-xy-NTDA3\npassphrase=${redactPassphrase("TopSecret99")}\n" },
            onHit = { hit ->
                hits += hit
                twoHitsLatch.countDown()
            },
        )

        server.use { probe ->
            assertTrue(probe.port > 0)

            // 1. HTTP GET request
            Socket("127.0.0.1", probe.port).use { socket ->
                val out = socket.getOutputStream()
                out.write("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()

                val response = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                    .readText()
                assertTrue(response.startsWith("HTTP/1.1 200 OK"))
                assertTrue(response.contains("NTDA3 Wi-Di"))
                assertTrue(response.contains("DIRECT-xy-NTDA3"))
                assertFalse(response.contains("TopSecret99"))
            }

            // 2. Bare TCP connect + close
            Socket("127.0.0.1", probe.port).use { _ ->
                // No payload sent; closing triggers EOF in server reader.
            }

            assertTrue("Expected two probe hits", twoHitsLatch.await(3, TimeUnit.SECONDS))
            assertEquals(2, probe.hits)
            assertEquals("GET / HTTP/1.1", hits[0].requestSummary)
            assertEquals("<tcp-connect-only>", hits[1].requestSummary)
        }
    }
}
