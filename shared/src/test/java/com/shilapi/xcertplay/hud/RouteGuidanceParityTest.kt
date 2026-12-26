package com.shilapi.xcertplay.hud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class RouteGuidanceParityTest {
    @Test
    fun capturedRightTurnPayloadProducesIdenticalBydAndPortableGuidance() {
        val maneuver = tlvs(
            tlv(0x01, 0, 2), tlv(0x03, 2), tlv(0x04, *utf8z("Am Wehr")), tlv(0x08, 0),
        )
        val route = tlvs(
            tlv(0x01, 1), tlv(0x03, *utf8z("Hauptstraße")),
            tlv(0x05, 0, 0, 0, 0, 0x68, 0xd5, 0x2a, 0x40),
            tlv(0x0a, 0, 0, 1, 44), tlv(0x0d, 0, 2),
        )
        val portable = RouteGuidanceState()
        val byd = BydHudRouteState()
        listOf(0x5202 to maneuver, 0x5201 to route).forEach { (id, payload) ->
            portable.accept(id, payload)
            byd.accept(id, payload)
        }
        val apple = byd.currentApple()!!
        val expected = ClusterTurnGuidance(3, 0, 300, "Am Wehr",
            arrivalEpochSeconds = 0x68d52a40L)

        val actual = ClusterTurnGuidance.from(portable.currentApple()!!)

        assertEquals(expected, actual)
        assertEquals(BydClusterFrame(3, 0, 300, "Am Wehr"), BydClusterFrame.from(apple))
        assertEquals(3, actual.icon)
        assertEquals(300, actual.distanceMeters)
        assertEquals("Am Wehr", actual.road)
        assertEquals(0x68d52a40L, actual.arrivalEpochSeconds)
    }

    @Test
    fun goldenManeuversCoverDrivingSideDestinationAndUnknownTypes() {
        val cases = listOf(
            AppleManeuver(50, 1, 0) to ClusterTurnGuidance(2, 0, 50, ""),
            AppleManeuver(50, 4, 0) to ClusterTurnGuidance(8, 0, 50, ""),
            AppleManeuver(50, 4, 1) to ClusterTurnGuidance(19, 0, 50, ""),
            AppleManeuver(50, 29, 0) to ClusterTurnGuidance(11, 2, 50, ""),
            AppleManeuver(50, 29, 1) to ClusterTurnGuidance(17, 2, 50, ""),
            AppleManeuver(50, 10, 0) to ClusterTurnGuidance(15, 0, 50, ""),
            AppleManeuver(50, 99, 0) to ClusterTurnGuidance(0, 0, 50, ""),
        )

        cases.forEach { (apple, expected) ->
            assertEquals(expected, ClusterTurnGuidance.from(apple))
            val byd = BydClusterFrame.from(apple)
            assertEquals(expected.icon, byd.icon)
            assertEquals(expected.roundaboutExit, byd.roundaboutExit)
            assertEquals(expected.distanceMeters, byd.distanceMeters)
        }
    }

    @Test
    fun capturedGoogleMapsSourcePayloadLeavesBothPathsWithoutGuidance() {
        // Older iPhone + Google Maps: source name followed by "no route guidance".
        val source = byteArrayOf(
            0x00, 0x10, 0x00, 0x13, 'G'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(),
            'g'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(), ' '.code.toByte(),
            'M'.code.toByte(), 'a'.code.toByte(), 'p'.code.toByte(), 's'.code.toByte(), 0x00,
            0x00, 0x05, 0x00, 0x14, 0x00,
        )
        val portable = RouteGuidanceState()
        val byd = BydHudRouteState()

        portable.accept(0x5201, source)
        byd.accept(0x5201, source)

        assertNull(portable.currentApple())
        assertNull(byd.currentApple())
    }

    private fun tlv(type: Int, vararg value: Int): ByteArray = ByteArrayOutputStream().apply {
        val length = value.size + 4
        write(length ushr 8 and 0xff); write(length and 0xff)
        write(type ushr 8 and 0xff); write(type and 0xff)
        value.forEach(::write)
    }.toByteArray()

    private fun tlvs(vararg values: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        values.forEach(::write)
    }.toByteArray()

    private fun utf8z(value: String) = value.toByteArray(Charsets.UTF_8).map { it.toInt() }.toIntArray() + intArrayOf(0)
}
