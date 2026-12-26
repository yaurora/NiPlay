package com.shilapi.niplay.ntda3

import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

@RunWith(RobolectricTestRunner::class)
class Ntda3UiTokensTest {
    @Test
    fun controlHeightsAreTouchableAndTheRadiusStaysInsideThem() {
        listOf(Ntda3UiTokens.CONTROL_HEIGHT, Ntda3UiTokens.FIELD_HEIGHT).forEach { height ->
            assertTrue("$height dp is below the 44 dp touch target", height >= 44)
            val radius = Ntda3UiTokens.controlRadius(height)
            assertTrue("radius $radius dp does not round a $height dp control", radius in 1..height)
        }
    }

    @Test
    fun nightAndDayPalettesMeetWcagContrastTargets() {
        for (palette in listOf(Ntda3Palette.NIGHT, Ntda3Palette.DAY)) {
            assertContrastAtLeast(palette.text, palette.background, 4.5)
            assertContrastAtLeast(palette.text, palette.panel, 4.5)
            assertContrastAtLeast(palette.muted, palette.background, 4.5)
            assertContrastAtLeast(palette.muted, palette.panel, 4.5)
            assertContrastAtLeast(palette.accentLight, palette.panel, 4.5)
            assertContrastAtLeast(palette.onAccent, palette.accent, 4.5)
            assertContrastAtLeast(palette.statusActive, palette.panel, 4.5)
            assertContrastAtLeast(palette.warn, palette.panel, 4.5)
            assertContrastAtLeast(palette.statusFailure, palette.panel, 4.5)
        }
    }

    @Test
    fun figmaCockpitTokensAndGeometryAreLocked() {
        assertEquals(Color.rgb(9, 14, 23), Ntda3UiTokens.BACKGROUND)
        assertEquals(Color.rgb(17, 25, 39), Ntda3UiTokens.PANEL)
        assertEquals(Color.rgb(22, 33, 51), Ntda3UiTokens.PANEL_ALT)
        assertEquals(Color.rgb(59, 141, 248), Ntda3UiTokens.ACCENT)
        assertEquals(Color.rgb(123, 182, 255), Ntda3UiTokens.ACCENT_LIGHT)
        assertEquals(Color.rgb(9, 14, 23), Ntda3UiTokens.ON_ACCENT)
        assertEquals(Color.rgb(244, 247, 252), Ntda3UiTokens.TEXT)
        assertEquals(Color.rgb(168, 184, 206), Ntda3UiTokens.MUTED)

        assertEquals(Color.rgb(235, 240, 247), Ntda3Palette.DAY.background)
        assertEquals(Color.rgb(255, 255, 255), Ntda3Palette.DAY.panel)
        assertEquals(Color.rgb(29, 99, 216), Ntda3Palette.DAY.accent)
        assertEquals(Color.rgb(17, 24, 39), Ntda3Palette.DAY.text)

        assertEquals(64, Ntda3UiTokens.HERO_PRIMARY_HEIGHT)
        assertEquals(56, Ntda3UiTokens.CONTROL_HEIGHT)
        assertEquals(52, Ntda3UiTokens.FIELD_HEIGHT)
        assertEquals(24, Ntda3UiTokens.HERO_RADIUS)
        assertEquals(18, Ntda3UiTokens.PANEL_RADIUS)
        assertEquals(14, Ntda3UiTokens.INNER_RADIUS)
    }

    private fun assertContrastAtLeast(fg: Int, bg: Int, minimum: Double) {
        val l1 = luminance(fg)
        val l2 = luminance(bg)
        val ratio = (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
        assertTrue("Expected contrast >= $minimum, was $ratio", ratio >= minimum)
    }

    private fun luminance(color: Int): Double {
        fun channel(v: Int): Double {
            val n = v / 255.0
            return if (n <= 0.04045) n / 12.92 else ((n + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(Color.red(color)) +
            0.7152 * channel(Color.green(color)) +
            0.0722 * channel(Color.blue(color))
    }
}
