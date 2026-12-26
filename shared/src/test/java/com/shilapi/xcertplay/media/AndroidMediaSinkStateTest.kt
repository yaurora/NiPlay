package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import org.junit.Assert.*
import org.junit.Test

class AndroidMediaSinkStateTest {
    @Test fun recreatingTheScreenRestoresItsActiveVideoState() {
        val sink = AndroidMediaSink()
        sink.onScreenStreamActive(110, true)
        sink.onScreenStreamActive(111, true)
        sink.onScreenStreamActive(111, false)
        val events = mutableListOf<Pair<Int, Boolean>>()
        sink.setScreenStreamActiveChangedListener { type, active -> events.add(type to active) }
        assertEquals(listOf(110 to true), events)
        sink.close()
        assertEquals(listOf(110 to true, 110 to false), events)
        val afterClose = mutableListOf<Pair<Int, Boolean>>()
        sink.setScreenStreamActiveChangedListener { type, active -> afterClose.add(type to active) }
        assertTrue(afterClose.isEmpty())
    }

    @Test fun configuredNavigationStreamTypeReachesTheLegacyTrackSelection() {
        val sink = AndroidMediaSink(navigationStreamType = 7)
        try {
            val format = AudioFormat(AudioCodecKind.LPCM, 48_000, 2, 96, "default")
            val create = AndroidMediaSink::class.java.getDeclaredMethod("audioRenderer",
                AudioStreamId::class.java, AudioFormat::class.java).apply { isAccessible = true }
            val renderer = create.invoke(sink, AudioStreamId(96, "default"), format)
            val selection = renderer.javaClass.getDeclaredMethod("mappedSelection").apply { isAccessible = true }
                .invoke(renderer) as AudioChannelSelection
            assertEquals(7, selection.streamType)
        } finally {
            sink.close()
        }
    }
}
