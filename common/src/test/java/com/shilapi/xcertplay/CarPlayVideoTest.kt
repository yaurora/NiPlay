package com.shilapi.xcertplay

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayVideoListener
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayVideoTest {

    private var first: CarPlayController? = null
    private var second: CarPlayController? = null

    @After
    fun tearDown() {
        CarPlayVideo.detach(first)
        CarPlayVideo.detach(second)
        CarPlayVideo.activity = null
    }

    @Test
    fun attachReplacesPreviousListenerAndIgnoresStaleControllerCallbacks() {
        val c1 = fakeController()
        val c2 = fakeController()
        first = c1.controller
        second = c2.controller

        val app = RuntimeEnvironment.getApplication()
        CarPlayVideo.attach(app, c1.controller)
        val firstListener = c1.listener.get()!!
        CarPlayVideo.attach(app, c2.controller)

        assertNull("Old controller listener should be cleared on re-attach", c1.listener.get())
        // Even if the old listener was captured before detach, its callbacks must be ignored.
        firstListener.onVideoMessage(
            42L,
            mapOf(
                "type" to "insertPlayQueueItem",
                "item" to mapOf("url" to "https://example.com/old.mp4", "uuid" to "old"),
            ),
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(CarPlayVideo.url)
    }

    @Test
    fun detachIgnoresWrongControllerAndCancelsPendingUrls() {
        val c1 = fakeController()
        val c2 = fakeController()
        first = c1.controller
        second = c2.controller

        val app = RuntimeEnvironment.getApplication()
        CarPlayVideo.attach(app, c1.controller)

        val pendingField = CarPlayVideo::class.java.getDeclaredField("pendingUrls").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val pending = pendingField.get(CarPlayVideo) as ConcurrentHashMap<Long, CompletableFuture<Map<*, *>>>
        val future = CompletableFuture<Map<*, *>>()
        pending[99L] = future

        // Mismatched controller must not detach c1.
        CarPlayVideo.detach(c2.controller)
        assertEquals(false, future.isCancelled)

        CarPlayVideo.detach(c1.controller)
        assertNull(c1.listener.get())
        assertTrue(future.isCancelled)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun showSwallowsStartActivityFailure() {
        val c1 = fakeController()
        first = c1.controller
        val throwingContext = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun startActivity(intent: Intent?) {
                throw IllegalStateException("background launch denied")
            }
        }
        CarPlayVideo.attach(throwingContext, c1.controller)
        val urlField = CarPlayVideo::class.java.getDeclaredField("url").apply { isAccessible = true }
        urlField.set(CarPlayVideo, "https://example.com/video.mp4")

        val allowed = com.shilapi.xcertplay.airplay.VideoInCar.allowed
        com.shilapi.xcertplay.airplay.VideoInCar.allowed = true
        try {
            val show = CarPlayVideo::class.java.getDeclaredMethod("show").apply { isAccessible = true }
            show.invoke(CarPlayVideo)
        } finally {
            com.shilapi.xcertplay.airplay.VideoInCar.allowed = allowed
            urlField.set(CarPlayVideo, null)
        }
    }

    private data class FakeController(
        val controller: CarPlayController,
        val listener: AtomicReference<CarPlayVideoListener?>,
    )

    private fun fakeController(): FakeController {
        val ref = AtomicReference<CarPlayVideoListener?>()
        val mock = mock(CarPlayController::class.java)
        `when`(mock.videoListener).thenAnswer { ref.get() }
        doAnswer { invocation ->
            ref.set(invocation.getArgument(0))
            null
        }.`when`(mock).videoListener = org.mockito.ArgumentMatchers.any()
        return FakeController(mock, ref)
    }
}
