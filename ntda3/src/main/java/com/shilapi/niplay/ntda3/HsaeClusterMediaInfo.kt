package com.shilapi.niplay.ntda3

import android.content.Context

/**
 * Forwards CarPlay now-playing text to the MCU's media-info channel (F40):
 * McuManager.sendMusicName/sendArtistName/sendAlbumName = UART types 6/7/8,
 * the same calls stock media apps use. Whether the cluster LCD renders them is
 * MCU-firmware behaviour and must be verified on the unit; failures are reported,
 * never hidden. Nothing here touches the head-unit's own display.
 */
class HsaeClusterMediaInfo(
    private val manager: Any,
    private val onStatus: (String) -> Unit,
) {
    private var lastTitle: String = ""
    private var lastArtist: String = ""
    private var lastAlbum: String = ""
    private var hasPublished = false

    /** NowPlaying updates arrive on every elapsed-time tick; only real text changes are sent. */
    @Synchronized
    fun publish(title: String?, artist: String?, album: String?) {
        val nextTitle = title?.trim().orEmpty()
        val nextArtist = artist?.trim().orEmpty()
        val nextAlbum = album?.trim().orEmpty()
        if ((!hasPublished && nextTitle.isNotEmpty()) || (hasPublished && nextTitle != lastTitle)) {
            if (send("sendMusicName", nextTitle)) lastTitle = nextTitle
        }
        if ((!hasPublished && nextArtist.isNotEmpty()) || (hasPublished && nextArtist != lastArtist)) {
            if (send("sendArtistName", nextArtist)) lastArtist = nextArtist
        }
        if ((!hasPublished && nextAlbum.isNotEmpty()) || (hasPublished && nextAlbum != lastAlbum)) {
            if (send("sendAlbumName", nextAlbum)) lastAlbum = nextAlbum
        }
        hasPublished = true
    }

    private fun send(method: String, text: String): Boolean =
        runCatching {
            manager.javaClass.getMethod(method, String::class.java).invoke(manager, text)
            true
        }.getOrElse { error ->
            onStatus("Cluster media info $method failed: ${error.message ?: error.javaClass.simpleName}")
            false
        }

    companion object {
        fun create(loader: ClassLoader, context: Context, onStatus: (String) -> Unit): HsaeClusterMediaInfo {
            val managerClass = loader.loadClass("com.hsae.uart.McuManager")
            val manager = managerClass.getMethod("getInstance").invoke(null)
            // Stock apps hand the manager a context so its UART daemon comes up; a failure
            // must surface in diagnostics rather than silently dropping every later send.
            runCatching {
                managerClass.getMethod("setContext", Context::class.java).invoke(manager, context)
            }.onFailure { error ->
                onStatus("Cluster MCU context failed: ${error.message ?: error.javaClass.simpleName}")
            }
            return HsaeClusterMediaInfo(manager, onStatus)
        }
    }
}
