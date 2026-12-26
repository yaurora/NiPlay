package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.orchestration.ConnectionFailureCause
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

internal data class HotspotInterfaceSnapshot(
    val name: String,
    val index: Int,
    val up: Boolean,
    val addresses: List<InetAddress>,
    val wireless: Boolean,
)

internal data class HotspotNetworkSnapshot(
    val interfaces: List<HotspotInterfaceSnapshot>,
    val apInterfaces: Set<String>?,
    val wifiUpstreams: Set<String>?,
    val defaultInterface: String?,
    val consistent: Boolean = true,
    val apEnabled: Boolean? = true,
)

internal data class HotspotSelection(val name: String, val index: Int, val address: InetAddress) {
    fun sameAddress(other: HotspotSelection): Boolean = name == other.name && index == other.index &&
        address.address.contentEquals(other.address.address) &&
        (address as? Inet6Address)?.scopeId == (other.address as? Inet6Address)?.scopeId
}

internal fun selectHotspotInterface(snapshot: HotspotNetworkSnapshot, log: (String) -> Unit): HotspotSelection? {
    if (!snapshot.consistent || snapshot.apEnabled == false) {
        log("hotspot sample rejected: network_changed=${!snapshot.consistent} apEnabled=${snapshot.apEnabled}")
        return null
    }
    return selectHotspotInterfaceTolerant(snapshot, log)
}

/**
 * Same selection without the before/after consistency gate.
 *
 * The stock AP changes its own state string as a client joins (`onWifiApConnectNumChange`), so the
 * double read legitimately differs and every sample is rejected until the deadline — observed on
 * the bench: the iPhone was joined at 192.168.43.193 with the AP at 192.168.43.1 while our
 * readiness kept answering "Hotspot network is not ready". The caller still requires the *same*
 * selection across several polls, so this stays a stability check rather than a blind accept.
 */
internal fun selectHotspotInterfaceTolerant(
    snapshot: HotspotNetworkSnapshot,
    log: (String) -> Unit,
): HotspotSelection? {
    if (snapshot.apEnabled == false) return null
    return snapshot.interfaces.mapNotNull { iface ->
        val owned = snapshot.apInterfaces?.contains(iface.name) == true
        val upstream = snapshot.wifiUpstreams?.contains(iface.name) == true
        val hotspotAddress = wirelessHostAddress(iface.addresses.filter {
            it is Inet6Address && it.isLinkLocalAddress || publishesHotspotAddress(it)
        }, iface.index)
        // A vendor AP interface may publish a non-private subnet: the reference head unit hands out
        // 198.18.34.x on its eth0.3 VLAN (#573), which isSiteLocalAddress() rejects. The wider rule
        // applies only to an interface already named as the hotspot; an ordinary station interface
        // still has to publish a private address before it may stand in for one.
        val address = if (owned) hotspotAddress else hotspotAddress?.takeIf {
            it !is Inet4Address || it.isSiteLocalAddress
        }
        val reason = when {
            !iface.up || iface.index <= 0 -> "interface_down"
            address == null -> "address_unavailable"
            owned -> "platform_ap"
            snapshot.apInterfaces != null -> "not_platform_ap"
            upstream -> "wifi_upstream"
            snapshot.defaultInterface == iface.name -> "default_network_without_ap_evidence"
            snapshot.wifiUpstreams == null -> "upstream_unobservable"
            !iface.wireless -> "no_ap_evidence"
            else -> "wireless_non_upstream"
        }
        log("hotspot candidate iface=${iface.name} index=${iface.index} " +
            "family=${if (address is Inet6Address) "IPv6" else if (address != null) "IPv4" else "none"} " +
            "scope=${(address as? Inet6Address)?.scopeId ?: 0} evidence=$reason " +
            "ap=${snapshot.apInterfaces?.let { if (owned) "yes" else "no" } ?: "unobservable"} " +
            "defaultConflict=${owned && (upstream || snapshot.defaultInterface == iface.name)}")
        if (reason != "platform_ap" && reason != "wireless_non_upstream") null
        else (if (owned) 100 else 0) to HotspotSelection(iface.name, iface.index, address!!)
    }.sortedWith(compareByDescending<Pair<Int, HotspotSelection>> { it.first }.thenBy { it.second.name })
        .firstOrNull()?.second
}

internal class ManualHotspotReadiness(
    private val sample: () -> HotspotNetworkSnapshot,
    private val cancelled: () -> Boolean,
    private val pause: (Long) -> Unit,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val log: (String) -> Unit = {},
    private val configuredInterface: String? = null,
) {
    fun await(timeoutMillis: Long): HotspotSelection {
        val startMillis = nowMillis()
        val deadline = startMillis + timeoutMillis
        var previous: HotspotSelection? = null
        var stable = 0
        var last: HotspotNetworkSnapshot? = null
        while (true) {
            if (cancelled()) throw InterruptedIOException("Hotspot readiness cancelled")
            if (nowMillis() >= deadline) throw WirelessStartupException(
                WirelessStartupFailure.HOTSPOT_NOT_READY, "Hotspot network is not ready",
                if (last != null && lacksConfiguredInterface(last)) ConnectionFailureCause.HOTSPOT_INTERFACE_NOT_FOUND else null,
            )
            last = sample()
            // A strict selection requires an unchanged before/after probe pair; the tolerant one does
            // not, and is only trusted once the *same* interface and address repeat across polls.
            val strict = selectHotspotInterface(last, log)
            // The tolerant path is a last resort: the stock AP flaps its own state string while a
            // client joins, which can keep the strict path rejecting for the whole window. Only
            // after half the budget do we accept an interface that repeats across polls anyway.
            val tolerantWindow = nowMillis() - startMillis >= timeoutMillis / 2
            val selected = strict ?: if (tolerantWindow) {
                selectHotspotInterfaceTolerant(last, log)?.also {
                    log("hotspot sample tolerated iface=${it.name} index=${it.index} (vendor AP state is changing)")
                }
            } else null
            if (cancelled()) throw InterruptedIOException("Hotspot readiness cancelled")
            stable = if (selected != null && previous?.sameAddress(selected) == true) stable + 1 else 1
            previous = selected
            if (selected != null && stable >= WirelessStartupPolicy.STABLE_SAMPLES && nowMillis() < deadline) {
                log("hotspot interface confirmed iface=${selected.name} index=${selected.index} atMs=${nowMillis()}")
                return selected
            }
            pause(minOf(WirelessStartupPolicy.INTERFACE_POLL_MILLIS, (deadline - nowMillis()).coerceAtLeast(1)))
        }
    }

    private fun lacksConfiguredInterface(snapshot: HotspotNetworkSnapshot): Boolean {
        val name = configuredInterface?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return snapshot.apEnabled == true && snapshot.interfaces.isNotEmpty() && snapshot.interfaces.none { it.name == name }
    }
}
