package com.shilapi.xcertplay

import android.graphics.Color

/** Semantic colors for DiPlay-owned chrome (Figma Cockpit UI 2.0 Night & Day). Media canvases and cluster-specific palettes stay separate. */
internal data class DiPlayPalette(
    val background: Int,
    val surface: Int,
    val subSurface: Int,
    val button: Int,
    val outline: Int,
    val railSelected: Int,
    val railSelectedOutline: Int,
    val primaryText: Int,
    val secondaryText: Int,
    val accent: Int,
    val onAccent: Int,
    val accentTrack: Int,
    val trackOff: Int,
    val warning: Int,
    val warningContainer: Int,
    val warningOutline: Int,
    val success: Int,
    val successContainer: Int,
    val successOutline: Int,
    val danger: Int,
    val ripple: Int,
    val focusRing: Int,
    val systemBar: Int,
    val systemBarIconsAreDark: Boolean,
    val overlayBackground: Int,
    val overlayPrimaryText: Int,
    val overlaySecondaryText: Int,
    val overlayAccent: Int,
    val overlayOnAccent: Int,
    val overlayAccentTrack: Int,
    val overlayTrackOff: Int,
    val overlayDanger: Int,
) {
    companion object {
        fun of(night: Boolean): DiPlayPalette = if (night) DARK else LIGHT

        val DARK = DiPlayPalette(
            background = Color.rgb(9, 14, 23),              // #090E17
            surface = Color.rgb(17, 25, 39),                // #111927
            subSurface = Color.rgb(22, 33, 51),             // #162133
            button = Color.rgb(29, 43, 64),                 // #1D2B40
            outline = Color.rgb(41, 59, 84),                // #293B54
            railSelected = Color.rgb(25, 50, 84),           // #193254
            railSelectedOutline = Color.rgb(123, 182, 255), // #7BB6FF
            primaryText = Color.rgb(244, 247, 252),         // #F4F7FC
            secondaryText = Color.rgb(168, 184, 206),       // #A8B8CE
            accent = Color.rgb(123, 182, 255),              // #7BB6FF
            onAccent = Color.rgb(9, 14, 23),                // #090E17
            accentTrack = Color.rgb(59, 141, 248),          // #3B8DF8
            trackOff = Color.rgb(41, 59, 84),               // #293B54
            warning = Color.rgb(245, 182, 66),              // #F5B642
            warningContainer = Color.rgb(45, 34, 18),       // #2D2212
            warningOutline = Color.rgb(106, 77, 34),        // #6A4D22
            success = Color.rgb(52, 211, 153),              // #34D399
            successContainer = Color.rgb(15, 45, 36),       // #0F2D24
            successOutline = Color.rgb(30, 92, 69),         // #1E5C45
            danger = Color.rgb(255, 107, 114),              // #FF6B72
            ripple = 0x333B8DF8,
            focusRing = Color.rgb(123, 182, 255),           // #7BB6FF
            systemBar = Color.rgb(9, 14, 23),               // #090E17
            systemBarIconsAreDark = false,
            overlayBackground = Color.rgb(12, 16, 19),
            overlayPrimaryText = Color.WHITE,
            overlaySecondaryText = Color.rgb(170, 180, 190),
            overlayAccent = Color.rgb(127, 205, 154),
            overlayOnAccent = Color.rgb(8, 17, 11),
            overlayAccentTrack = Color.rgb(78, 143, 102),
            overlayTrackOff = Color.rgb(64, 74, 80),
            overlayDanger = Color.rgb(190, 45, 45),
        )

        val LIGHT = DiPlayPalette(
            background = Color.rgb(235, 240, 247),          // #EBF0F7
            surface = Color.rgb(255, 255, 255),             // #FFFFFF
            subSurface = Color.rgb(245, 248, 252),          // #F5F8FC
            button = Color.rgb(220, 228, 240),              // #DCE4F0
            outline = Color.rgb(197, 210, 227),             // #C5D2E3
            railSelected = Color.rgb(230, 240, 255),        // #E6F0FF
            railSelectedOutline = Color.rgb(29, 99, 216),   // #1D63D8
            primaryText = Color.rgb(17, 24, 39),            // #111827
            secondaryText = Color.rgb(78, 94, 117),         // #4E5E75
            accent = Color.rgb(29, 99, 216),                // #1D63D8
            onAccent = Color.WHITE,                         // #FFFFFF
            accentTrack = Color.rgb(29, 99, 216),           // #1D63D8
            trackOff = Color.rgb(197, 210, 227),            // #C5D2E3
            warning = Color.rgb(154, 67, 6),                // #9A4306
            warningContainer = Color.rgb(254, 245, 231),    // #FEF5E7
            warningOutline = Color.rgb(243, 206, 150),      // #F3CE96
            success = Color.rgb(20, 114, 54),               // #147236
            successContainer = Color.rgb(231, 247, 238),    // #E7F7EE
            successOutline = Color.rgb(167, 223, 192),      // #A7DFC0
            danger = Color.rgb(200, 40, 50),                // #C82832
            ripple = 0x331D63D8,
            focusRing = Color.rgb(29, 99, 216),             // #1D63D8
            systemBar = Color.rgb(235, 240, 247),           // #EBF0F7
            systemBarIconsAreDark = true,
            overlayBackground = Color.rgb(244, 247, 250),
            overlayPrimaryText = Color.rgb(28, 28, 30),
            overlaySecondaryText = Color.rgb(75, 86, 101),
            overlayAccent = Color.rgb(35, 100, 58),
            overlayOnAccent = Color.WHITE,
            overlayAccentTrack = Color.rgb(35, 100, 58),
            overlayTrackOff = Color.rgb(168, 180, 190),
            overlayDanger = Color.rgb(155, 48, 48),
        )
    }
}
