package com.shilapi.niplay.ntda3

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.widget.CheckBox
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode

/** Circular selection indicator matching Variant D connection peer cards. */
internal class Ntda3CheckBadgeView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val checkPath = Path()
    var checked: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        val radius = size / 2f - density * 1.5f
        if (checked) {
            fillPaint.color = Ntda3UiTokens.BORDER_SELECTED
            canvas.drawCircle(cx, cy, radius, fillPaint)
            strokePaint.color = Ntda3UiTokens.ON_ACCENT
            strokePaint.strokeWidth = density * 2.2f
            checkPath.reset()
            checkPath.moveTo(cx - radius * 0.42f, cy + radius * 0.02f)
            checkPath.lineTo(cx - radius * 0.12f, cy + radius * 0.34f)
            checkPath.lineTo(cx + radius * 0.44f, cy - radius * 0.28f)
            canvas.drawPath(checkPath, strokePaint)
        } else {
            strokePaint.color = Ntda3UiTokens.PANEL_BORDER
            strokePaint.strokeWidth = density * 1.8f
            canvas.drawCircle(cx, cy, radius, strokePaint)
        }
    }
}

/** Crisp API 19 vector icon badge for each connection mode card. */
internal class Ntda3ModeIconBadge(
    context: Context,
    private val mode: WirelessHotspotMode,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val boxRect = RectF()
    private val arcRect = RectF()

    var selectedBadge: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        bgPaint.color = if (selectedBadge) Ntda3UiTokens.ACCENT_SOFT else Ntda3UiTokens.PANEL_ALT
        boxRect.set(0f, 0f, w, h)
        val radius = density * Ntda3UiTokens.INNER_RADIUS
        canvas.drawRoundRect(boxRect, radius, radius, bgPaint)

        val fg = if (selectedBadge) Ntda3UiTokens.BORDER_SELECTED else Ntda3UiTokens.MUTED
        iconPaint.color = fg
        iconPaint.strokeWidth = density * 2f
        dotPaint.color = fg

        val cx = w / 2f
        val cy = h / 2f
        val unit = minOf(w, h) * 0.32f
        when (mode) {
            WirelessHotspotMode.WIFI_P2P -> {
                // Head unit rectangle on left + phone rectangle on right + link dash between them.
                val headLeft = cx - unit * 1.05f
                val headRight = cx - unit * 0.1f
                boxRect.set(headLeft, cy - unit * 0.55f, headRight, cy + unit * 0.35f)
                canvas.drawRoundRect(boxRect, density * 2.5f, density * 2.5f, iconPaint)
                canvas.drawLine(
                    (headLeft + headRight) / 2f - unit * 0.28f,
                    cy + unit * 0.62f,
                    (headLeft + headRight) / 2f + unit * 0.28f,
                    cy + unit * 0.62f,
                    iconPaint,
                )
                boxRect.set(cx + unit * 0.32f, cy - unit * 0.35f, cx + unit * 1.0f, cy + unit * 0.65f)
                canvas.drawRoundRect(boxRect, density * 2.2f, density * 2.2f, iconPaint)
                canvas.drawLine(cx - unit * 0.05f, cy - unit * 0.65f, cx + unit * 0.58f, cy - unit * 0.65f, iconPaint)
            }
            WirelessHotspotMode.MANUAL -> {
                // Concentric hotspot broadcast waves.
                val baseY = cy + unit * 0.52f
                canvas.drawCircle(cx, baseY, density * 2.3f, dotPaint)
                for (scale in listOf(0.55f, 0.92f)) {
                    val r = unit * scale
                    arcRect.set(cx - r, baseY - r, cx + r, baseY + r)
                    canvas.drawArc(arcRect, -135f, 90f, false, iconPaint)
                }
            }
            WirelessHotspotMode.EXISTING_WIFI, WirelessHotspotMode.LOCAL_ONLY_HOTSPOT -> {
                // Router body + Wi-Fi arcs above.
                boxRect.set(cx - unit * 0.85f, cy + unit * 0.05f, cx + unit * 0.85f, cy + unit * 0.72f)
                canvas.drawRoundRect(boxRect, density * 2.5f, density * 2.5f, iconPaint)
                canvas.drawCircle(cx - unit * 0.42f, cy + unit * 0.39f, density * 1.6f, dotPaint)
                canvas.drawCircle(cx, cy + unit * 0.39f, density * 1.6f, dotPaint)
                val arcCenterY = cy - unit * 0.08f
                for (scale in listOf(0.45f, 0.78f)) {
                    val r = unit * scale
                    arcRect.set(cx - r, arcCenterY - r, cx + r, arcCenterY + r)
                    canvas.drawArc(arcRect, -135f, 90f, false, iconPaint)
                }
            }
        }
    }
}

/** Compact amber exclamation mark badge for impact notices. */
internal class Ntda3WarningBadgeView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Ntda3UiTokens.WARN_BG
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 1.2f
        color = Ntda3UiTokens.WARN_BORDER
    }
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ntda3UiTokens.WARN
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = minOf(w, h) / 2f
        rect.set(density, density, w - density, h - density)
        canvas.drawRoundRect(rect, r, r, bgPaint)
        canvas.drawRoundRect(rect, r, r, borderPaint)
        markPaint.textSize = minOf(w, h) * 0.62f
        val baseline = h / 2f - (markPaint.descent() + markPaint.ascent()) / 2f
        canvas.drawText("!", w / 2f, baseline, markPaint)
    }
}

/** Crisp API-19-compatible arrow/chevron glyph that mirrors cleanly under RTL layouts. */
internal class Ntda3DirectionDrawable(
    private val density: Float,
    val kind: Kind,
    val rtl: Boolean,
    color: Int = Ntda3UiTokens.TEXT,
) : android.graphics.drawable.Drawable() {
    enum class Kind { BACK_ARROW, CHEVRON }

    private val sizePx = ((if (kind == Kind.BACK_ARROW) 18 else 14) * density).toInt().coerceAtLeast(1)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = density * 2.0f
        this.color = color
    }
    private val path = Path()

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val radius = minOf(sizePx, minOf(b.width(), b.height())) * 0.32f
        val saved = canvas.save()
        if (rtl) canvas.scale(-1f, 1f, cx, cy)
        path.reset()
        when (kind) {
            Kind.BACK_ARROW -> {
                path.moveTo(cx + radius, cy)
                path.lineTo(cx - radius, cy)
                path.moveTo(cx - radius * 0.12f, cy - radius * 0.85f)
                path.lineTo(cx - radius, cy)
                path.lineTo(cx - radius * 0.12f, cy + radius * 0.85f)
            }
            Kind.CHEVRON -> {
                path.moveTo(cx - radius * 0.35f, cy - radius * 0.85f)
                path.lineTo(cx + radius * 0.45f, cy)
                path.lineTo(cx - radius * 0.35f, cy + radius * 0.85f)
            }
        }
        canvas.drawPath(path, strokePaint)
        canvas.restoreToCount(saved)
    }

    override fun setAlpha(alpha: Int) {
        strokePaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        strokePaint.colorFilter = colorFilter
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}

/**
 * Bento-styled pill toggle that subclasses [CheckBox] so accessibility semantics, click routing,
 * and existing CheckBox-based view tests remain intact while replacing API 19 Holo chrome.
 */
internal class Ntda3SwitchCheckBox(context: Context) : CheckBox(context) {
    private val density = resources.displayMetrics.density
    private val trackWidthPx = (52 * density).toInt()
    private val trackHeightPx = (30 * density).toInt()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 1.2f
        color = Ntda3UiTokens.TILE_BORDER
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val trackRect = RectF()

    init {
        buttonDrawable = null
        background = null
        text = ""
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        setPadding(0, 0, 0, 0)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(trackWidthPx, widthMeasureSpec),
            resolveSize(trackHeightPx, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val inset = density * 1f
        val top = (h - trackHeightPx) / 2f + inset
        val bottom = top + trackHeightPx - inset * 2f
        val left = (w - trackWidthPx) / 2f + inset
        val right = left + trackWidthPx - inset * 2f
        trackRect.set(left, top, right, bottom)
        val radius = (bottom - top) / 2f

        val alphaScale = if (isEnabled) 255 else 130
        if (isChecked) {
            trackPaint.color = Ntda3UiTokens.ACCENT
            trackPaint.alpha = alphaScale
            canvas.drawRoundRect(trackRect, radius, radius, trackPaint)
        } else {
            trackPaint.color = Ntda3UiTokens.PANEL_ALT
            trackPaint.alpha = alphaScale
            canvas.drawRoundRect(trackRect, radius, radius, trackPaint)
            borderPaint.alpha = alphaScale
            canvas.drawRoundRect(trackRect, radius, radius, borderPaint)
        }

        val thumbInset = density * 3f
        val thumbRadius = radius - thumbInset
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val onRight = if (rtl) !isChecked else isChecked
        val thumbCx = if (onRight) right - thumbInset - thumbRadius else left + thumbInset + thumbRadius
        val thumbCy = (top + bottom) / 2f
        thumbPaint.color = if (isChecked) Ntda3UiTokens.TEXT else Ntda3UiTokens.MUTED
        thumbPaint.alpha = alphaScale
        canvas.drawCircle(thumbCx, thumbCy, thumbRadius, thumbPaint)
    }
}

internal enum class Ntda3NavIconKind { CONNECTION, DISPLAY, AUDIO, VEHICLE, DIAGNOSTICS, ABOUT }

/** Crisp API-19-compatible Bento tile icon badge matching the Figma Cockpit UI 2.0 squircles. */
internal class Ntda3NavIconBadge(
    context: Context,
    private val kind: Ntda3NavIconKind,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Ntda3UiTokens.ACCENT_SOFT
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Ntda3UiTokens.ACCENT_LIGHT
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Ntda3UiTokens.ACCENT_LIGHT
    }
    private val boxRect = RectF()
    private val arcRect = RectF()
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        boxRect.set(0f, 0f, w, h)
        val corner = density * Ntda3UiTokens.INNER_RADIUS
        canvas.drawRoundRect(boxRect, corner, corner, bgPaint)

        val cx = w / 2f
        val cy = h / 2f
        val u = minOf(w, h) * 0.28f
        strokePaint.strokeWidth = density * 2f
        path.reset()

        when (kind) {
            Ntda3NavIconKind.CONNECTION -> {
                val baseY = cy + u * 0.55f
                canvas.drawCircle(cx, baseY, density * 2.1f, fillPaint)
                for (scale in listOf(0.55f, 0.95f)) {
                    val r = u * scale
                    arcRect.set(cx - r, baseY - r, cx + r, baseY + r)
                    canvas.drawArc(arcRect, -135f, 90f, false, strokePaint)
                }
            }
            Ntda3NavIconKind.DISPLAY -> {
                boxRect.set(cx - u * 0.9f, cy - u * 0.65f, cx + u * 0.9f, cy + u * 0.45f)
                canvas.drawRoundRect(boxRect, density * 2.5f, density * 2.5f, strokePaint)
                canvas.drawLine(cx - u * 0.4f, cy + u * 0.78f, cx + u * 0.4f, cy + u * 0.78f, strokePaint)
                canvas.drawLine(cx, cy + u * 0.45f, cx, cy + u * 0.78f, strokePaint)
            }
            Ntda3NavIconKind.AUDIO -> {
                path.moveTo(cx - u * 0.85f, cy - u * 0.3f)
                path.lineTo(cx - u * 0.45f, cy - u * 0.3f)
                path.lineTo(cx, cy - u * 0.72f)
                path.lineTo(cx, cy + u * 0.72f)
                path.lineTo(cx - u * 0.45f, cy + u * 0.3f)
                path.lineTo(cx - u * 0.85f, cy + u * 0.3f)
                path.close()
                canvas.drawPath(path, strokePaint)
                arcRect.set(cx - u * 0.1f, cy - u * 0.45f, cx + u * 0.65f, cy + u * 0.45f)
                canvas.drawArc(arcRect, -55f, 110f, false, strokePaint)
            }
            Ntda3NavIconKind.VEHICLE -> {
                path.moveTo(cx - u * 0.85f, cy + u * 0.05f)
                path.lineTo(cx - u * 0.55f, cy - u * 0.52f)
                path.lineTo(cx + u * 0.55f, cy - u * 0.52f)
                path.lineTo(cx + u * 0.85f, cy + u * 0.05f)
                path.lineTo(cx + u * 0.85f, cy + u * 0.52f)
                path.lineTo(cx - u * 0.85f, cy + u * 0.52f)
                path.close()
                canvas.drawPath(path, strokePaint)
                canvas.drawCircle(cx - u * 0.45f, cy + u * 0.25f, density * 1.8f, fillPaint)
                canvas.drawCircle(cx + u * 0.45f, cy + u * 0.25f, density * 1.8f, fillPaint)
            }
            Ntda3NavIconKind.DIAGNOSTICS -> {
                boxRect.set(cx - u * 0.68f, cy - u * 0.85f, cx + u * 0.68f, cy + u * 0.85f)
                canvas.drawRoundRect(boxRect, density * 2.2f, density * 2.2f, strokePaint)
                canvas.drawLine(cx - u * 0.34f, cy - u * 0.28f, cx + u * 0.34f, cy - u * 0.28f, strokePaint)
                canvas.drawLine(cx - u * 0.34f, cy + u * 0.12f, cx + u * 0.34f, cy + u * 0.12f, strokePaint)
                canvas.drawLine(cx - u * 0.34f, cy + u * 0.52f, cx + u * 0.12f, cy + u * 0.52f, strokePaint)
            }
            Ntda3NavIconKind.ABOUT -> {
                canvas.drawCircle(cx, cy, u * 0.85f, strokePaint)
                canvas.drawCircle(cx, cy - u * 0.36f, density * 1.6f, fillPaint)
                canvas.drawLine(cx, cy - u * 0.05f, cx, cy + u * 0.45f, strokePaint)
            }
        }
    }
}

internal enum class Ntda3PhoneBadgeTone { CONNECTED, READY, AUTO, WARN }

/** Pure API-19 vector smartphone status squircle badge (Night/Day token synchronized). */
internal class Ntda3PhoneIconBadge(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val boxRect = RectF()
    private val arcRect = RectF()

    var tone: Ntda3PhoneBadgeTone = Ntda3PhoneBadgeTone.READY
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val (bgColor, fgColor) = when (tone) {
            Ntda3PhoneBadgeTone.CONNECTED -> Ntda3UiTokens.ACTIVE_BG to Ntda3UiTokens.STATUS_ACTIVE
            Ntda3PhoneBadgeTone.WARN -> Ntda3UiTokens.WARN_BG to Ntda3UiTokens.WARN
            Ntda3PhoneBadgeTone.READY, Ntda3PhoneBadgeTone.AUTO ->
                Ntda3UiTokens.ACCENT_SOFT to Ntda3UiTokens.ACCENT_LIGHT
        }

        bgPaint.color = bgColor
        boxRect.set(0f, 0f, w, h)
        val corner = density * Ntda3UiTokens.INNER_RADIUS
        canvas.drawRoundRect(boxRect, corner, corner, bgPaint)

        strokePaint.color = fgColor
        strokePaint.strokeWidth = density * 1.85f
        fillPaint.color = fgColor

        val cx = w / 2f
        val cy = h / 2f
        val u = minOf(w, h) * 0.25f
        val phoneHalfW = u * 0.68f
        val phoneHalfH = u * 1.05f
        boxRect.set(cx - phoneHalfW, cy - phoneHalfH, cx + phoneHalfW, cy + phoneHalfH)
        canvas.drawRoundRect(boxRect, density * 2.8f, density * 2.8f, strokePaint)

        // Bottom home bar inside smartphone silhouette.
        val barY = cy + phoneHalfH * 0.62f
        canvas.drawLine(cx - phoneHalfW * 0.34f, barY, cx + phoneHalfW * 0.34f, barY, strokePaint)

        val endDir = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1f else 1f
        when (tone) {
            Ntda3PhoneBadgeTone.CONNECTED -> {
                val dotX = cx + endDir * (phoneHalfW + density * 3.2f)
                val dotY = cy - phoneHalfH * 0.62f
                canvas.drawCircle(dotX, dotY, density * 2.5f, fillPaint)
                val r = u * 0.55f
                arcRect.set(dotX - r, dotY - r, dotX + r, dotY + r)
                val startAngle = if (endDir > 0f) -75f else -155f
                canvas.drawArc(arcRect, startAngle, 55f, false, strokePaint)
            }
            Ntda3PhoneBadgeTone.AUTO -> {
                val arcCy = cy - phoneHalfH * 0.15f
                val outerR = phoneHalfW + density * 4.5f
                arcRect.set(cx - outerR, arcCy - outerR * 0.7f, cx + outerR, arcCy + outerR * 0.7f)
                canvas.drawArc(arcRect, -35f, 70f, false, strokePaint)
                canvas.drawArc(arcRect, 145f, 70f, false, strokePaint)
            }
            Ntda3PhoneBadgeTone.WARN -> {
                val dotX = cx + endDir * (phoneHalfW + density * 3.2f)
                val dotY = cy - phoneHalfH * 0.62f
                canvas.drawCircle(dotX, dotY, density * 2.7f, fillPaint)
            }
            Ntda3PhoneBadgeTone.READY -> {
                // Top earpiece line on dedicated ready phone.
                val earY = cy - phoneHalfH * 0.62f
                canvas.drawLine(cx - phoneHalfW * 0.25f, earY, cx + phoneHalfW * 0.25f, earY, strokePaint)
            }
        }
    }
}
