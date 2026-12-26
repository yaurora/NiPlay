package com.shilapi.xcertplay.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface

/**
 * Finds the NCM control/data interface pair inside an active iPhone configuration.
 *
 * LIVI claims the control interface, claims the data interface, and selects data alternate
 * setting 1, the setting that carries the bulk endpoints.
 *
 * This object loads on API 19, so it must not reference android.hardware.usb.UsbConfiguration:
 * the API 21+ descriptor walk lives in [IphoneCarPlayConfigurationApi21.ncmFunction]; the API 19
 * path, [findApi19], works on the flat active interface list and the parsed raw descriptors.
 */
object NcmFunctionDiscovery {
    const val CONTROL_CLASS = 0x02
    const val CONTROL_SUBCLASS = 0x0d
    const val DATA_CLASS = 0x0a
    const val APPLE_ETHERNET_CLASS = 0xff
    const val APPLE_ETHERNET_SUBCLASS = 0xfd
    const val APPLE_ETHERNET_PROTOCOL = 0x01
    const val DATA_ALTERNATE_SETTING = 1

    data class NcmFunction(
        val control: UsbInterface,
        val data: UsbInterface,
        val statusIn: UsbEndpoint?,
        val bulkIn: UsbEndpoint,
        val bulkOut: UsbEndpoint,
        /**
         * API 19: the active data setting exposes no bulk pipes, so [NcmUsbBridge] must select
         * [DATA_ALTERNATE_SETTING] through the USBDEVFS_SETINTERFACE ioctl before transferring;
         * [bulkIn]/[bulkOut] are then parsed-descriptor endpoints, not platform ones.
         */
        val requiresDataAlternateSwitch: Boolean = false,
    )

    /** API 21+ path: reads the platform configuration carried by [selection]. */
    fun find(selection: IphoneCarPlayConfiguration.Selection): NcmFunction? =
        IphoneCarPlayConfigurationApi21.ncmFunction(selection)

    /**
     * API 19 path over the flat active interface list (Android before API 21 exposes neither
     * configurations nor alternate settings). When the active data setting carries bulk
     * endpoints it is used directly; otherwise the bulk pair comes from the raw descriptors'
     * alternate setting 1 and the caller must select that setting with USBDEVFS_SETINTERFACE.
     * When the device snapshot predates the ioctl configuration switch (#518), the whole
     * function is discovered from the raw descriptors.
     */
    fun findApi19(device: UsbDevice, rawDescriptors: () -> ByteArray?): NcmFunction? {
        val active = (0 until device.interfaceCount).map(device::getInterface)
        val control = active.firstOrNull {
            it.interfaceClass == CONTROL_CLASS && it.interfaceSubclass == CONTROL_SUBCLASS
        }
        if (control != null) {
            val dataCandidates = active.filter { it.interfaceClass == DATA_CLASS }
            val ready = dataCandidates.firstOrNull { bulkEndpoints(it) != null }
            if (ready != null) {
                val endpoints = bulkEndpoints(ready) ?: return null
                return NcmFunction(control, ready, statusIn(control), endpoints.first, endpoints.second)
            }
            val dataAlternate = descriptorConfiguration(rawDescriptors)?.let(::dataAlternate) ?: return null
            val data = dataCandidates.firstOrNull { it.id == dataAlternate.id }
                ?: dataCandidates.firstOrNull()
                ?: Api19UsbFactory.interfaceOf(dataAlternate.id)
            return descriptorFunction(control, data, statusIn(control), dataAlternate)
        }
        val configuration = descriptorConfiguration(rawDescriptors) ?: return null
        val parsedControl = configuration.interfaces.firstOrNull {
            it.interfaceClass == CONTROL_CLASS && it.interfaceSubclass == CONTROL_SUBCLASS
        } ?: return null
        val dataAlternate = dataAlternate(configuration) ?: return null
        return descriptorFunction(
            Api19UsbFactory.interfaceOf(parsedControl),
            Api19UsbFactory.interfaceOf(dataAlternate.id),
            parsedControl.endpoints.singleOrNull {
                it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_INT
            }?.let(Api19UsbFactory::endpointOf),
            dataAlternate,
        )
    }

    /** The data interface's bulk-carrying alternate setting in the chosen CarPlay configuration. */
    private fun dataAlternate(configuration: ParsedUsbConfiguration): ParsedUsbInterface? =
        configuration.interfaces.firstOrNull {
            it.interfaceClass == DATA_CLASS && it.alternateSetting == DATA_ALTERNATE_SETTING
        }

    private fun descriptorConfiguration(rawDescriptors: () -> ByteArray?): ParsedUsbConfiguration? =
        rawDescriptors()?.let {
            UsbConfigurationDescriptorParser.selectCarPlayConfiguration(UsbConfigurationDescriptorParser.parse(it))
        }

    private fun descriptorFunction(
        control: UsbInterface,
        data: UsbInterface,
        statusIn: UsbEndpoint?,
        dataAlternate: ParsedUsbInterface,
    ): NcmFunction? {
        val bulkIn = dataAlternate.endpoints.singleOrNull {
            it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        } ?: return null
        val bulkOut = dataAlternate.endpoints.singleOrNull {
            it.direction == UsbConstants.USB_DIR_OUT && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        } ?: return null
        return NcmFunction(
            control,
            data,
            statusIn,
            Api19UsbFactory.endpointOf(bulkIn),
            Api19UsbFactory.endpointOf(bulkOut),
            requiresDataAlternateSwitch = true,
        )
    }

    internal fun statusIn(control: UsbInterface): UsbEndpoint? =
        (0 until control.endpointCount).map(control::getEndpoint).singleOrNull {
            it.direction == UsbConstants.USB_DIR_IN &&
                it.type == UsbConstants.USB_ENDPOINT_XFER_INT
        }

    internal fun bulkEndpoints(usbInterface: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
        val endpoints = (0 until usbInterface.endpointCount).map(usbInterface::getEndpoint)
        val input = endpoints.singleOrNull {
            it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        }
        val output = endpoints.singleOrNull {
            it.direction == UsbConstants.USB_DIR_OUT && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        }
        return if (input != null && output != null) input to output else null
    }
}
