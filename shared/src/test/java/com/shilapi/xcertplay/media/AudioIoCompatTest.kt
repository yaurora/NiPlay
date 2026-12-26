package com.shilapi.xcertplay.media

import android.media.AudioRecord
import android.media.AudioTrack
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.mockito.Mockito.anyInt

class AudioIoCompatTest {
    private val data = ByteArray(4)

    @Test
    fun api19UsesThreeArgumentTrackWrite() {
        val track = mock(AudioTrack::class.java)
        AudioIoCompat.write(track, data, 0, data.size, sdkInt = 19)
        verify(track).write(data, 0, data.size)
    }

    @Test
    fun api23UsesBlockingTrackWrite() {
        val track = mock(AudioTrack::class.java)
        AudioIoCompat.write(track, data, 0, data.size, sdkInt = 23)
        verify(track).write(data, 0, data.size, AudioTrack.WRITE_BLOCKING)
    }

    @Test
    fun api19UsesThreeArgumentRecordRead() {
        val record = mock(AudioRecord::class.java)
        AudioIoCompat.read(record, data, 0, data.size, sdkInt = 19)
        verify(record).read(data, 0, data.size)
    }

    @Test
    fun api23UsesBlockingRecordRead() {
        val record = mock(AudioRecord::class.java)
        AudioIoCompat.read(record, data, 0, data.size, sdkInt = 23)
        verify(record).read(data, 0, data.size, AudioRecord.READ_BLOCKING)
    }

    @Test
    fun api19UnderrunCountIsZeroWithoutCallingThePlatform() {
        val track = mock(AudioTrack::class.java)
        assertEquals(0, AudioIoCompat.underrunCount(track, sdkInt = 19))
        verify(track, never()).underrunCount
    }

    @Test
    fun api19PlaybackRateIsUnavailableWithoutCallingThePlatform() {
        val track = mock(AudioTrack::class.java)
        assertEquals(AudioTrack.ERROR, AudioIoCompat.setPlaybackRate(track, 47_280, sdkInt = 19))
        verify(track, never()).setPlaybackRate(anyInt())
    }

    @Test
    fun api23PlaybackRateUsesThePlatform() {
        val track = mock(AudioTrack::class.java)
        `when`(track.setPlaybackRate(47_280)).thenReturn(AudioTrack.SUCCESS)
        assertEquals(AudioTrack.SUCCESS, AudioIoCompat.setPlaybackRate(track, 47_280, sdkInt = 23))
        verify(track).setPlaybackRate(47_280)
    }

    @Test
    fun api24UnderrunCountComesFromTheTrack() {
        val track = mock(AudioTrack::class.java)
        `when`(track.underrunCount).thenReturn(7)
        assertEquals(7, AudioIoCompat.underrunCount(track, sdkInt = 24))
    }
}
