package com.shilapi.niplay.ntda3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class Ntda3MfiChipPathTest {

    @Test
    fun absentMarkerKeepsTheLocalIdentity() {
        assertNull(Ntda3CarPlaySession.mfiChipI2cPath(File(temporaryDirectory(), "absent")))
    }

    @Test
    fun emptyMarkerFallsBackToTheStockBus() {
        assertEquals("/dev/i2c-0", resolve(""))
        assertEquals("/dev/i2c-0", resolve("   \n"))
    }

    @Test
    fun markerContentSelectsTheBus() {
        assertEquals("/dev/i2c-1", resolve("/dev/i2c-1"))
        assertEquals("/dev/i2c-12", resolve("  /dev/i2c-12\n"))
    }

    @Test
    fun invalidMarkerContentFallsBackToTheStockBus() {
        assertEquals("/dev/i2c-0", resolve("i2c-1"))
        assertEquals("/dev/i2c-0", resolve("/dev/i2c-x"))
        assertEquals("/dev/i2c-0", resolve("/dev/i2c-"))
        assertEquals("/dev/i2c-0", resolve("/dev/i2c-0/../1"))
        assertEquals("/dev/i2c-0", resolve("/dev/i2c-0 extra"))
    }

    private fun resolve(content: String): String? {
        val marker = File(temporaryDirectory(), "niplay-mfi-chip")
        marker.writeText(content)
        return Ntda3CarPlaySession.mfiChipI2cPath(marker)
    }

    private fun temporaryDirectory(): File =
        File(System.getProperty("java.io.tmpdir"), "ntda3-mfi-chip-${System.nanoTime()}")
            .apply { mkdirs() }
}
