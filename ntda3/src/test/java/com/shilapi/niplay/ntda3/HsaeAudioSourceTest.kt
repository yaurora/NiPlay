package com.shilapi.niplay.ntda3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HsaeAudioSourceTest {

    enum class TestApp { NONE, RADIO, USB_MUSIC, BT_MUSIC }

    /** Mirrors the autosdk Source surface used by HsaeAudioSource. */
    class FakeSource {
        @Suppress("unused")
        fun getCurrentSource(): TestApp = current

        @Suppress("unused")
        fun getCurrentAudioFocus(): TestApp = currentFocus

        @Suppress("unused")
        fun getCurrentAudioCard(): Int = audioCard

        @Suppress("unused")
        fun getSoundCardType(): Int = soundCardType

        @Suppress("unused")
        fun tryToSwitchSource(app: TestApp): Boolean {
            trySwitchCalls += app
            return switchResult
        }

        @Suppress("unused")
        fun mainAudioChanged(app: TestApp, active: Boolean) {
            mainAudioCalls += app to active
            if (active) {
                if (app == TestApp.USB_MUSIC && current != TestApp.USB_MUSIC && current != TestApp.BT_MUSIC) {
                    audioCard = HsaeAudioSource.AUDIO_CARD_MEDIA
                }
                current = app
            }
        }

        @Suppress("unused")
        fun setAudioCardMode(appId: Int, band: Int) {
            setAudioCardModeCalls += appId to band
            if (allowSetAudioCardMode && TestApp.entries[appId] == TestApp.USB_MUSIC) {
                audioCard = HsaeAudioSource.AUDIO_CARD_MEDIA
            }
        }

        @Suppress("unused")
        fun notifyAudioSourceToMcu(ordinal: Int) {
            notifyMcuCalls += ordinal
            currentFocus = TestApp.entries[ordinal]
        }

        companion object {
            var current: TestApp = TestApp.RADIO
            var currentFocus: TestApp = TestApp.RADIO
            var audioCard: Int = 0
            var soundCardType: Int = 2
            var allowSetAudioCardMode: Boolean = true
            var switchResult = true
            val trySwitchCalls = mutableListOf<TestApp>()
            val mainAudioCalls = mutableListOf<Pair<TestApp, Boolean>>()
            val setAudioCardModeCalls = mutableListOf<Pair<Int, Int>>()
            val notifyMcuCalls = mutableListOf<Int>()
        }
    }

    private fun fixture(): Triple<HsaeAudioSource, MutableList<String>, FakeSource.Companion> {
        FakeSource.current = TestApp.RADIO
        FakeSource.currentFocus = TestApp.RADIO
        FakeSource.audioCard = 0
        FakeSource.soundCardType = 2
        FakeSource.allowSetAudioCardMode = true
        FakeSource.switchResult = true
        FakeSource.trySwitchCalls.clear()
        FakeSource.mainAudioCalls.clear()
        FakeSource.setAudioCardModeCalls.clear()
        FakeSource.notifyMcuCalls.clear()
        val statuses = mutableListOf<String>()
        return Triple(HsaeAudioSource(FakeSource::class.java, TestApp::class.java, statuses::add),
            statuses, FakeSource)
    }

    @Test
    fun switchesFromAnotherSourceToUsbMusicAndroidAudioPath() {
        val (source, statuses, fake) = fixture()

        assertTrue(source.switchToAndroidAudio())
        assertEquals(listOf(TestApp.USB_MUSIC), fake.trySwitchCalls)
        assertEquals(listOf(TestApp.USB_MUSIC to true), fake.mainAudioCalls)
        assertEquals(listOf(TestApp.USB_MUSIC.ordinal), fake.notifyMcuCalls)
        assertTrue(fake.setAudioCardModeCalls.isEmpty())
        assertEquals(HsaeAudioSource.AUDIO_CARD_MEDIA, fake.audioCard)
        assertTrue(statuses.single().contains("RADIO"))
        assertTrue(statuses.single().contains("USB_MUSIC"))
        assertTrue(statuses.single().contains("card=${HsaeAudioSource.AUDIO_CARD_MEDIA},type=2"))
    }

    @Test
    fun forcesAudioCardModeWhenSwitchingFromBtMusicSkipsCardInMainAudioChanged() {
        val (source, statuses, fake) = fixture()
        FakeSource.current = TestApp.BT_MUSIC
        FakeSource.currentFocus = TestApp.BT_MUSIC
        FakeSource.audioCard = 0

        assertTrue(source.switchToAndroidAudio())
        assertEquals(listOf(TestApp.USB_MUSIC), fake.trySwitchCalls)
        assertEquals(listOf(TestApp.USB_MUSIC to true), fake.mainAudioCalls)
        assertEquals(listOf(TestApp.USB_MUSIC.ordinal), fake.notifyMcuCalls)
        assertEquals(listOf(TestApp.USB_MUSIC.ordinal to 0), fake.setAudioCardModeCalls)
        assertEquals(HsaeAudioSource.AUDIO_CARD_MEDIA, fake.audioCard)
        assertTrue(statuses.single().contains("card=${HsaeAudioSource.AUDIO_CARD_MEDIA},type=2"))
    }

    @Test
    fun unactivatedUsbMusicAtBootStillActivatesAndSetsAudioCardMode() {
        val (source, _, fake) = fixture()
        FakeSource.current = TestApp.USB_MUSIC
        FakeSource.currentFocus = TestApp.USB_MUSIC
        FakeSource.audioCard = 0

        assertTrue(source.switchToAndroidAudio())
        assertEquals(listOf(TestApp.USB_MUSIC), fake.trySwitchCalls)
        assertEquals(listOf(TestApp.USB_MUSIC to true), fake.mainAudioCalls)
        assertEquals(listOf(TestApp.USB_MUSIC.ordinal), fake.notifyMcuCalls)
        assertEquals(listOf(TestApp.USB_MUSIC.ordinal to 0), fake.setAudioCardModeCalls)
        assertEquals(HsaeAudioSource.AUDIO_CARD_MEDIA, fake.audioCard)
    }

    @Test
    fun alreadyActivatedUsbMusicWithMediaCardDoesNotSwitchAgainUntilReleased() {
        val (source, _, fake) = fixture()

        assertTrue(source.switchToAndroidAudio())
        assertEquals(listOf(TestApp.USB_MUSIC), fake.trySwitchCalls)
        assertEquals(listOf(TestApp.USB_MUSIC to true), fake.mainAudioCalls)
        assertEquals(listOf(TestApp.USB_MUSIC.ordinal), fake.notifyMcuCalls)

        assertTrue(source.switchToAndroidAudio())
        assertEquals(1, fake.trySwitchCalls.size)
        assertEquals(1, fake.mainAudioCalls.size)
        assertEquals(1, fake.notifyMcuCalls.size)

        assertTrue(source.releaseAndroidAudio())
        assertTrue(source.switchToAndroidAudio())
        assertEquals(2, fake.trySwitchCalls.size)
        assertEquals(
            listOf(TestApp.USB_MUSIC to true, TestApp.USB_MUSIC to false, TestApp.USB_MUSIC to true),
            fake.mainAudioCalls,
        )
        assertEquals(listOf(TestApp.USB_MUSIC.ordinal, TestApp.USB_MUSIC.ordinal), fake.notifyMcuCalls)
    }

    @Test
    fun completesMcuSwitchWhenSourceIsUsbMusicButFocusDiffers() {
        val (source, _, fake) = fixture()
        FakeSource.current = TestApp.USB_MUSIC
        FakeSource.currentFocus = TestApp.RADIO

        assertTrue(source.switchToAndroidAudio())
        assertEquals(listOf(TestApp.USB_MUSIC to true), fake.mainAudioCalls)
        assertEquals(listOf(TestApp.USB_MUSIC.ordinal), fake.notifyMcuCalls)
        assertEquals(listOf(TestApp.USB_MUSIC.ordinal to 0), fake.setAudioCardModeCalls)
        assertEquals(HsaeAudioSource.AUDIO_CARD_MEDIA, fake.audioCard)
    }

    @Test
    fun failsLoudlyWhenAudioCardRemainsUnroutedAfterFallback() {
        val (source, statuses, fake) = fixture()
        FakeSource.current = TestApp.BT_MUSIC
        FakeSource.currentFocus = TestApp.BT_MUSIC
        FakeSource.audioCard = 261
        FakeSource.allowSetAudioCardMode = false

        assertFalse(source.switchToAndroidAudio())
        assertEquals(listOf(TestApp.USB_MUSIC.ordinal to 0), fake.setAudioCardModeCalls)
        assertTrue(statuses.single().contains("unexpected card"))
        assertTrue(statuses.single().contains("card=261"))
    }

    @Test
    fun aRejectedSwitchIsReportedAndDoesNotForceMcuOrSoundCard() {
        val (source, statuses, fake) = fixture()
        FakeSource.switchResult = false

        assertFalse(source.switchToAndroidAudio())
        assertTrue(fake.mainAudioCalls.isEmpty())
        assertTrue(fake.notifyMcuCalls.isEmpty())
        assertTrue(statuses.single().contains("rejected"))
    }

    @Test
    fun releaseMarksUsbMusicInactiveOnlyWhenStillOwned() {
        val (source, _, fake) = fixture()
        assertTrue(source.switchToAndroidAudio())

        assertTrue(source.releaseAndroidAudio())
        assertEquals(
            listOf(TestApp.USB_MUSIC to true, TestApp.USB_MUSIC to false),
            fake.mainAudioCalls,
        )
    }

    @Test
    fun releaseSkipsDeactivationWhenDriverAlreadySwitchedAway() {
        val (source, statuses, fake) = fixture()
        assertTrue(source.switchToAndroidAudio())
        FakeSource.current = TestApp.RADIO

        assertTrue(source.releaseAndroidAudio())
        assertEquals(listOf(TestApp.USB_MUSIC to true), fake.mainAudioCalls)
        assertTrue(statuses.last().contains("RADIO"))
    }
}
