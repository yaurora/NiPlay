package com.shilapi.xcertplay.transport

import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.Parcelable

/**
 * Builds framework UsbInterface/UsbEndpoint objects on API 19 through the public constructors
 * those classes still have there (verified in the P350 framework; hidden from the SDK since
 * API 21, hence the reflective call). Android before API 21 lists only the active
 * configuration's interfaces, so claims and transfers aimed at another setting need objects
 * built from the parsed raw descriptors. Never called on API 21+, where the platform exposes
 * the objects directly.
 */
internal object Api19UsbFactory {

    fun interfaceOf(parsed: ParsedUsbInterface): UsbInterface =
        interfaceOf(
            parsed.id,
            parsed.interfaceClass,
            parsed.interfaceSubclass,
            parsed.interfaceProtocol,
            parsed.endpoints.map(::endpointOf),
        )

    fun interfaceOf(
        id: Int,
        interfaceClass: Int = 0,
        interfaceSubclass: Int = 0,
        interfaceProtocol: Int = 0,
        endpoints: List<UsbEndpoint> = emptyList(),
    ): UsbInterface {
        val endpointArray = endpoints.toTypedArray()
        try {
            // API 19 shape (P350, stock 4.4): endpoints are a constructor argument.
            return UsbInterface::class.java
                .getDeclaredConstructor(
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType, Array<Parcelable>::class.java,
                )
                .apply { isAccessible = true }
                .newInstance(id, interfaceClass, interfaceSubclass, interfaceProtocol, endpointArray as Any)
        } catch (missing: NoSuchMethodException) {
            // API 21+ shape (also what modern test sandboxes expose): the alternate setting and
            // the name joined the constructor and the endpoints moved to a setter.
            try {
                val usbInterface = UsbInterface::class.java
                    .getDeclaredConstructor(
                        Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java,
                        Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    )
                    .apply { isAccessible = true }
                    .newInstance(id, 0, null, interfaceClass, interfaceSubclass, interfaceProtocol)
                UsbInterface::class.java
                    .getDeclaredMethod("setEndpoints", Array<Parcelable>::class.java)
                    .apply { isAccessible = true }
                    .invoke(usbInterface, endpointArray as Any)
                return usbInterface
            } catch (error: ReflectiveOperationException) {
                throw IphoneUsbException.DeviceUnavailable(
                    "Android cannot build USB interface $id objects",
                    error,
                )
            }
        } catch (error: ReflectiveOperationException) {
            throw IphoneUsbException.DeviceUnavailable("Android cannot build USB interface $id objects", error)
        }
    }

    fun endpointOf(endpoint: ParsedUsbEndpoint): UsbEndpoint = try {
        UsbEndpoint::class.java
            .getDeclaredConstructor(
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            )
            .apply { isAccessible = true }
            .newInstance(endpoint.address, endpoint.attributes, endpoint.maxPacketSize, endpoint.interval)
    } catch (error: ReflectiveOperationException) {
        throw IphoneUsbException.DeviceUnavailable(
            "Android cannot build USB endpoint 0x${endpoint.address.toString(16)} objects",
            error,
        )
    }
}
