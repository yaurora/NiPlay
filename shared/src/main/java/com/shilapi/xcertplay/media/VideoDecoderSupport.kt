package com.shilapi.xcertplay.media

import android.media.MediaFormat

/** Firmware decoder capabilities used when constructing the AirPlay offer. */
object VideoDecoderSupport {
    fun isHevcAvailable(): Boolean = runCatching {
        MediaCodecCompat.decoderNames(MediaFormat.MIMETYPE_VIDEO_HEVC).isNotEmpty()
    }.getOrDefault(false)
}
