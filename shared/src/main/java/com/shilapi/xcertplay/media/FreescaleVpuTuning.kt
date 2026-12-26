package com.shilapi.xcertplay.media

import android.media.MediaFormat
import android.os.Build

/**
 * Low-latency H.264 hints for the Freescale i.MX6 VPU on Android 4.4 / API 19 (F64).
 *
 * P350 `libstagefright.so` `ACodec::configureCodec` (`0x4c5ec..0x4c6a8`) reads the string key
 * `"disreorder"` via `AMessage::findString` and compares it against `"1"` (`setInteger` is
 * silently ignored). Substrings `"operating-rate"`, `"priority"`, and `"low-latency"` are absent
 * from the library, and `lib_vpu_wrapper.so` `VPU_DecOpen` (`0x5768..0x57a4`) allocates a 3 MiB
 * input bitstream ring buffer (`0x300000`). See `docs/architecture/api19-reverse/vpu-media-perf.md`.
 */
object FreescaleVpuTuning {
    const val DISREORDER_KEY = "disreorder"
    const val DISREORDER_ENABLE_VALUE = "1"
    const val VPU_MAX_INPUT_SIZE = 3 * 1024 * 1024

    fun isFreescaleHardwareDecoder(name: String): Boolean =
        name.startsWith("OMX.Freescale.std.", ignoreCase = true)

    fun appliesTo(
        codecName: String,
        mime: String,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean =
        sdkInt < Build.VERSION_CODES.LOLLIPOP &&
            mime == MediaFormat.MIMETYPE_VIDEO_AVC &&
            isFreescaleHardwareDecoder(codecName)

    fun applyLowLatencyFormat(
        format: MediaFormat,
        codecName: String,
        mime: String,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean {
        if (!appliesTo(codecName, mime, sdkInt)) return false
        format.setString(DISREORDER_KEY, DISREORDER_ENABLE_VALUE)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, VPU_MAX_INPUT_SIZE)
        return true
    }
}
