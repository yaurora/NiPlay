package com.shilapi.xcertplay.hud

import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class ClusterTurnCardViewTest {
    @Suppress("DEPRECATION")
    private class CountingResources(base: Resources) : Resources(base.assets, base.displayMetrics, base.configuration) {
        val getIdentifierCounts = HashMap<String, Int>()
        private val idToName = HashMap<Int, String>()
        private val nameToId = HashMap<String, Int>()
        private var nextId = 0x7f01_0000

        override fun getIdentifier(name: String, defType: String?, defPackage: String?): Int {
            val key = "$defType/$name"
            getIdentifierCounts[key] = (getIdentifierCounts[key] ?: 0) + 1
            return nameToId.getOrPut(key) {
                val id = nextId++
                idToName[id] = key
                id
            }
        }

        override fun getString(id: Int, vararg formatArgs: Any?): String = when (idToName[id]) {
            "string/turn_card_info_arrival" -> "${formatArgs[0]} ETA"
            "string/turn_card_info_duration_hm" -> "${formatArgs[0]}h${formatArgs[1]}m"
            "string/turn_card_info_duration_m" -> "${formatArgs[0]}m"
            "string/turn_card_info_km" -> "${formatArgs[0]} km"
            "string/turn_card_now" -> "Now"
            "string/turn_card_distance_m" -> "${formatArgs[0]} m"
            "string/turn_card_distance_km" -> "${formatArgs[0]} km"
            "string/turn_card_exit" -> "Exit ${formatArgs[0]}"
            else -> throw NotFoundException("Unknown id $id")
        }

        override fun getDrawable(id: Int): Drawable {
            idToName[id] ?: throw NotFoundException("Unknown drawable id $id")
            return ColorDrawable(0xFFFFFFFF.toInt())
        }
    }

    @Test
    fun repeatedDrawsCacheResourceIdsAndTimeFormatterAcrossFrames() {
        val app = RuntimeEnvironment.getApplication()
        val countingResources = CountingResources(app.resources)
        val wrapped = object : ContextWrapper(app) {
            override fun getResources(): Resources = countingResources
        }
        val originalLocale = Locale.getDefault()
        val originalTimeZone = TimeZone.getDefault()
        try {
            Locale.setDefault(Locale.US)
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

            val view = ClusterTurnCardView(wrapped)
            view.measure(
                View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 480, 320)

            val bitmap = Bitmap.createBitmap(480, 320, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            view.setGuidance(
                ClusterTurnGuidance(
                    icon = 3,
                    roundaboutExit = 2,
                    distanceMeters = 150,
                    road = "Main St",
                    arrivalEpochSeconds = 1_700_000_000L,
                    remainingSeconds = 900L,
                    remainingMeters = 5_400L,
                ),
            )

            repeat(5) { view.draw(canvas) }
            val firstFormat = formatField(view)
            assertEquals(1, countingResources.getIdentifierCounts["drawable/ic_turn_card_turn_right"])
            assertEquals(1, countingResources.getIdentifierCounts["string/turn_card_info_arrival"])
            assertEquals(1, countingResources.getIdentifierCounts["string/turn_card_info_duration_m"])
            assertEquals(1, countingResources.getIdentifierCounts["string/turn_card_info_km"])
            assertEquals(1, countingResources.getIdentifierCounts["string/turn_card_distance_m"])
            assertEquals(1, countingResources.getIdentifierCounts["string/turn_card_exit"])

            // Redraw again: neither cached formatter nor resource IDs should re-allocate/re-scan.
            view.draw(canvas)
            assertSame(firstFormat, formatField(view))

            // Switch timezone & redraw: cached formatter refreshes to reflect the new timezone.
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            view.draw(canvas)
            val tzUpdatedFormat = formatField(view)
            assertNotSame(firstFormat, tzUpdatedFormat)
            assertNotEquals("UTC", tzUpdatedFormat?.let { it::class.java.getMethod("getTimeZone").invoke(it).let { tz -> (tz as TimeZone).id } })
        } finally {
            Locale.setDefault(originalLocale)
            TimeZone.setDefault(originalTimeZone)
        }
    }

    private fun formatField(view: ClusterTurnCardView): Any? {
        val field = ClusterTurnCardView::class.java.getDeclaredField("cachedTimeFormat")
        field.isAccessible = true
        return field.get(view)
    }
}
