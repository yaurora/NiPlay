package com.shilapi.xcertplay.transport

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.util.Log

/**
 * The API 19 implementation of [IphoneCarPlayConfiguration].
 *
 * Android before API 21 has no UsbConfiguration type and UsbDevice lists only the ACTIVE
 * configuration's interfaces, so the CarPlay configuration is chosen by parsing the connection's
 * raw descriptors, and interface objects come from the flat device list or are materialized from
 * the parsed descriptors when the device snapshot predates the configuration switch.
 *
 * This class loads on API 19: it must never reference android.hardware.usb.UsbConfiguration or
 * UsbInterface.mAlternateSetting, neither of which exists there.
 */
internal object IphoneCarPlayConfigurationApi19 {

    /** Chooses the CarPlay configuration from the raw descriptors; null when unreadable. */
    fun find(connection: UsbDeviceConnection?): IphoneCarPlayConfiguration.Selection? {
        val raw = connection?.rawDescriptors ?: return null
        val configurations = UsbConfigurationDescriptorParser.parse(raw)
        val chosen = UsbConfigurationDescriptorParser.selectCarPlayConfiguration(configurations)
        Log.i(
            IphoneCarPlayConfiguration.TAG,
            "carplay config chosen=${chosen?.id} " +
                "available=${configurations.map { it.id }} detail=${chosen?.describe()}",
        )
        return chosen?.let {
            IphoneCarPlayConfiguration.Selection(
                it.id,
                carPlayMode = it.hasAppleEthernet(),
                description = it.describe(),
                platformConfiguration = null,
                parsedConfiguration = it,
            )
        }
    }

    /**
     * The USBMUX interface: the flat device list when it shows the CarPlay set (the interface
     * objects then carry real endpoint objects), otherwise materialized from the parsed
     * descriptors of the chosen configuration.
     */
    fun usbMuxInterface(selection: IphoneCarPlayConfiguration.Selection, device: UsbDevice): UsbInterface? {
        // The flat list only counts when it shows the chosen configuration: a stale snapshot
        // predating the switch can carry a USBMUX interface from the old one (#518).
        val chosenIds = selection.parsedConfiguration?.interfaces?.map { it.id }?.toSet()
        (0 until device.interfaceCount).map(device::getInterface)
            .firstOrNull { it.isUsbMux() && (chosenIds == null || it.id in chosenIds) }
            ?.let { return it }
        val parsed = selection.parsedConfiguration?.usbMuxInterface() ?: return null
        return Api19UsbFactory.interfaceOf(parsed)
    }

    /**
     * Interfaces claimable for the kernel-driver detach: the flat active list, plus every
     * interface id of the chosen configuration materialized when the list predates the switch.
     * claimInterface uses only the id natively.
     */
    fun claimableInterfaces(
        device: UsbDevice,
        selection: IphoneCarPlayConfiguration.Selection,
    ): Map<Int, UsbInterface> {
        val byId = (0 until device.interfaceCount).map(device::getInterface)
            .associateBy { it.id }.toMutableMap()
        selection.parsedConfiguration?.interfaces?.forEach { parsed ->
            if (parsed.id !in byId) byId[parsed.id] = Api19UsbFactory.interfaceOf(parsed.id)
        }
        return byId
    }

    fun describeAll(connection: UsbDeviceConnection): List<String> {
        val raw = connection.rawDescriptors ?: return emptyList()
        return UsbConfigurationDescriptorParser.parse(raw).map { "${it.id}[${it.describe()}]" }
    }

    private fun UsbInterface.isUsbMux(): Boolean =
        interfaceClass == IphoneCarPlayConfiguration.USBMUX_CLASS &&
            interfaceSubclass == IphoneCarPlayConfiguration.USBMUX_SUBCLASS &&
            interfaceProtocol == IphoneCarPlayConfiguration.USBMUX_PROTOCOL
}
