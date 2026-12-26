package com.shilapi.xcertplay.media

import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], manifest = Config.NONE, shadows = [AudioLegacyRecoveryTest.LegacyTrack::class])
class AudioLegacyRecoveryTest {
    private val reports = mutableListOf<String>()
    private val type = Class.forName("com.shilapi.xcertplay.media.AudioRenderer")
    private lateinit var renderer: Any
    private lateinit var track: AudioTrack
    private var sdkInt = 25

    @Before fun setUp() {
        sdkInt = Build.VERSION.SDK_INT
        LegacyTrack.pauseCount = 0
        track = AudioTrack(AudioManager.STREAM_MUSIC, 48_000,
            android.media.AudioFormat.CHANNEL_OUT_STEREO, android.media.AudioFormat.ENCODING_PCM_16BIT,
            96_000, AudioTrack.MODE_STREAM)
        renderer = type.declaredConstructors.single { it.parameterCount == 13 }.apply { isAccessible = true }
            .newInstance(AudioFormat(AudioCodecKind.LPCM, 48_000, 2, 96, "media"),
                false, false, 0, 0, AudioFocusCoordinator(null, false, false),
                0, 300, { message: String -> reports.add(message) }, 0L, false, null, false)
        set("track", track)
        set("mappedChannel", AudioChannel.MEDIA)
        set("playbackStarted", true)
        set("clockTrim", MediaClockTrim(48_000, 14_400))
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 19)
    }

    @After fun tearDown() {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdkInt)
        track.release()
    }

    @Test fun oldApisReportThatClockTrimAndAutomaticRebufferAreDisabled() {
        invoke("trimClock", AudioTrack::class.java)
        invoke("maintainPlaybackBuffer")

        assertNull(get("clockTrim"))
        assertTrue(reports.toString(), reports.any { it.contains("clock trim unavailable") && it.contains("api=19") })
        assertTrue(reports.toString(), reports.any { it.contains("automatic rebuffer unavailable") && it.contains("api=19") })
        assertEquals("no API24 underrun recovery may run", 0, LegacyTrack.pauseCount)
    }

    private fun set(name: String, value: Any?) = type.getDeclaredField(name).apply { isAccessible = true }.set(renderer, value)
    private fun get(name: String): Any? = type.getDeclaredField(name).apply { isAccessible = true }.get(renderer)
    private fun invoke(name: String, vararg parameters: Class<*>) {
        val method = type.getDeclaredMethod(name, *parameters).apply { isAccessible = true }
        if (parameters.isEmpty()) method.invoke(renderer) else method.invoke(renderer, track)
    }

    @Implements(AudioTrack::class)
    class LegacyTrack {
        @Implementation fun pause() { pauseCount++ }
        @Implementation fun getPlaybackHeadPosition() = 0

        companion object { var pauseCount = 0 }
    }
}
