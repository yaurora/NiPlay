package com.shilapi.xcertplay.media

import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidMediaSinkDiagnosticBindingTest {
    @Test
    fun replacementRebindsOnlyTheCurrentDecoder() {
        val sink = AndroidMediaSink()
        val events = mutableListOf<String>()
        try {
            sink.setVideoDiagnosticHandler(110) { events += "first:$it" }
            val decoder = newDecoder(sink)
            currentDecoders(sink)[110] = decoder

            sink.setVideoDiagnosticHandler(110) { events += "second:$it" }
            report(decoder, "first frame rendered")

            currentDecoders(sink).remove(110) // Retired decoders are no longer rebound.
            sink.setVideoDiagnosticHandler(110) { events += "third:$it" }
            report(decoder, "late frame")

            assertEquals(listOf("second:first frame rendered", "second:late frame"), events)
        } finally {
            sink.close()
        }
    }

    @Test
    fun replacementRebindsOnlyActiveMirrorDecoders() {
        val sink = AndroidMediaSink()
        val events = mutableListOf<String>()
        try {
            val mirror = newDecoder(sink)
            mirrorDecoders(sink)[110 to "mirror"] = mirror
            sink.setVideoDiagnosticHandler(110) { events += "current:$it" }
            report(mirror, "frame")

            mirrorDecoders(sink).clear()
            sink.setVideoDiagnosticHandler(110) { events += "replacement:$it" }
            report(mirror, "late frame")

            assertEquals(listOf("current:frame", "current:late frame"), events)
        } finally {
            sink.close()
        }
    }

    private fun newDecoder(sink: AndroidMediaSink): Any {
        val method = AndroidMediaSink::class.java.declaredMethods.single {
            it.name == "newVideoDecoder" && it.parameterTypes.size == 4
        }.apply { isAccessible = true }
        return method.invoke(sink, 110, null, null, false)
    }

    @Suppress("UNCHECKED_CAST")
    private fun currentDecoders(sink: AndroidMediaSink): MutableMap<Int, Any> =
        AndroidMediaSink::class.java.getDeclaredField("videoDecoders").apply { isAccessible = true }
            .get(sink) as MutableMap<Int, Any>

    @Suppress("UNCHECKED_CAST")
    private fun mirrorDecoders(sink: AndroidMediaSink): MutableMap<Pair<Int, String>, Any> =
        AndroidMediaSink::class.java.getDeclaredField("mirrorDecoders").apply { isAccessible = true }
            .get(sink) as MutableMap<Pair<Int, String>, Any>

    @Suppress("UNCHECKED_CAST")
    private fun report(decoder: Any, message: String) {
        val handler = decoder.javaClass.getDeclaredField("report").apply { isAccessible = true }
            .get(decoder) as (String) -> Unit
        handler(message)
    }
}
