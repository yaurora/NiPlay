package com.shilapi.niplay.ntda3

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AnwSocketClientTest {

    @Test
    fun connectFailureIncludesVendorStatusAndReturnedIndex() {
        val error = assertThrows(IOException::class.java) {
            connectAnwWithFallback(
                attempt = { _, _ -> AnwConnectAttemptResult(status = -1, index = 4) },
                nowMillis = { 0L },
            )
        }

        assertTrue(error.message!!.contains("Socket+GUID status=-1 index=4"))
    }

    @Test
    fun connectFailureIncludesMissingIndexWhenStatusSucceeds() {
        val error = assertThrows(IOException::class.java) {
            connectAnwWithFallback(
                attempt = { _, _ -> AnwConnectAttemptResult(status = 0, index = -1) },
                nowMillis = { 0L },
            )
        }

        assertTrue(error.message!!.contains("Socket+GUID status=0 index=-1"))
    }

    @Test
    fun connectResultAcceptsNonnegativeStatusAndIndex() {
        val first = connectAnwWithFallback(
            attempt = { _, _ -> AnwConnectAttemptResult(status = 0, index = 0) },
            nowMillis = { 0L },
        )
        val second = connectAnwWithFallback(
            attempt = { _, _ -> AnwConnectAttemptResult(status = 1, index = 3) },
            nowMillis = { 0L },
        )

        assertEquals(0, first.index)
        assertEquals(3, second.index)
    }

    @Test
    fun roleLadderStartsWithSocketFamily() {
        assertEquals(AnwTransportFamily.SOCKET, initialAnwFamily(AnwBluetoothMode.ROLE_LADDER))
        assertEquals(AnwTransportFamily.SOCKET, initialAnwFamily(AnwBluetoothMode.CLIENT))
        assertEquals(AnwTransportFamily.SOCKET, initialAnwFamily(AnwBluetoothMode.LISTEN_SOCKET))
        assertEquals(AnwTransportFamily.SPP, initialAnwFamily(AnwBluetoothMode.LISTEN_SPP))
    }

    @Test
    fun freshLaunchHintReusesVerifiedAddressAfterPowerCheckWithoutFullLookup() {
        var powerChecks = 0
        var fullLookups = 0
        val saved = mutableListOf<String>()
        val result = resolveAnwRemoteAddressWithHint(
            hint = AnwBluetoothLaunchHint("11:22:33:44:55:66", verifiedAtMillis = 1_000L),
            effectivePreferred = "11:22:33:44:55:66",
            nowMillis = 5_500L,
            requirePowered = { powerChecks++ },
            saveConnectedAddress = saved::add,
            onStatus = {},
            fallbackLookup = {
                fullLookups++
                "AA:BB:CC:DD:EE:FF"
            },
        )

        assertEquals("11:22:33:44:55:66", result)
        assertEquals(1, powerChecks)
        assertEquals(0, fullLookups)
        assertEquals(listOf("11:22:33:44:55:66"), saved)
    }

    @Test
    fun expiredOrMismatchedLaunchHintFallsBackToFullLookup() {
        var fullLookups = 0
        val expired = resolveAnwRemoteAddressWithHint(
            hint = AnwBluetoothLaunchHint("11:22:33:44:55:66", verifiedAtMillis = 1_000L),
            effectivePreferred = "11:22:33:44:55:66",
            nowMillis = 1_000L + LAUNCH_HINT_FRESHNESS_MS + 1L,
            requirePowered = {},
            saveConnectedAddress = {},
            onStatus = {},
            fallbackLookup = {
                fullLookups++
                "11:22:33:44:55:66"
            },
        )
        val mismatched = resolveAnwRemoteAddressWithHint(
            hint = AnwBluetoothLaunchHint("11:22:33:44:55:66", verifiedAtMillis = 1_000L),
            effectivePreferred = "99:88:77:66:55:44",
            nowMillis = 2_000L,
            requirePowered = {},
            saveConnectedAddress = {},
            onStatus = {},
            fallbackLookup = {
                fullLookups++
                "99:88:77:66:55:44"
            },
        )

        assertEquals("11:22:33:44:55:66", expired)
        assertEquals("99:88:77:66:55:44", mismatched)
        assertEquals(2, fullLookups)
    }

    @Test
    fun freshLaunchHintFailsFastWhenBluetoothPowerIsOff() {
        var fullLookups = 0
        val error = assertThrows(IOException::class.java) {
            resolveAnwRemoteAddressWithHint(
                hint = AnwBluetoothLaunchHint("11:22:33:44:55:66", verifiedAtMillis = 1_000L),
                effectivePreferred = "",
                nowMillis = 1_500L,
                requirePowered = { throw IOException("ANW bluetooth is not on (powerStatus=0)") },
                saveConnectedAddress = {},
                onStatus = {},
                fallbackLookup = {
                    fullLookups++
                    "11:22:33:44:55:66"
                },
            )
        }

        assertTrue(error.message!!.contains("powerStatus=0"))
        assertEquals(0, fullLookups)
    }
}
