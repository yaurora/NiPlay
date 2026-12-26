package com.shilapi.xcertplay.media

import android.view.Surface
import com.shilapi.xcertplay.airplay.PooledByteBuffer
import com.shilapi.xcertplay.airplay.VideoCodec
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal sealed interface VideoJob {
    /** SETUP-time hint to resolve and instantiate an unconfigured MediaCodec when a surface is attached. */
    data class Prewarm(val codec: VideoCodec) : VideoJob
    data class Config(val codec: VideoCodec, val codecData: ByteArray) : VideoJob
    data class Frame(
        val nalus: ByteArray,
        val receivedNs: Long = System.nanoTime(),
        /** The iPhone's frame time and when the frame arrived (System.nanoTime), 0 when unknown. */
        val senderNanos: Long = 0L,
        val arrivalNanos: Long = 0L,
        val length: Int = nalus.size,
        private val pooledBuffer: PooledByteBuffer? = null,
    ) : VideoJob {
        private val released = AtomicBoolean(false)

        init {
            require(length in 0..nalus.size) { "frame slice length $length out of bounds 0..${nalus.size}" }
        }

        fun release() {
            if (released.compareAndSet(false, true)) {
                pooledBuffer?.release()
            }
        }
    }
    data class SurfaceChanged(val surface: Surface?) : VideoJob
    /** Stop rendering to a surface that is going away; completes [request] once the codec has let go. */
    data class DetachSurface(val request: SurfaceDetachRequest) : VideoJob
    /** Ask the iPhone for a keyframe, so a surface that just came back gets a picture without waiting for motion. */
    data object RefreshPicture : VideoJob
    data object Resync : VideoJob
}

/** Do not resume dependent pictures after losing a reference frame. */
internal class VideoReferenceChain {
    var needsKeyFrame = true
        private set
    fun reset() { needsKeyFrame = true }
    fun accepts(bytes: ByteArray, codec: VideoCodec, length: Int = bytes.size): Boolean =
        !needsKeyFrame || MediaCodecSupport.isRandomAccess(bytes, codec, length)
    fun onQueued() { needsKeyFrame = false }
}

/** Limit latency and memory without ever dropping a reference frame silently. */
internal class VideoDecodeQueue(
    // Recovery observes sustained backlog; short delayed bursts keep their reference chain.
    private val maxFrames: Int = 60,
    private val maxBytes: Int = 8 * 1024 * 1024,
) {
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val jobs = ArrayDeque<VideoJob>()
    private var queuedFrameCount = 0
    private var queuedFrameBytes = 0L
    private var closed = false

    data class Backlog(val pendingFrames: Int, val newestPendingReceivedNs: Long?)

    /** Called by the sole consumer after taking its current frame. Control jobs end this chain. */
    fun backlogAfterCurrent(): Backlog = lock.withLock {
        var frames = 0
        var newest: Long? = null
        for (job in jobs) {
            if (job !is VideoJob.Frame) break
            frames++
            newest = newest?.let { maxOf(it, job.receivedNs) } ?: job.receivedNs
        }
        Backlog(frames, newest)
    }

    fun offer(job: VideoJob) {
        var evicted: ArrayList<VideoJob.Frame>? = null
        var rejectedDetach: VideoJob.DetachSurface? = null
        var releaseSubmitted = false
        lock.withLock {
            if (closed) {
                if (job is VideoJob.Frame) releaseSubmitted = true
                if (job is VideoJob.DetachSurface) rejectedDetach = job
                return@withLock
            }
            if (job is VideoJob.Frame) {
                if (queuedFrameCount >= maxFrames || queuedFrameBytes + job.length > maxBytes) {
                    evicted = discardFramesLocked()
                    jobs.addLast(VideoJob.Resync)
                }
                // A single oversized frame is also a lost reference chain.
                if (job.length > maxBytes) {
                    releaseSubmitted = true
                    notEmpty.signal()
                    return@withLock
                }
                queuedFrameCount++
                queuedFrameBytes += job.length
            }
            jobs.addLast(job)
            notEmpty.signal()
        }
        releaseAll(evicted)
        if (releaseSubmitted && job is VideoJob.Frame) job.release()
        rejectedDetach?.request?.complete(DetachOutcome.RELEASED)
    }

    /** Drop only the invalidated chain; the next config/surface owns later frames. */
    fun discardCurrentChain() {
        var evicted: ArrayList<VideoJob.Frame>? = null
        lock.withLock {
            val iterator = jobs.iterator()
            while (iterator.hasNext()) {
                when (val job = iterator.next()) {
                    is VideoJob.Frame -> {
                        queuedFrameCount--
                        queuedFrameBytes -= job.length
                        iterator.remove()
                        (evicted ?: ArrayList<VideoJob.Frame>().also { evicted = it }).add(job)
                    }
                    VideoJob.Resync -> iterator.remove()
                    else -> break
                }
            }
        }
        releaseAll(evicted)
    }

    fun discardFrames() {
        val evicted = lock.withLock {
            discardFramesLocked()
        }
        releaseAll(evicted)
    }

    private fun discardFramesLocked(): ArrayList<VideoJob.Frame>? {
        var evicted: ArrayList<VideoJob.Frame>? = null
        val iterator = jobs.iterator()
        while (iterator.hasNext()) {
            when (val job = iterator.next()) {
                is VideoJob.Frame -> {
                    queuedFrameCount--
                    queuedFrameBytes -= job.length
                    iterator.remove()
                    (evicted ?: ArrayList<VideoJob.Frame>().also { evicted = it }).add(job)
                }
                VideoJob.Resync -> iterator.remove()
                else -> Unit
            }
        }
        return evicted
    }

    private fun releaseAll(frames: ArrayList<VideoJob.Frame>?) {
        if (frames == null) return
        for (i in 0 until frames.size) {
            frames[i].release()
        }
    }

    @Throws(InterruptedException::class)
    fun poll(timeoutMillis: Long): VideoJob? {
        var remainingNs = TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(0L))
        lock.lockInterruptibly()
        try {
            while (jobs.isEmpty()) {
                if (remainingNs <= 0L) return null
                remainingNs = notEmpty.awaitNanos(remainingNs)
            }
            val job = jobs.removeFirst()
            if (job is VideoJob.Frame) {
                queuedFrameCount--
                queuedFrameBytes -= job.length
            }
            return job
        } finally {
            lock.unlock()
        }
    }

    /** Removes and returns every queued job, for a worker that is shutting down. */
    fun drain(): List<VideoJob> = lock.withLock {
        ArrayList<VideoJob>(jobs.size).apply {
            addAll(jobs)
            jobs.clear()
            queuedFrameCount = 0
            queuedFrameBytes = 0L
        }
    }

    /** Permanently closes the queue and drains every remaining job so late offers cannot strand pooled buffers. */
    fun closeAndDrain(): List<VideoJob> = lock.withLock {
        closed = true
        ArrayList<VideoJob>(jobs.size).apply {
            addAll(jobs)
            jobs.clear()
            queuedFrameCount = 0
            queuedFrameBytes = 0L
        }
    }

    internal fun pendingFrameCountForTest(): Int = lock.withLock { queuedFrameCount }

    internal fun pendingFrameBytesForTest(): Long = lock.withLock { queuedFrameBytes }
}

/** Drain output while waiting for input: full output buffers can otherwise starve input forever. Video and audio decoders share it. */
internal object DecoderInputPump {
    fun acquire(
        running: () -> Boolean,
        drain: () -> Unit,
        dequeue: () -> Int,
        nanoTime: () -> Long = System::nanoTime,
        timeoutNs: Long = TimeUnit.MILLISECONDS.toNanos(500),
    ): Int {
        val start = nanoTime()
        while (running()) {
            drain()
            val index = dequeue()
            if (index >= 0) return index
            if (nanoTime() - start >= timeoutNs) break
        }
        return -1
    }
}
