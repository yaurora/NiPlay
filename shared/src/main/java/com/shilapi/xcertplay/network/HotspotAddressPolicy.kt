package com.shilapi.xcertplay.network

import android.os.Build
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

internal object HotspotAddressPolicy {
    const val FAMILY_IPV4 = "IPv4"
    const val FAMILY_IPV6 = "IPv6"

    /** API 19 libcore fails link-local bind() with EADDRNOTAVAIL on p2p/hotspot interfaces. */
    fun ipv6LinkLocalSupported(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt == 0 || sdkInt >= Build.VERSION_CODES.LOLLIPOP

    fun parseFamily(raw: String?, sdkInt: Int = Build.VERSION.SDK_INT): String? {
        if (!ipv6LinkLocalSupported(sdkInt)) return FAMILY_IPV4
        return when (raw) {
            FAMILY_IPV4 -> FAMILY_IPV4
            FAMILY_IPV6 -> FAMILY_IPV6
            else -> null
        }
    }

    fun flipFamily(family: String): String = if (family == FAMILY_IPV6) FAMILY_IPV4 else FAMILY_IPV6

    fun select(addresses: List<InetAddress>, sdkInt: Int = Build.VERSION.SDK_INT): InetAddress? {
        val allowIpv6LinkLocal = ipv6LinkLocalSupported(sdkInt)
        var linkLocal: InetAddress? = null
        for (address in addresses) {
            if (address is Inet4Address && usable(address)) {
                return address
            }
            if (allowIpv6LinkLocal && address is Inet6Address && address.isLinkLocalAddress && linkLocal == null) {
                linkLocal = address
            }
        }
        return linkLocal
    }

    fun select(
        addresses: List<InetAddress>,
        preferredFamily: String?,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): InetAddress? {
        if (preferredFamily != FAMILY_IPV6 || !ipv6LinkLocalSupported(sdkInt)) {
            return select(addresses, sdkInt)
        }
        for (address in addresses) {
            if (address is Inet6Address && address.isLinkLocalAddress) {
                return address
            }
        }
        return select(addresses, sdkInt)
    }

    fun alternateFamilyCandidate(
        addresses: List<InetAddress>,
        published: InetAddress,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): InetAddress? {
        val publishedIsIpv6 = published is Inet6Address
        if (!publishedIsIpv6 && !ipv6LinkLocalSupported(sdkInt)) return null
        var linkLocal: InetAddress? = null
        for (address in addresses) {
            if (address is Inet4Address && usable(address) && publishedIsIpv6) {
                return address
            }
            if (address is Inet6Address && address.isLinkLocalAddress && !publishedIsIpv6 && linkLocal == null) {
                linkLocal = address
            }
        }
        return if (publishedIsIpv6) null else linkLocal
    }

    /** Drops IPv6 extras when the platform pins IPv4, avoiding EADDRNOTAVAIL on legacy bindAll. */
    fun additionalAddresses(
        addresses: List<InetAddress>,
        primary: InetAddress,
        preferredFamily: String?,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): List<InetAddress> {
        val dropIpv6 = preferredFamily == FAMILY_IPV4 || !ipv6LinkLocalSupported(sdkInt)
        return addresses.filter { address ->
            address != primary && (!dropIpv6 || address !is Inet6Address)
        }
    }

    private fun usable(address: InetAddress): Boolean =
        !address.isLoopbackAddress && !address.isAnyLocalAddress && !address.isLinkLocalAddress &&
            !address.isMulticastAddress
}
