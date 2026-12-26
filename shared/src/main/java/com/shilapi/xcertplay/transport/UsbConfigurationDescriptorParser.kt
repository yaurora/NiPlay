package com.shilapi.xcertplay.transport

/**
 * Parses the raw USB descriptor set returned by UsbDeviceConnection.getRawDescriptors(): the
 * device descriptor followed by each whole configuration descriptor. Android before API 21 has
 * no UsbConfiguration type and lists only the active configuration's interfaces on UsbDevice,
 * so the API 19 CarPlay discovery reads configuration, interface and endpoint descriptors
 * straight from these bytes. This file is deliberately free of android.hardware.usb types.
 */
data class ParsedUsbEndpoint(
    val address: Int,
    val attributes: Int,
    val maxPacketSize: Int,
    val interval: Int,
) {
    /** Matches UsbEndpoint.getDirection(): 0x80 for IN, 0 for OUT. */
    val direction: Int get() = address and 0x80

    /** Matches UsbEndpoint.getType(). */
    val type: Int get() = attributes and 0x03
}

data class ParsedUsbInterface(
    val id: Int,
    val alternateSetting: Int,
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val interfaceProtocol: Int,
    val endpoints: List<ParsedUsbEndpoint>,
)

/** A configuration descriptor set; [id] is bConfigurationValue, the SET_CONFIGURATION target. */
data class ParsedUsbConfiguration(
    val id: Int,
    val interfaces: List<ParsedUsbInterface>,
) {
    /** Same `id/alt:class.subclass.protocolxEndpoints` shape as the API 21+ describe(). */
    fun describe(): String =
        interfaces.joinToString(",") {
            "${it.id}/${it.alternateSetting}" +
                ":${it.interfaceClass.toString(16)}.${it.interfaceSubclass.toString(16)}.${it.interfaceProtocol.toString(16)}" +
                "x${it.endpoints.size}"
        }
}

internal fun ParsedUsbConfiguration.usbMuxInterface(): ParsedUsbInterface? =
    interfaces.firstOrNull {
        it.interfaceClass == UsbConfigurationDescriptorParser.USBMUX_CLASS &&
            it.interfaceSubclass == UsbConfigurationDescriptorParser.USBMUX_SUBCLASS &&
            it.interfaceProtocol == UsbConfigurationDescriptorParser.USBMUX_PROTOCOL
    }

internal fun ParsedUsbConfiguration.hasCdcNcm(): Boolean =
    interfaces.any {
        it.interfaceClass == UsbConfigurationDescriptorParser.NCM_CONTROL_CLASS &&
            it.interfaceSubclass == UsbConfigurationDescriptorParser.NCM_CONTROL_SUBCLASS
    }

internal fun ParsedUsbConfiguration.hasAppleEthernet(): Boolean =
    interfaces.any {
        it.interfaceClass == UsbConfigurationDescriptorParser.APPLE_ETHERNET_CLASS &&
            it.interfaceSubclass == UsbConfigurationDescriptorParser.APPLE_ETHERNET_SUBCLASS &&
            it.interfaceProtocol == UsbConfigurationDescriptorParser.APPLE_ETHERNET_PROTOCOL
    }

object UsbConfigurationDescriptorParser {
    internal const val USBMUX_CLASS = 0xff
    internal const val USBMUX_SUBCLASS = 0xfe
    internal const val USBMUX_PROTOCOL = 0x02
    internal const val APPLE_ETHERNET_CLASS = 0xff
    internal const val APPLE_ETHERNET_SUBCLASS = 0xfd
    internal const val APPLE_ETHERNET_PROTOCOL = 0x01
    internal const val NCM_CONTROL_CLASS = 0x02
    internal const val NCM_CONTROL_SUBCLASS = 0x0d

    private const val CONFIGURATION_DESCRIPTOR = 0x02
    private const val INTERFACE_DESCRIPTOR = 0x04
    private const val ENDPOINT_DESCRIPTOR = 0x05
    private const val CONFIGURATION_DESCRIPTOR_LENGTH = 9
    private const val INTERFACE_DESCRIPTOR_LENGTH = 9
    private const val ENDPOINT_DESCRIPTOR_LENGTH = 7

    /**
     * Walks the descriptor blob sequentially. Descriptors of other types (device, CDC functional)
     * are skipped; a malformed length stops the walk instead of reading out of bounds.
     */
    fun parse(raw: ByteArray): List<ParsedUsbConfiguration> {
        val configurations = ArrayList<ParsedUsbConfiguration>()
        var configurationValue: Int? = null
        var interfaces = ArrayList<ParsedUsbInterface>()
        var pendingInterface: InterfaceBuilder? = null

        fun closeInterface() {
            pendingInterface?.let { interfaces.add(it.build()) }
            pendingInterface = null
        }

        fun closeConfiguration() {
            closeInterface()
            configurationValue?.let { configurations.add(ParsedUsbConfiguration(it, interfaces)) }
            configurationValue = null
            interfaces = ArrayList()
        }

        var offset = 0
        while (offset + 2 <= raw.size) {
            val length = raw[offset].toInt() and 0xff
            val type = raw[offset + 1].toInt() and 0xff
            if (length < 2 || offset + length > raw.size) break
            when (type) {
                CONFIGURATION_DESCRIPTOR -> if (length >= CONFIGURATION_DESCRIPTOR_LENGTH) {
                    closeConfiguration()
                    configurationValue = raw[offset + 5].toInt() and 0xff
                }
                INTERFACE_DESCRIPTOR -> if (length >= INTERFACE_DESCRIPTOR_LENGTH && configurationValue != null) {
                    closeInterface()
                    pendingInterface = InterfaceBuilder(
                        id = raw[offset + 2].toInt() and 0xff,
                        alternateSetting = raw[offset + 3].toInt() and 0xff,
                        interfaceClass = raw[offset + 5].toInt() and 0xff,
                        interfaceSubclass = raw[offset + 6].toInt() and 0xff,
                        interfaceProtocol = raw[offset + 7].toInt() and 0xff,
                    )
                }
                ENDPOINT_DESCRIPTOR -> if (length >= ENDPOINT_DESCRIPTOR_LENGTH) {
                    pendingInterface?.endpoints?.add(
                        ParsedUsbEndpoint(
                            address = raw[offset + 2].toInt() and 0xff,
                            attributes = raw[offset + 3].toInt() and 0xff,
                            maxPacketSize = (raw[offset + 4].toInt() and 0xff) or
                                ((raw[offset + 5].toInt() and 0xff) shl 8),
                            interval = raw[offset + 6].toInt() and 0xff,
                        ),
                    )
                }
            }
            offset += length
        }
        closeConfiguration()
        return configurations
    }

    /** USBMUX plus CDC-NCM makes a CarPlay candidate; CarPlay mode also adds Apple Ethernet. */
    fun selectCarPlayConfiguration(configurations: List<ParsedUsbConfiguration>): ParsedUsbConfiguration? =
        configurations.firstOrNull { it.usbMuxInterface() != null && it.hasCdcNcm() && it.hasAppleEthernet() }
            ?: configurations.firstOrNull { it.usbMuxInterface() != null && it.hasCdcNcm() }

    private class InterfaceBuilder(
        val id: Int,
        val alternateSetting: Int,
        val interfaceClass: Int,
        val interfaceSubclass: Int,
        val interfaceProtocol: Int,
        val endpoints: MutableList<ParsedUsbEndpoint> = ArrayList(),
    ) {
        fun build(): ParsedUsbInterface =
            ParsedUsbInterface(id, alternateSetting, interfaceClass, interfaceSubclass, interfaceProtocol, endpoints)
    }
}
