package com.shilapi.xcertplay.media

import android.media.AudioRecord
import android.media.AudioTrack
import android.os.Build

/** Blocking I/O and underrun reporting that predate the API 23/24 convenience methods. */
internal object AudioIoCompat {
    fun write(track: AudioTrack, data: ByteArray, offset: Int, length: Int, sdkInt: Int = Build.VERSION.SDK_INT): Int =
        if (sdkInt >= 23) track.write(data, offset, length, AudioTrack.WRITE_BLOCKING)
        else track.write(data, offset, length)

    fun read(record: AudioRecord, data: ByteArray, offset: Int, length: Int, sdkInt: Int = Build.VERSION.SDK_INT): Int =
        if (sdkInt >= 23) record.read(data, offset, length, AudioRecord.READ_BLOCKING)
        else record.read(data, offset, length)

    fun setPlaybackRate(track: AudioTrack, rate: Int, sdkInt: Int = Build.VERSION.SDK_INT): Int =
        if (sdkInt >= 23) track.setPlaybackRate(rate) else AudioTrack.ERROR

    fun underrunCount(track: AudioTrack, sdkInt: Int = Build.VERSION.SDK_INT): Int =
        if (sdkInt >= 24) track.underrunCount else 0
}
