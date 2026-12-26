package com.shilapi.xcertplay.transport

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class UsbCompletionReaperTest {
    private val completions = LinkedBlockingQueue<String>()
    private val reaps = AtomicInteger()
    private val reaper = UsbCompletionReaper("test-reaper") {
        reaps.incrementAndGet()
        completions.take().takeUnless { it == FAILED }
    }

    @Test fun timesOutWhileTheQueuedRequestIsPendingAndKeepsItForTheNextWait() {
        reaper.queued()
        assertThrows(TimeoutException::class.java) { reaper.await(30) }
        completions.put("read")
        assertEquals("read", reaper.await(1_000))
        reaper.close()
    }

    @Test fun completionsAreReturnedInOrder() {
        reaper.queued()
        reaper.queued()
        completions.put("first")
        completions.put("second")
        assertEquals("first", reaper.await(1_000))
        assertEquals("second", reaper.await(1_000))
        reaper.close()
    }

    @Test fun doesNotBlockInTheReapCallWithNothingInFlight() {
        reaper.queued()
        completions.put("read")
        assertEquals("read", reaper.await(1_000))
        TimeUnit.MILLISECONDS.sleep(50)
        assertEquals(1, reaps.get())
        reaper.close()
    }

    @Test fun aFailedConnectionEndsEveryLaterWait() {
        reaper.queued()
        completions.put(FAILED)
        assertNull(reaper.await(1_000))
        assertNull(reaper.await(1_000))
        reaper.close()
    }

    @Test fun closeWakesWaitingAwaitImmediatelyAndJoinsReaperThread() {
        val waiter = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val started = System.nanoTime()
            val future = waiter.submit<String?> { reaper.await(5_000) }
            TimeUnit.MILLISECONDS.sleep(30)
            reaper.close()
            assertNull(future.get(1_000, TimeUnit.MILLISECONDS))
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            org.junit.Assert.assertTrue("Expected fast wake on close, took ${elapsedMs}ms", elapsedMs < 1_000)
        } finally {
            waiter.shutdownNow()
        }
    }

    private companion object { const val FAILED = "failed" }
}
