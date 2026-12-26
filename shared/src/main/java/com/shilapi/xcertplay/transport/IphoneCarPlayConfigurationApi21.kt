package com.shilapi.xcertplay.transport

import android.annotation.TargetApi
import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.os.Build
import android.util.Log

/**
 * The API 21+ implementation of [IphoneCarPlayConfiguration].
 *
 * android.hardware.usb.UsbConfiguration does not exist before API 21, so this class must never
 * be class-loaded on API 19: it is reachable only behind the SDK guards in the facade, and the
 * API 19 regression test asserts the pre-21 classes keep no reference to UsbConfiguration.
 */
@TargetApi(Build.VERSION_CODES.LOLLIPOP)
internal object IphoneCarPlayConfigurationApi21 {

    fun find(device: UsbDevice): IphoneCarPlayConfiguration.Selection? {
        val configurations = (0 until device.configurationCount).map(device::getConfiguration)
        val chosen = configurations.firstOrNull { usbMuxInterface(it) != null && hasCdcNcm(it) && hasAppleEthernet(it) }
            ?: configurations.firstOrNull { usbMuxInterface(it) != null && hasCdcNcm(it) }
        Log.i(
            IphoneCarPlayConfiguration.TAG,
            "carplay config chosen=${chosen?.id} " +
                "available=${configurations.map { it.id }} detail=${chosen?.let(::describe)}",
        )
        return chosen?.let {
            IphoneCarPlayConfiguration.Selection(
                it.id,
                carPlayMode = isCarPlayMode(it),
                description = describe(it),
                platformConfiguration = it,
                parsedConfiguration = null,
            )
        }
    }

    fun alternateSetting(usbInterface: UsbInterface): Int = usbInterface.alternateSetting

    fun usbMuxInterface(selection: IphoneCarPlayConfiguration.Selection): UsbInterface? =
        (selection.platformConfiguration as? UsbConfiguration)?.let(::usbMuxInterface)

    fun setConfiguration(
        connection: UsbDeviceConnection,
        selection: IphoneCarPlayConfiguration.Selection,
    ): Boolean =
        (selection.platformConfiguration as? UsbConfiguration)?.let(connection::setConfiguration) ?: false

    fun claimableInterfaces(device: UsbDevice): Map<Int, UsbInterface> =
        (0 until device.configurationCount).map(device::getConfiguration)
            .flatMap { configuration -> (0 until configuration.interfaceCount).map(configuration::getInterface) }
            .associateBy { it.id }

    fun describeAll(device: UsbDevice): List<String> =
        (0 until device.configurationCount).map(device::getConfiguration).map { "${it.id}[${describe(it)}]" }

    fun ncmFunction(selection: IphoneCarPlayConfiguration.Selection): NcmFunctionDiscovery.NcmFunction? {
        val configuration = selection.platformConfiguration as? UsbConfiguration ?: return null
        val interfaces = (0 until configuration.interfaceCount).map(configuration::getInterface)
        val control = interfaces.firstOrNull {
            it.interfaceClass == NcmFunctionDiscovery.CONTROL_CLASS &&
                it.interfaceSubclass == NcmFunctionDiscovery.CONTROL_SUBCLASS
        } ?: return null
        val data = interfaces
            .filter {
                it.interfaceClass == NcmFunctionDiscovery.DATA_CLASS &&
                    NcmFunctionDiscovery.bulkEndpoints(it) != null
            }
            .minByOrNull {
                if (it.alternateSetting == NcmFunctionDiscovery.DATA_ALTERNATE_SETTING) 0 else 1
            }
            ?: return null
        val endpoints = NcmFunctionDiscovery.bulkEndpoints(data) ?: return null
        return NcmFunctionDiscovery.NcmFunction(
            control,
            data,
            NcmFunctionDiscovery.statusIn(control),
            endpoints.first,
            endpoints.second,
        )
    }

    /** Only CarPlay mode adds Apple Ethernet; iOS 17+ offers USBMUX and NCM without it (#634). */
    private fun isCarPlayMode(configuration: UsbConfiguration): Boolean =
        usbMuxInterface(configuration) != null && hasCdcNcm(configuration) && hasAppleEthernet(configuration)

    private fun describe(configuration: UsbConfiguration): String =
        (0 until configuration.interfaceCount).joinToString(",") { index ->
            val usbInterface = configuration.getInterface(index)
            "${usbInterface.id}/${usbInterface.alternateSetting}" +
                ":${usbInterface.interfaceClass.toString(16)}" +
                ".${usbInterface.interfaceSubclass.toString(16)}" +
                ".${usbInterface.interfaceProtocol.toString(16)}" +
                "x${usbInterface.endpointCount}"
        }

    private fun usbMuxInterface(configuration: UsbConfiguration): UsbInterface? =
        (0 until configuration.interfaceCount).map(configuration::getInterface).firstOrNull {
            it.interfaceClass == IphoneCarPlayConfiguration.USBMUX_CLASS &&
                it.interfaceSubclass == IphoneCarPlayConfiguration.USBMUX_SUBCLASS &&
                it.interfaceProtocol == IphoneCarPlayConfiguration.USBMUX_PROTOCOL
        }

    private fun hasCdcNcm(configuration: UsbConfiguration): Boolean =
        (0 until configuration.interfaceCount).map(configuration::getInterface).any {
            it.interfaceClass == IphoneCarPlayConfiguration.NCM_CONTROL_CLASS &&
                it.interfaceSubclass == IphoneCarPlayConfiguration.NCM_CONTROL_SUBCLASS
        }

    private fun hasAppleEthernet(configuration: UsbConfiguration): Boolean =
        (0 until configuration.interfaceCount).map(configuration::getInterface).any {
            it.interfaceClass == IphoneCarPlayConfiguration.APPLE_ETHERNET_CLASS &&
                it.interfaceSubclass == IphoneCarPlayConfiguration.APPLE_ETHERNET_SUBCLASS &&
                it.interfaceProtocol == IphoneCarPlayConfiguration.APPLE_ETHERNET_PROTOCOL
        }
}
