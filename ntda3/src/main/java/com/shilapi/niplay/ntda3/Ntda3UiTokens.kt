package com.shilapi.niplay.ntda3

import android.graphics.Color

/**
 * The cockpit visual system (Modern Automotive Fusion · Figma 2.0) in one place: spacing,
 * control geometry, type levels, and Night/Day semantic palettes. Every size here is dp or sp,
 * so a gap, height, or radius is never a literal at a call site and a control's corner radius
 * follows its height.
 */
internal object Ntda3UiTokens {

    // Spacing (dp).
    const val GAP_XS = 6
    const val GAP_S = 10
    const val GAP_M = 14
    const val GAP_L = 20
    const val PANEL_PADDING = 20
    const val SCREEN_PADDING_H = 24
    const val SCREEN_PADDING_V = 20

    // Control & card geometry (dp): controls in one horizontal row share height.
    const val CONTROL_HEIGHT = 56
    const val HERO_PRIMARY_HEIGHT = 64
    const val FIELD_HEIGHT = 52
    const val ICON_BADGE_SIZE = 44
    const val CHECK_BADGE_SIZE = 26
    const val WARN_BADGE_SIZE = 22
    const val HERO_RADIUS = 24
    const val PANEL_RADIUS = 18
    const val INNER_RADIUS = 14
    const val PANEL_STROKE = 1
    const val BORDER_SELECTED_STROKE = 2
    const val STATUS_DOT_SIZE = 12
    const val PILL_DOT_SIZE = 7
    const val PILL_HEIGHT = 30
    const val HERO_BAR_HEIGHT = 4
    const val DIVIDER_HEIGHT = 1
    const val PREVIEW_HEIGHT = 160
    const val PHONE_PICKER_MAX_WIDTH = 620
    const val PHONE_PICKER_MAX_LIST_HEIGHT = 340

    /**
     * Below this width the cockpit stacks side-by-side blocks instead of squeezing them: the
     * 800x480 head units are narrow, the 1280x720 baseline is not. One threshold, one place.
     */
    const val NARROW_MAX_WIDTH = 900

    /** Radius follows the control height, so a control never sets its own radius. */
    fun controlRadius(heightDp: Int = CONTROL_HEIGHT): Int = heightDp / 4

    // Type scale (sp).
    const val TEXT_BRAND = 28f
    const val TEXT_HERO_STATUS = 30f
    const val TEXT_TITLE = 24f
    const val TEXT_OPTION_TITLE = 21f
    const val TEXT_STATUS = 22f
    const val TEXT_CARD_TITLE = 17f
    const val TEXT_METRIC = 34f
    const val TEXT_BODY = 16f
    const val TEXT_HINT = 13f
    const val TEXT_LABEL = 12f

    // Figma Color · Night cockpit surfaces and text roles.
    val BACKGROUND = Ntda3Palette.NIGHT.background
    val PANEL = Ntda3Palette.NIGHT.panel
    val PANEL_ALT = Ntda3Palette.NIGHT.panelAlt
    val PANEL_ELEVATED = Ntda3Palette.NIGHT.panelElevated
    val PANEL_SELECTED = Ntda3Palette.NIGHT.panelSelected
    val PANEL_ACTION_BAR = Ntda3Palette.NIGHT.panelActionBar
    val PANEL_BORDER = Ntda3Palette.NIGHT.panelBorder
    val TILE_BORDER = Ntda3Palette.NIGHT.tileBorder
    val BORDER_SELECTED = Ntda3Palette.NIGHT.borderSelected
    val DIVIDER = Ntda3Palette.NIGHT.divider

    val ACCENT = Ntda3Palette.NIGHT.accent
    val ACCENT_LIGHT = Ntda3Palette.NIGHT.accentLight
    val ACCENT_SOFT = Ntda3Palette.NIGHT.accentSoft
    val ON_ACCENT = Ntda3Palette.NIGHT.onAccent

    val TEXT = Ntda3Palette.NIGHT.text
    val MUTED = Ntda3Palette.NIGHT.muted
    val TEXT_SUBTLE = Ntda3Palette.NIGHT.textSubtle

    // Status roles (always accompanied by text labels).
    val STATUS_IDLE = Ntda3Palette.NIGHT.muted
    val STATUS_CONNECTING = Ntda3Palette.NIGHT.accentLight
    val STATUS_ACTIVE = Ntda3Palette.NIGHT.statusActive
    val ACTIVE_BG = Ntda3Palette.NIGHT.activeBg
    val ACTIVE_BORDER = Ntda3Palette.NIGHT.activeBorder
    val STATUS_FAILURE = Ntda3Palette.NIGHT.statusFailure

    val WARN = Ntda3Palette.NIGHT.warn
    val WARN_BG = Ntda3Palette.NIGHT.warnBg
    val WARN_BORDER = Ntda3Palette.NIGHT.warnBorder
    val ERR = Ntda3Palette.NIGHT.statusFailure
}

/** Dual-theme semantic palette matching the Figma `Color · Night` and `Color · Day` collections. */
internal data class Ntda3Palette(
    val background: Int,
    val panel: Int,
    val panelAlt: Int,
    val panelElevated: Int,
    val panelSelected: Int,
    val panelActionBar: Int,
    val panelBorder: Int,
    val tileBorder: Int,
    val borderSelected: Int,
    val divider: Int,
    val accent: Int,
    val accentLight: Int,
    val accentSoft: Int,
    val onAccent: Int,
    val text: Int,
    val muted: Int,
    val textSubtle: Int,
    val statusActive: Int,
    val activeBg: Int,
    val activeBorder: Int,
    val statusFailure: Int,
    val warn: Int,
    val warnBg: Int,
    val warnBorder: Int,
) {
    companion object {
        fun of(night: Boolean): Ntda3Palette = if (night) NIGHT else DAY

        val NIGHT = Ntda3Palette(
            background = Color.rgb(9, 14, 23),          // #090E17
            panel = Color.rgb(17, 25, 39),              // #111927
            panelAlt = Color.rgb(22, 33, 51),           // #162133
            panelElevated = Color.rgb(29, 43, 64),      // #1D2B40
            panelSelected = Color.rgb(25, 50, 84),      // #193254
            panelActionBar = Color.rgb(19, 38, 66),     // #132642
            panelBorder = Color.rgb(41, 59, 84),        // #293B54
            tileBorder = Color.rgb(57, 80, 111),        // #39506F
            borderSelected = Color.rgb(123, 182, 255),  // #7BB6FF
            divider = Color.rgb(41, 59, 84),            // #293B54
            accent = Color.rgb(59, 141, 248),           // #3B8DF8
            accentLight = Color.rgb(123, 182, 255),     // #7BB6FF
            accentSoft = Color.rgb(25, 50, 84),         // #193254
            onAccent = Color.rgb(9, 14, 23),            // #090E17
            text = Color.rgb(244, 247, 252),            // #F4F7FC
            muted = Color.rgb(168, 184, 206),           // #A8B8CE
            textSubtle = Color.rgb(125, 144, 170),      // #7D90AA
            statusActive = Color.rgb(52, 211, 153),     // #34D399
            activeBg = Color.rgb(15, 45, 36),           // #0F2D24
            activeBorder = Color.rgb(30, 92, 69),       // #1E5C45
            statusFailure = Color.rgb(255, 107, 114),   // #FF6B72
            warn = Color.rgb(245, 182, 66),             // #F5B642
            warnBg = Color.rgb(45, 34, 18),             // #2D2212
            warnBorder = Color.rgb(106, 77, 34),        // #6A4D22
        )

        val DAY = Ntda3Palette(
            background = Color.rgb(235, 240, 247),      // #EBF0F7
            panel = Color.rgb(255, 255, 255),           // #FFFFFF
            panelAlt = Color.rgb(245, 248, 252),        // #F5F8FC
            panelElevated = Color.rgb(220, 228, 240),   // #DCE4F0
            panelSelected = Color.rgb(230, 240, 255),   // #E6F0FF
            panelActionBar = Color.rgb(255, 255, 255),  // #FFFFFF
            panelBorder = Color.rgb(197, 210, 227),     // #C5D2E3
            tileBorder = Color.rgb(197, 210, 227),      // #C5D2E3
            borderSelected = Color.rgb(29, 99, 216),    // #1D63D8
            divider = Color.rgb(197, 210, 227),         // #C5D2E3
            accent = Color.rgb(29, 99, 216),            // #1D63D8
            accentLight = Color.rgb(29, 99, 216),       // #1D63D8
            accentSoft = Color.rgb(230, 240, 255),      // #E6F0FF
            onAccent = Color.WHITE,                     // #FFFFFF
            text = Color.rgb(17, 24, 39),               // #111827
            muted = Color.rgb(78, 94, 117),             // #4E5E75
            textSubtle = Color.rgb(107, 123, 145),      // #6B7B91
            statusActive = Color.rgb(20, 114, 54),      // #147236
            activeBg = Color.rgb(231, 247, 238),        // #E7F7EE
            activeBorder = Color.rgb(167, 223, 192),    // #A7DFC0
            statusFailure = Color.rgb(200, 40, 50),     // #C82832
            warn = Color.rgb(154, 67, 6),               // #9A4306
            warnBg = Color.rgb(254, 245, 231),          // #FEF5E7
            warnBorder = Color.rgb(243, 206, 150),      // #F3CE96
        )
    }
}
