package com.shilapi.niplay.ntda3

/**
 * Counts main-screen stream arrivals per second for the diagnostics channel, so one
 * on-car look answers "advertised 60 but only 30 arriving": the rate here is what the
 * iPhone SENT (pre-decode); the decoder can still fall behind separately.
 */
internal class FrameRateCounter(
    private val windowMillis: Long = DEFAULT_WINDOW_MILLIS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val arrivals = ArrayDeque<Long>()

    @Synchronized
    fun onFrame(atMillis: Long = nowMillis()) {
        arrivals.addLast(atMillis)
        val cutoff = atMillis - windowMillis
        while (arrivals.isNotEmpty() && arrivals.first() < cutoff) arrivals.removeFirst()
    }

    /** One diagnostics line, or null while there is not even a full second of data. */
    @Synchronized
    fun reportLine(label: String): String? {
        if (arrivals.size < 2) return null
        val now = nowMillis()
        val cutoff = now - windowMillis
        while (arrivals.isNotEmpty() && arrivals.first() < cutoff) arrivals.removeFirst()
        if (arrivals.size < 2) return null
        val frames = arrivals.size
        val spanMillis = arrivals.last() - arrivals.first()
        if (spanMillis <= 0) return null
        var maxGap = 0L
        var previous = arrivals.first()
        for (at in arrivals) {
            maxGap = maxOf(maxGap, at - previous)
            previous = at
        }
        val rate = frames * 1000.0 / spanMillis
        return "$label: %.1f fps over %.1f s (%d frames, max gap %d ms)"
            .format(rate, spanMillis / 1000.0, frames, maxGap)
    }

    @Synchronized
    fun reset() = arrivals.clear()

    private companion object {
        const val DEFAULT_WINDOW_MILLIS = 5_000L
    }
}

/**
 * Delegating MediaSink that counts main-screen video arrivals into [FrameRateCounter].
 * Both onVideoFrame overloads count: the engine invokes exactly one per frame per
 * stream, so a doubled rate would itself be diagnostic.
 */
internal class FrameCountingMediaSink(
    private val sink: com.shilapi.xcertplay.airplay.MediaSink,
    private val counter: FrameRateCounter,
    private val mainStreamType: Int,
) : com.shilapi.xcertplay.airplay.MediaSink by sink {
    override fun onVideoFrame(type: Int, naluBytes: ByteArray) {
        if (type == mainStreamType) counter.onFrame()
        sink.onVideoFrame(type, naluBytes)
    }

    override fun onVideoFrame(type: Int, naluBytes: ByteArray, senderNanos: Long, arrivalNanos: Long) {
        if (type == mainStreamType) counter.onFrame()
        sink.onVideoFrame(type, naluBytes, senderNanos, arrivalNanos)
    }

    override fun onVideoFrame(
        type: Int,
        frame: com.shilapi.xcertplay.airplay.PooledByteBuffer,
        senderNanos: Long,
        arrivalNanos: Long,
    ) {
        if (type == mainStreamType) counter.onFrame()
        sink.onVideoFrame(type, frame, senderNanos, arrivalNanos)
    }
}
