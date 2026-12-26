package com.shilapi.xcertplay.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Looper
import com.shilapi.xcertplay.orchestration.ManualHotspotValidation
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.io.IOException
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

internal interface ExistingWifiNetwork {
    fun start(timeoutMillis: Long): WirelessHotspotInfo
    fun close()
}

/** Attaches to an existing station network. Never creates an AP, joins Wi-Fi or changes routing. */
class ExistingWifiManager(
    context: Context,
    internal val ssid: String,
    internal val passphrase: String,
    internal val onDiagnostic: (String) -> Unit = {},
    private val onNetworkChanged: () -> Unit = {},
    internal val preferredInterface: String? = null,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) : WirelessHotspotManager {
    private val connectivity = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: throw IllegalStateException("ConnectivityManager is unavailable")
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        ?: throw IllegalStateException("WifiManager is unavailable")
    private val lock = Any()
    private val invalidated = AtomicBoolean()
    @Volatile private var closed = false
    private var legacyStarted = false
    private var modernNetwork: ExistingWifiNetwork? = null

    internal val isClosed: Boolean get() = closed
    internal val isInvalidated: Boolean get() = invalidated.get()

    init {
        require(ManualHotspotValidation.error(ssid, passphrase) == null) {
            "Invalid existing Wi-Fi credentials"
        }
    }

    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "ExistingWifiManager.start must not run on the main thread"
        }
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }
        if (sdkInt < 21) return startLegacy(timeoutMillis)
        val network = synchronized(lock) {
            if (closed) throw IOException("Existing Wi-Fi attachment was cancelled")
            modernNetwork ?: ExistingWifiNetworkApi21(this, connectivity, wifi).also {
                modernNetwork = it
            }
        }
        return network.start(timeoutMillis)
    }

    private fun startLegacy(timeoutMillis: Long): WirelessHotspotInfo {
        check(!legacyStarted) { "ExistingWifiManager has already started" }
        val started = System.nanoTime()
        val configured = preferredInterface?.trim()?.takeIf { it.isNotEmpty() }
        while (!closed) {
            val stationInfo = runCatching { wifi.connectionInfo }.getOrNull()
            val liveSsid = readableSsid(stationInfo)
            if (liveSsid != null && liveSsid != ssid) {
                throw IOException("Configured Wi-Fi does not match the connected network; check Wi-Fi settings and saved details")
            }
            val name = configured ?: "wlan0"
            val iface = runCatching { NetworkInterface.getByName(name) }.getOrNull()
            if (iface != null) {
                val addresses = Collections.list(iface.inetAddresses)
                val address = wirelessHostAddress(addresses, iface.index)
                if (address != null) {
                    val hosts = existingWifiHostAddresses(addresses, iface.index)
                    synchronized(lock) {
                        check(!closed) { "ExistingWifiManager is closed" }
                        legacyStarted = true
                    }
                    val frequency: Int? = null
                    val channel = frequency?.let(::wifiFrequencyMhzToChannel) ?: 0
                    val apBssid = accessPointAddress(stationInfo?.bssid)
                    onDiagnostic("Existing Wi-Fi attached iface=$name host=${address.hostAddress} " +
                        "networkNameReadable=${liveSsid != null} channel=$channel security=${security()} " +
                        "receiverIdentity=saved" + if (configured != null) " configuredInterface=$configured" else "")
                    return WirelessHotspotInfo(
                        ssid,
                        passphrase,
                        security(),
                        channel,
                        frequency,
                        null,
                        name,
                        address,
                        when {
                            frequency == null -> "Auto"
                            frequency < 2500 -> "2.4 GHz"
                            frequency < 5955 -> "5 GHz"
                            else -> "6 GHz"
                        },
                        WirelessHotspotBackend.EXISTING_WIFI,
                        hostAddresses = hosts,
                        accessPointBssid = apBssid,
                    )
                }
            }
            if ((System.nanoTime() - started) / 1_000_000 >= timeoutMillis) {
                val interfaceMissing = configured != null &&
                    runCatching { NetworkInterface.getByName(configured) }.getOrNull() == null
                throw IOException(
                    if (interfaceMissing) {
                        "Existing Wi-Fi interface $configured was not found; check the interface setting"
                    } else {
                        "Existing Wi-Fi is not connected or has no usable address. Connect both devices to the same Wi-Fi in system settings"
                    },
                )
            }
            Thread.sleep(200)
        }
        throw IOException("Existing Wi-Fi attachment was cancelled")
    }

    internal fun security(): Iap2WirelessSecurity =
        if (passphrase.isEmpty()) Iap2WirelessSecurity.NONE else Iap2WirelessSecurity.WPA_WPA2

    internal fun readableSsid(info: WifiInfo?): String? = info?.ssid?.removeSurrounding("\"")
        ?.takeUnless { it == WifiManager.UNKNOWN_SSID || it.isEmpty() }

    internal fun accessPointAddress(text: String?): ByteArray? {
        if (text == null || !text.matches(Regex("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}"))) return null
        val bytes = text.split(':').map { it.toInt(16).toByte() }.toByteArray()
        if (bytes.all { it == 0.toByte() } || bytes[0].toInt() and 1 != 0 ||
            text.equals("02:00:00:00:00:00", ignoreCase = true)) return null
        return bytes
    }

    internal fun invalidate(reason: String) {
        if (!closed && invalidated.compareAndSet(false, true)) {
            onDiagnostic("Existing Wi-Fi $reason; restarting wireless session")
            onNetworkChanged()
        }
    }

    override fun connectionDiagnosticSnapshot(): String =
        "existingWifiLink=${if (closed || invalidated.get()) "lost" else "attached"}"

    override fun close() {
        synchronized(lock) {
            closed = true
            modernNetwork?.close()
        }
    }
}
