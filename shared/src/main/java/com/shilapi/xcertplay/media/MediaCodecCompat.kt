package com.shilapi.xcertplay.media

import android.media.MediaCodec
import android.media.MediaCodecList
import android.os.Build
import java.nio.ByteBuffer

/** MediaCodec's single-buffer accessors are API 21; buffer arrays exist since API 16. */
internal object MediaCodecCompat {
    /** Decoder discovery using the API 16 enumeration on firmware that predates the API 21 list API. */
    fun decoderNames(mime: String): List<String> {
        val infos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList()
        } else {
            (0 until MediaCodecList.getCodecCount()).map(MediaCodecList::getCodecInfoAt)
        }
        return infos.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }.map { it.name }
    }

    @Suppress("DEPRECATION")
    fun legacyInputBuffers(codec: MediaCodec): Array<ByteBuffer>? =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) codec.inputBuffers else null

    @Suppress("DEPRECATION")
    fun legacyOutputBuffers(codec: MediaCodec): Array<ByteBuffer>? =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) codec.outputBuffers else null

    fun inputBuffer(codec: MediaCodec, index: Int): ByteBuffer? =
        inputBuffer(codec, cached = null, index = index)

    @Suppress("DEPRECATION")
    fun inputBuffer(codec: MediaCodec, cached: Array<ByteBuffer>?, index: Int): ByteBuffer? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            codec.getInputBuffer(index)
        } else {
            cached?.getOrNull(index) ?: codec.inputBuffers.getOrNull(index)
        }

    fun outputBuffer(codec: MediaCodec, index: Int): ByteBuffer? =
        outputBuffer(codec, cached = null, index = index)

    @Suppress("DEPRECATION")
    fun outputBuffer(codec: MediaCodec, cached: Array<ByteBuffer>?, index: Int): ByteBuffer? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            codec.getOutputBuffer(index)
        } else {
            cached?.getOrNull(index) ?: codec.outputBuffers.getOrNull(index)
        }
}
