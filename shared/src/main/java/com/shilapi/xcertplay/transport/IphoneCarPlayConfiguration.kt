package com.shilapi.xcertplay.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.Build

/**
 * Descriptor-based discovery of the iPhone's CarPlay configuration.
 *
 * Configuration ids differ between iPhone models, so the configuration is identified by its
 * interfaces: Apple USB Multiplexor (USBMUX) plus the NCM/Ethernet function CarPlay uses.
 *
 * android.hardware.usb.UsbConfiguration does not exist before API 21, so this facade must stay
 * free of that type: it is class-loaded on API 19. The API 21+ implementation lives in
 * [IphoneCarPlayConfigurationApi21], which is only ever loaded behind the SDK guards here; the
 * API 19 path in [IphoneCarPlayConfigurationApi19] parses raw configuration descriptors instead.
 */
object IphoneCarPlayConfiguration {
    const val TAG = "xcertplay-usb"

    internal const val USBMUX_CLASS = 0xff
    internal const val USBMUX_SUBCLASS = 0xfe
    internal const val USBMUX_PROTOCOL = 0x02
    internal const val APPLE_ETHERNET_CLASS = 0xff
    internal const val APPLE_ETHERNET_SUBCLASS = 0xfd
    internal const val APPLE_ETHERNET_PROTOCOL = 0x01
    internal const val NCM_CONTROL_CLASS = 0x02
    internal const val NCM_CONTROL_SUBCLASS = 0x0d
    private const val PREFERRED_USBMUX_OUT = 0x04
    private const val PREFERRED_USBMUX_IN = 0x85

    /**
     * The chosen CarPlay configuration in an API-neutral form. [platformConfiguration] is an
     * android.hardware.usb.UsbConfiguration on API 21+ and null on API 19, where
     * [parsedConfiguration] carries the descriptor view instead. The Any? keeps the API 21 type
     * out of this class's constant pool so it loads on API 19.
     */
    class Selection internal constructor(
        val id: Int,
        /** Only CarPlay mode adds Apple Ethernet; iOS 17+ offers USBMUX and NCM without it (#634). */
        val carPlayMode: Boolean,
        val description: String,
        internal val platformConfiguration: Any?,
        internal val parsedConfiguration: ParsedUsbConfiguration?,
    )

    /**
     * Chooses the CarPlay configuration. On API 21+ the device lists every configuration; on
     * API 19 the choice is parsed from [connection]'s raw descriptors, so a connection is
     * required there.
     */
    fun find(device: UsbDevice, connection: UsbDeviceConnection? = null): Selection? =
        if (Build.VERSION.SDK_INT >= 21) IphoneCarPlayConfigurationApi21.find(device)
        else IphoneCarPlayConfigurationApi19.find(connection)

    /** API 19 flat interfaces carry only the active setting, which has no readable number. */
    fun alternateSetting(usbInterface: UsbInterface): Int =
        if (Build.VERSION.SDK_INT >= 21) IphoneCarPlayConfigurationApi21.alternateSetting(usbInterface) else 0

    /**
     * The USBMUX interface of the chosen configuration. On API 19 it comes from the device's
     * flat active interface list, or is materialized from the parsed descriptors when the device
     * snapshot predates the configuration switch.
     */
    fun usbMuxInterface(selection: Selection, device: UsbDevice): UsbInterface? =
        if (Build.VERSION.SDK_INT >= 21) IphoneCarPlayConfigurationApi21.usbMuxInterface(selection)
        else IphoneCarPlayConfigurationApi19.usbMuxInterface(selection, device)

    fun usbMuxEndpoints(usbInterface: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
        val endpoints = (0 until usbInterface.endpointCount).map(usbInterface::getEndpoint)
        val out = endpoints.firstOrNull {
            it.address == PREFERRED_USBMUX_OUT &&
                it.direction == UsbConstants.USB_DIR_OUT &&
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        } ?: endpoints.singleOrNull {
            it.direction == UsbConstants.USB_DIR_OUT &&
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        }
        val input = endpoints.firstOrNull {
            it.address == PREFERRED_USBMUX_IN &&
                it.direction == UsbConstants.USB_DIR_IN &&
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        } ?: endpoints.singleOrNull {
            it.direction == UsbConstants.USB_DIR_IN &&
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        }
        return if (out != null && input != null) out to input else null
    }

    /** Interfaces claimable for the kernel-driver detach before the configuration switch. */
    internal fun claimableInterfaces(device: UsbDevice, selection: Selection): Map<Int, UsbInterface> =
        if (Build.VERSION.SDK_INT >= 21) IphoneCarPlayConfigurationApi21.claimableInterfaces(device)
        else IphoneCarPlayConfigurationApi19.claimableInterfaces(device, selection)

    /** Every configuration the iPhone exposes, described for a diagnostic line. */
    internal fun describeAll(device: UsbDevice, connection: UsbDeviceConnection): List<String> =
        if (Build.VERSION.SDK_INT >= 21) IphoneCarPlayConfigurationApi21.describeAll(device)
        else IphoneCarPlayConfigurationApi19.describeAll(connection)
}
