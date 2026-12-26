package com.shilapi.xcertplay.transport

/**
 * Synthetic USB descriptor sets matching the iPhone's CarPlay enumeration: a device descriptor
 * followed by whole configuration descriptors, as UsbDeviceConnection.getRawDescriptors()
 * returns them. Shared by the API 19 discovery tests.
 */
object IphoneDescriptorFixtures {
    const val USBMUX_INTERFACE_ID = 1
    const val NCM_CONTROL_INTERFACE_ID = 2
    const val NCM_DATA_INTERFACE_ID = 3
    const val APPLE_ETHERNET_INTERFACE_ID = 4
    const val INITIAL_CONFIGURATION_VALUE = 1
    const val CARPLAY_CONFIGURATION_VALUE = 4

    fun deviceDescriptor(): ByteArray = bytes(
        18, 0x01, 0x00, 0x02, 0x00, 0x00, 0x00, 0x40,
        0xac, 0x05, 0xa8, 0x12, 0x10, 0x07, 0x01, 0x02, 0x03, 0x01,
    )

    fun interfaceDescriptor(
        id: Int,
        alternateSetting: Int,
        interfaceClass: Int,
        subclass: Int,
        protocol: Int,
        endpoints: Int,
    ): ByteArray = bytes(9, 0x04, id, alternateSetting, endpoints, interfaceClass, subclass, protocol, 0)

    fun endpointDescriptor(address: Int, attributes: Int = 0x02, maxPacketSize: Int = 512, interval: Int = 0): ByteArray =
        bytes(7, 0x05, address, attributes, maxPacketSize and 0xff, maxPacketSize shr 8, interval)

    /** A CDC functional descriptor the parser must skip (iMACAddress-style ECM descriptor). */
    fun cdcFunctionalDescriptor(): ByteArray = bytes(5, 0x24, 0x0f, 0x0d, 0)

    fun configuration(value: Int, vararg blocks: ByteArray): ByteArray {
        val totalLength = 9 + blocks.sumOf { it.size }
        return bytes(9, 0x02, totalLength and 0xff, totalLength shr 8, 0, value, 0, 0x80, 0xfa) +
            blocks.fold(ByteArray(0)) { acc, block -> acc + block }
    }

    fun usbMux(id: Int = USBMUX_INTERFACE_ID): ByteArray =
        interfaceDescriptor(id, 0, 0xff, 0xfe, 0x02, 2) +
            endpointDescriptor(0x04) + endpointDescriptor(0x85)

    fun ncmControl(id: Int = NCM_CONTROL_INTERFACE_ID): ByteArray =
        interfaceDescriptor(id, 0, 0x02, 0x0d, 0x00, 1) +
            cdcFunctionalDescriptor() +
            endpointDescriptor(0x83, attributes = 0x03, maxPacketSize = 64, interval = 8)

    /** The CarPlay NCM data interface: alternate setting 0 has no endpoints, setting 1 the bulk pair. */
    fun ncmData(id: Int = NCM_DATA_INTERFACE_ID): ByteArray =
        interfaceDescriptor(id, 0, 0x0a, 0x00, 0x00, 0) +
            interfaceDescriptor(id, 1, 0x0a, 0x00, 0x00, 2) +
            endpointDescriptor(0x02) + endpointDescriptor(0x81)

    fun ncmDataWithoutBulkAlternate(id: Int = NCM_DATA_INTERFACE_ID): ByteArray =
        interfaceDescriptor(id, 0, 0x0a, 0x00, 0x00, 0)

    fun appleEthernet(id: Int = APPLE_ETHERNET_INTERFACE_ID): ByteArray =
        interfaceDescriptor(id, 0, 0xff, 0xfd, 0x01, 2) +
            endpointDescriptor(0x06) + endpointDescriptor(0x87)

    /** Initial iPhone mode: USBMUX without NCM. */
    fun usbMuxOnlyRawDescriptors(): ByteArray =
        deviceDescriptor() + configuration(INITIAL_CONFIGURATION_VALUE, usbMux())

    /** CarPlay mode: configuration 1 without NCM, configuration 4 with USBMUX + NCM + Apple Ethernet. */
    fun carPlayRawDescriptors(): ByteArray =
        deviceDescriptor() +
            configuration(INITIAL_CONFIGURATION_VALUE, usbMux()) +
            configuration(CARPLAY_CONFIGURATION_VALUE, usbMux(), ncmControl(), ncmData(), appleEthernet())

    /** Two CarPlay candidates; only the second carries Apple Ethernet. */
    fun carPlayRawDescriptorsWithEthernetSecond(): ByteArray =
        deviceDescriptor() +
            configuration(CARPLAY_CONFIGURATION_VALUE, usbMux(), ncmControl(), ncmData()) +
            configuration(5, usbMux(), ncmControl(), ncmData(), appleEthernet())

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
}
