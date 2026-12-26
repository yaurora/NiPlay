package com.shilapi.xcertplay.airplay

import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundedByteArrayPoolTest {

    @Test
    fun acquireAndReleaseReusesExactBucketArrayAndTracksStats() {
        val pool = BoundedByteArrayPool(
            bucketSizes = intArrayOf(1024, 4096),
            maxBuffersPerBucket = 4,
            maxPooledBytes = 16 * 1024,
        )

        val first = pool.acquire(600)
        assertEquals(600, first.length)
        assertEquals(1024, first.bytes.size)
        assertEquals(1, pool.activeLeases)
        assertEquals(0, pool.pooledBytes)

        val firstArray = first.bytes
        first.release()

        assertEquals(0, pool.activeLeases)
        assertEquals(1024, pool.pooledBytes)

        val second = pool.acquire(900)
        assertSame("same bucket must reuse recycled array", firstArray, second.bytes)
        assertEquals(900, second.length)
        assertEquals(1, pool.activeLeases)
        assertEquals(0, pool.pooledBytes)
        second.release()

        assertEquals(0, pool.activeLeases)
        assertEquals(1024, pool.pooledBytes)
        assertEquals(1L, pool.allocatedCount)
        assertEquals(1L, pool.reusedCount)
    }

    @Test
    fun oversizedAndZeroLengthRequestsBypassPoolWithoutInflatingMemory() {
        val pool = BoundedByteArrayPool(
            bucketSizes = intArrayOf(512, 1024),
            maxBuffersPerBucket = 4,
            maxPooledBytes = 4096,
        )

        val empty = pool.acquire(0)
        assertEquals(0, empty.length)
        assertEquals(0, empty.bytes.size)
        empty.release()
        assertEquals(0, pool.pooledBytes)
        assertEquals(0, pool.activeLeases)

        val oversized = pool.acquire(2500)
        assertEquals(2500, oversized.length)
        assertEquals(2500, oversized.bytes.size)
        assertEquals(0, pool.activeLeases)
        oversized.release()

        assertEquals(0, pool.pooledBytes)
        assertEquals(1L, pool.oversizedBypassCount)

        val secondOversized = pool.acquire(2500)
        assertNotSame(oversized.bytes, secondOversized.bytes)
        secondOversized.release()
        assertEquals(0, pool.pooledBytes)
    }

    @Test
    fun poolEnforcesPerBucketAndTotalPooledByteCaps() {
        val pool = BoundedByteArrayPool(
            bucketSizes = intArrayOf(1024, 2048),
            maxBuffersPerBucket = 2,
            maxPooledBytes = 3072,
        )

        val smalls = List(4) { pool.acquire(500) }
        smalls.forEach { it.release() }
        // Per-bucket cap is 2 -> at most 2 * 1024 = 2048 pooled bytes.
        assertEquals(2048, pool.pooledBytes)

        val larges = List(2) { pool.acquire(1500) }
        larges.forEach { it.release() }
        // Total cap is 3072 -> adding a 2048 buffer would hit 4096 > 3072, so dropped.
        assertTrue("pooledBytes must never exceed cap", pool.pooledBytes <= 3072)
        assertEquals(2048, pool.pooledBytes)
        assertEquals(0, pool.activeLeases)
    }

    @Test
    fun retainAndReleaseKeepBufferAliveUntilEveryOwnerReleasesAndGuardDoubleRelease() {
        val pool = BoundedByteArrayPool(
            bucketSizes = intArrayOf(1024),
            maxBuffersPerBucket = 4,
            maxPooledBytes = 4096,
        )

        val buffer = pool.acquire(128)
        assertTrue(buffer.retain())
        assertTrue(buffer.retain())

        buffer.release()
        assertEquals(0, pool.pooledBytes)
        assertEquals(1, pool.activeLeases)

        buffer.release()
        assertEquals(0, pool.pooledBytes)
        assertEquals(1, pool.activeLeases)

        // Final release recycles the buffer once.
        buffer.release()
        assertEquals(1024, pool.pooledBytes)
        assertEquals(0, pool.activeLeases)

        // Extra releases are idempotent no-ops and cannot duplicate the array in the pool.
        buffer.release()
        buffer.release()
        assertEquals(1024, pool.pooledBytes)
        assertEquals(0, pool.activeLeases)

        // Cannot resurrect after final release.
        assertFalse(buffer.retain())
    }

    @Test
    fun concurrentBorrowRetainAndReleaseHasNoDataRacesOrLeaks() {
        val pool = BoundedByteArrayPool(
            bucketSizes = intArrayOf(512, 1024, 4096),
            maxBuffersPerBucket = 8,
            maxPooledBytes = 32 * 1024,
        )
        val threads = 8
        val iterationsPerThread = 1_500
        val executor = Executors.newFixedThreadPool(threads)
        val startGate = CountDownLatch(1)
        val corruptions = AtomicInteger(0)
        try {
            val futures = (0 until threads).map { workerId ->
                executor.submit(Callable {
                    startGate.await(5, TimeUnit.SECONDS)
                    val tag = (workerId + 1).toByte()
                    for (iter in 0 until iterationsPerThread) {
                        val size = when (iter % 4) {
                            0 -> 200
                            1 -> 800
                            2 -> 2500
                            else -> 5000 // oversized bypass
                        }
                        val buf = pool.acquire(size)
                        try {
                            buf.bytes[0] = tag
                            buf.bytes[size - 1] = (iter and 0x7f).toByte()
                            val extraConsumer = buf.retain()
                            if (extraConsumer) {
                                // Release producer ref while extra consumer still holds ownership.
                                buf.release()
                                if (buf.bytes[0] != tag || buf.bytes[size - 1] != (iter and 0x7f).toByte()) {
                                    corruptions.incrementAndGet()
                                }
                                buf.release()
                            } else {
                                corruptions.incrementAndGet()
                            }
                        } catch (_: Throwable) {
                            corruptions.incrementAndGet()
                            buf.release()
                        }
                    }
                })
            }
            startGate.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
            assertEquals("no buffer may be overwritten while still owned", 0, corruptions.get())
            assertEquals("all pooled leases must be returned", 0, pool.activeLeases)
            assertTrue("pooledBytes=${pool.pooledBytes} must stay within cap", pool.pooledBytes <= 32 * 1024)
            assertTrue("expected buffer reuse under concurrency", pool.reusedCount > 0L)
        } finally {
            executor.shutdownNow()
        }
    }
}
