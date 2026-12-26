package com.shilapi.niplay.ntda3

import com.shilapi.xcertplay.airplay.BoundedByteArrayPool
import com.shilapi.xcertplay.airplay.MediaSink
import com.shilapi.xcertplay.airplay.PooledByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameRateCounterTest {

    @Test
    fun reportsAverageRateAndMaxGap() {
        var now = 0L
        val counter = FrameRateCounter(windowMillis = 5_000) { now }
        // 99 frames every 20 ms, then one 120 ms hiccup: 100 frames over 2080 ms.
        for (index in 0 until 99) counter.onFrame(now + index * 20)
        now = 98 * 20 + 120
        counter.onFrame(now)

        val line = counter.reportLine("Main video arrivals")!!

        assertTrue(line.startsWith("Main video arrivals: 48.1 fps"))
        assertTrue(line.contains("100 frames, max gap 120 ms"))
    }

    @Test
    fun returnsNullBeforeTwoFramesAndAfterReset() {
        var now = 1_000L
        val counter = FrameRateCounter { now }
        assertNull(counter.reportLine("x"))
        counter.onFrame()
        assertNull(counter.reportLine("x"))
        now = 1_100L
        counter.onFrame()
        assertTrue(counter.reportLine("x") != null)
        counter.reset()
        assertNull(counter.reportLine("x"))
    }

    @Test
    fun windowTrimsOldFrames() {
        var now = 0L
        val counter = FrameRateCounter(windowMillis = 1_000) { now }
        repeat(60) { counter.onFrame(it * 10L) } // stale first second
        now = 60_000
        counter.onFrame(now)
        now = 60_020
        counter.onFrame(now)
        // Only the two fresh arrivals remain inside the window.
        val line = counter.reportLine("x")!!
        assertTrue(line.contains("2 frames"))
    }

    @Test
    fun frameCountingMediaSinkCountsAndForwardsPooledFramesZeroCopy() {
        var now = 1_000L
        val counter = FrameRateCounter(windowMillis = 5_000) { now }
        val pool = BoundedByteArrayPool(intArrayOf(1024), maxBuffersPerBucket = 4, maxPooledBytes = 4096)
        val forwarded = mutableListOf<PooledByteBuffer>()
        val delegate = object : MediaSink {
            override fun onVideoFrame(type: Int, frame: PooledByteBuffer, senderNanos: Long, arrivalNanos: Long) {
                forwarded += frame
            }
        }
        val sink = FrameCountingMediaSink(delegate, counter, mainStreamType = 110)

        val f1 = pool.acquire(16)
        val f2 = pool.acquire(16)
        val alt = pool.acquire(16)
        try {
            sink.onVideoFrame(110, f1, 10L, 20L)
            now = 1_050L
            sink.onVideoFrame(111, alt, 15L, 25L) // alt stream must not count
            sink.onVideoFrame(110, f2, 30L, 40L)

            assertEquals(3, forwarded.size)
            assertSame(f1, forwarded[0])
            assertSame(alt, forwarded[1])
            assertSame(f2, forwarded[2])
            val line = counter.reportLine("Main")!!
            assertTrue("expected 2 main frames, got: $line", line.contains("2 frames"))
        } finally {
            f1.release()
            f2.release()
            alt.release()
        }
        assertEquals(0, pool.activeLeases)
    }
}
