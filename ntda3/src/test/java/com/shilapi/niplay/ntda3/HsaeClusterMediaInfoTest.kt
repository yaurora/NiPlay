package com.shilapi.niplay.ntda3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HsaeClusterMediaInfoTest {

    class FakeMcuManager {
        val sent = mutableListOf<Pair<String, String>>()
        var failOn: String? = null

        @Suppress("unused")
        fun sendMusicName(text: String) = record("sendMusicName", text)

        @Suppress("unused")
        fun sendArtistName(text: String) = record("sendArtistName", text)

        @Suppress("unused")
        fun sendAlbumName(text: String) = record("sendAlbumName", text)

        private fun record(method: String, text: String) {
            if (failOn == method) throw RuntimeException("UART busy")
            sent += method to text
        }
    }

    @Test
    fun publishesAllThreeFieldsToTheirOwnTypes() {
        val manager = FakeMcuManager()
        HsaeClusterMediaInfo(manager) {}.publish("当时的月亮", "王菲", "寓言")

        assertEquals(listOf(
            "sendMusicName" to "当时的月亮",
            "sendArtistName" to "王菲",
            "sendAlbumName" to "寓言",
        ), manager.sent)
    }

    @Test
    fun elapsedTimeTicksWithUnchangedTextSendNothing() {
        val manager = FakeMcuManager()
        val info = HsaeClusterMediaInfo(manager) {}
        info.publish("当时的月亮", "王菲", "寓言")
        info.publish("当时的月亮", "王菲", "寓言")

        assertEquals(3, manager.sent.size)
    }

    @Test
    fun blankFieldsAreSkippedAndFailuresAreReported() {
        val manager = FakeMcuManager()
        manager.failOn = "sendArtistName"
        val statuses = mutableListOf<String>()
        val info = HsaeClusterMediaInfo(manager, statuses::add)

        info.publish("当时的月亮", "王菲", null)

        assertEquals(listOf("sendMusicName" to "当时的月亮"), manager.sent)
        assertTrue(statuses.single().contains("sendArtistName"))
    }

    @Test
    fun failedSendRetriesOnNextPublishAndClearedFieldSendsEmptyString() {
        val manager = FakeMcuManager()
        manager.failOn = "sendArtistName"
        val info = HsaeClusterMediaInfo(manager) {}

        info.publish("Song", "Artist", null)
        manager.failOn = null
        info.publish("Song", "Artist", null)
        info.publish("Song", "", null)

        assertEquals(
            listOf(
                "sendMusicName" to "Song",
                "sendArtistName" to "Artist",
                "sendArtistName" to "",
            ),
            manager.sent,
        )
    }
}
