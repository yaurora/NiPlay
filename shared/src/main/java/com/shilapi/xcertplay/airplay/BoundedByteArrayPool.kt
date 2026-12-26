package com.shilapi.xcertplay.airplay

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Reference-counted slice over a (possibly pooled) [ByteArray].
 *
 * Valid payload bytes occupy `[0, length)`; `bytes.size` may exceed [length] when backed by a
 * bucketed pool. Producers own the initial reference (`refCount = 1`) and release it once delivery
 * returns; any consumer that retains the buffer asynchronously must call [retain] before returning
 * and [release] exactly once when finished.
 */
class PooledByteBuffer internal constructor(
    val bytes: ByteArray,
    val length: Int,
    private val pool: BoundedByteArrayPool?,
) {
    private val refCount = AtomicInteger(1)

    /** Adds one consumer reference; returns false if the buffer has already been recycled. */
    fun retain(): Boolean {
        while (true) {
            val current = refCount.get()
            if (current <= 0) return false
            if (refCount.compareAndSet(current, current + 1)) return true
        }
    }

    /** Drops one reference; returns [bytes] to [pool] once when the last reference is released. */
    fun release() {
        while (true) {
            val current = refCount.get()
            if (current <= 0) return
            if (refCount.compareAndSet(current, current - 1)) {
                if (current == 1) {
                    pool?.recycle(bytes)
                }
                return
            }
        }
    }

    /** Exact-sized detached copy for legacy listeners/callers that retain a plain [ByteArray]. */
    fun copyBytes(): ByteArray = if (length == 0) EMPTY_BYTES else bytes.copyOf(length)

    private companion object {
        val EMPTY_BYTES = ByteArray(0)
    }
}

/**
 * Thread-safe, strictly bounded bucketed [ByteArray] pool for media hot paths.
 *
 * Requests larger than the largest bucket bypass the pool cleanly so oversized keyframes never
 * inflate retained memory. Excess returned buffers past [maxBuffersPerBucket] or [maxPooledBytes]
 * are dropped for GC.
 */
class BoundedByteArrayPool(
    bucketSizes: IntArray,
    private val maxBuffersPerBucket: Int,
    private val maxPooledBytes: Int,
) {
    private val sizes: IntArray = bucketSizes.copyOf()
    private val buckets: Array<ArrayDeque<ByteArray>>
    private val lock = Any()
    private var currentPooledBytes = 0
    private val activeLeasesCounter = AtomicInteger(0)
    private val allocatedCounter = AtomicLong(0)
    private val reusedCounter = AtomicLong(0)
    private val oversizedCounter = AtomicLong(0)

    init {
        require(sizes.isNotEmpty()) { "bucketSizes must not be empty" }
        require(maxBuffersPerBucket >= 0) { "maxBuffersPerBucket must be non-negative" }
        require(maxPooledBytes >= 0) { "maxPooledBytes must be non-negative" }
        for (i in sizes.indices) {
            require(sizes[i] > 0) { "bucket size must be positive" }
            if (i > 0) {
                require(sizes[i] > sizes[i - 1]) { "bucketSizes must be strictly ascending" }
            }
        }
        buckets = Array(sizes.size) { ArrayDeque<ByteArray>(minOf(maxBuffersPerBucket, 16)) }
    }

    val pooledBytes: Int
        get() = synchronized(lock) { currentPooledBytes }

    val activeLeases: Int
        get() = activeLeasesCounter.get()

    val allocatedCount: Long
        get() = allocatedCounter.get()

    val reusedCount: Long
        get() = reusedCounter.get()

    val oversizedBypassCount: Long
        get() = oversizedCounter.get()

    fun acquire(requiredLength: Int): PooledByteBuffer {
        require(requiredLength >= 0) { "requiredLength must be non-negative: $requiredLength" }
        if (requiredLength == 0) {
            return PooledByteBuffer(EMPTY_BYTES, 0, null)
        }
        val bucketIndex = findBucketIndex(requiredLength)
        if (bucketIndex < 0) {
            oversizedCounter.incrementAndGet()
            return PooledByteBuffer(ByteArray(requiredLength), requiredLength, null)
        }
        val recycled: ByteArray? = synchronized(lock) {
            val deque = buckets[bucketIndex]
            if (deque.isEmpty()) {
                null
            } else {
                val array = deque.removeFirst()
                currentPooledBytes -= array.size
                array
            }
        }
        val bytes = if (recycled != null) {
            reusedCounter.incrementAndGet()
            recycled
        } else {
            allocatedCounter.incrementAndGet()
            ByteArray(sizes[bucketIndex])
        }
        activeLeasesCounter.incrementAndGet()
        return PooledByteBuffer(bytes, requiredLength, this)
    }

    internal fun recycle(bytes: ByteArray) {
        activeLeasesCounter.decrementAndGet()
        val bucketIndex = findExactBucketIndex(bytes.size)
        if (bucketIndex < 0) return
        synchronized(lock) {
            val deque = buckets[bucketIndex]
            if (deque.size < maxBuffersPerBucket && currentPooledBytes + bytes.size <= maxPooledBytes) {
                // LIFO keeps hot arrays warm in CPU caches on ARMv7 head units.
                deque.addFirst(bytes)
                currentPooledBytes += bytes.size
            }
        }
    }

    private fun findBucketIndex(requiredLength: Int): Int {
        for (i in sizes.indices) {
            if (sizes[i] >= requiredLength) return i
        }
        return -1
    }

    private fun findExactBucketIndex(length: Int): Int {
        for (i in sizes.indices) {
            if (sizes[i] == length) return i
        }
        return -1
    }

    companion object {
        private val EMPTY_BYTES = ByteArray(0)

        /** Video frames up to 512 KB; oversized keyframes bypass the pool cleanly. */
        fun forVideo(): BoundedByteArrayPool = BoundedByteArrayPool(
            bucketSizes = intArrayOf(
                16 * 1024,
                32 * 1024,
                64 * 1024,
                128 * 1024,
                256 * 1024,
                512 * 1024,
            ),
            maxBuffersPerBucket = 8,
            maxPooledBytes = 2 * 1024 * 1024,
        )

        /** Audio RTP packets up to 8 KB (UDP datagrams cap at 4 KB). */
        fun forAudio(): BoundedByteArrayPool = BoundedByteArrayPool(
            bucketSizes = intArrayOf(
                512,
                1024,
                2048,
                4096,
                8192,
            ),
            maxBuffersPerBucket = 64,
            maxPooledBytes = 512 * 1024,
        )
    }
}
