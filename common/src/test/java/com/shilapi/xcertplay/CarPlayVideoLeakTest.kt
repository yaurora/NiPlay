package com.shilapi.xcertplay

import java.lang.ref.WeakReference
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CarPlayVideoLeakTest {

    @After
    fun tearDown() {
        CarPlayVideo.activity = null
    }

    @Test
    fun activityReferenceUsesWeakReferenceAndClearsCleanly() {
        val field = CarPlayVideo::class.java.getDeclaredField("activityRef")
        assertEqualsWeakRefField(field.type)

        val player = Robolectric.buildActivity(CarPlayVideoActivity::class.java).get()
        CarPlayVideo.activity = player
        assertSame(player, CarPlayVideo.activity)

        val ref = field.apply { isAccessible = true }.get(CarPlayVideo) as? WeakReference<*>
        assertSame(player, ref?.get())

        CarPlayVideo.activity = null
        assertNull(CarPlayVideo.activity)
        assertNull(field.get(CarPlayVideo))
    }

    private fun assertEqualsWeakRefField(type: Class<*>) {
        assertTrue("Expected WeakReference backing field, found ${type.name}", WeakReference::class.java.isAssignableFrom(type))
    }
}
