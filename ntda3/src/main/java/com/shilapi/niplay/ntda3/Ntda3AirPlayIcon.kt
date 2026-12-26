package com.shilapi.niplay.ntda3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import com.shilapi.xcertplay.airplay.AirPlayIcon
import java.io.ByteArrayOutputStream

/**
 * Loads and caches the NiPlay OEM icon advertised in `/info` `oemIcons`.
 * Kept square and <= [MAX_SIZE_PX] px to avoid oversized PNG disconnects (#567), 100% API 19 safe.
 */
internal object Ntda3AirPlayIcon {
    const val TARGET_SIZE_PX = 120
    const val MAX_SIZE_PX = 192
    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(),
        0x50,
        0x4E,
        0x47,
        0x0D,
        0x0A,
        0x1A,
        0x0A,
    )
    private val lock = Any()
    @Volatile private var cached: AirPlayIcon? = null

    fun load(context: Context, onDiagnostic: (String) -> Unit = {}): AirPlayIcon? {
        cached?.let { return it }
        synchronized(lock) {
            cached?.let { return it }
            return try {
                val ownedBitmap: Bitmap? = runCatching {
                    BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher)
                }.getOrNull()
                val icon = if (ownedBitmap != null) {
                    try {
                        encodeSquarePng(ownedBitmap, TARGET_SIZE_PX)
                    } finally {
                        ownedBitmap.recycle()
                    }
                } else {
                    encodeFromDrawable(context)
                }
                if (icon == null) {
                    onDiagnostic("OEM icon PNG encoding failed validation")
                    return null
                }
                cached = icon
                icon
            } catch (error: Throwable) {
                onDiagnostic("OEM icon load failed: ${error.javaClass.simpleName}: ${error.message}")
                null
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun encodeFromDrawable(context: Context): AirPlayIcon? {
        val drawable = runCatching { context.resources.getDrawable(R.mipmap.ic_launcher) }.getOrNull() ?: return null
        if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
            return encodeSquarePng(drawable.bitmap, TARGET_SIZE_PX)
        }
        val rendered = Bitmap.createBitmap(TARGET_SIZE_PX, TARGET_SIZE_PX, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(rendered)
            drawable.setBounds(0, 0, TARGET_SIZE_PX, TARGET_SIZE_PX)
            drawable.draw(canvas)
            encodeSquarePng(rendered, TARGET_SIZE_PX)
        } finally {
            rendered.recycle()
        }
    }

    internal fun encodeSquarePng(source: Bitmap, sizePx: Int = TARGET_SIZE_PX): AirPlayIcon? {
        if (sizePx !in 1..MAX_SIZE_PX) return null
        if (source.width <= 0 || source.height <= 0) return null
        val square = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(square)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            val scale = minOf(sizePx.toFloat() / source.width, sizePx.toFloat() / source.height)
            val drawW = source.width * scale
            val drawH = source.height * scale
            val left = (sizePx - drawW) / 2f
            val top = (sizePx - drawH) / 2f
            canvas.drawBitmap(source, null, RectF(left, top, left + drawW, top + drawH), paint)

            val output = ByteArrayOutputStream()
            if (!square.compress(Bitmap.CompressFormat.PNG, 100, output)) return null
            val bytes = output.toByteArray()
            if (!hasPngHeader(bytes)) return null
            AirPlayIcon(widthPixels = sizePx, heightPixels = sizePx, data = bytes)
        } finally {
            square.recycle()
        }
    }

    internal fun hasPngHeader(bytes: ByteArray): Boolean {
        if (bytes.size < PNG_MAGIC.size) return false
        for (index in PNG_MAGIC.indices) {
            if (bytes[index] != PNG_MAGIC[index]) return false
        }
        return true
    }

    internal fun clearCacheForTest() {
        synchronized(lock) {
            cached = null
        }
    }
}
