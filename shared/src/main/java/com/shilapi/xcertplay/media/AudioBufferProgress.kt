package com.shilapi.xcertplay.media

/** Tracks the unsigned AudioTrack head across wrap without flushing already queued sound. */
internal class AudioBufferProgress(private val frameBytes: Int) {
    private var writtenBytes = 0L
    private var playedFrames = 0L
    private var lastHead = 0L

    fun written(bytes: Int) { writtenBytes += bytes }

    fun queuedBytes(rawHead: Int): Long {
        val head = rawHead.toLong() and 0xffff_ffffL
        val delta = (head - lastHead) and 0xffff_ffffL
        // A small backward step or reset to 0 produces a delta > 2^31; re-anchor without adding ~4.29B frames.
        // Still allow a single large forward jump when enough unplayed frames were actually written.
        val maxPossibleDelta = if (frameBytes > 0) ((writtenBytes / frameBytes) - playedFrames).coerceAtLeast(0L) else 0L
        if (delta <= 0x8000_0000L || delta <= maxPossibleDelta) {
            playedFrames += delta
        }
        lastHead = head
        return (writtenBytes - playedFrames * frameBytes).coerceAtLeast(0)
    }

    fun shouldRebuffer(isMedia: Boolean, playing: Boolean, underrunSinceStart: Boolean,
        compressedQueueEmpty: Boolean, rawHead: Int, floorBytes: Long): Boolean =
        isMedia && playing && underrunSinceStart && compressedQueueEmpty &&
            queuedBytes(rawHead) <= floorBytes
}
