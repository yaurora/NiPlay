package com.shilapi.xcertplay.transport

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.Parcelable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * The API 19 CarPlay configuration path: selection from getRawDescriptors() and interfaces from
 * the flat device list. Robolectric has no SDK 19 sandbox, so these tests exercise the Kotlin
 * seam with the stock class shape (public UsbInterface/UsbEndpoint constructors, no
 * UsbConfiguration) under a modern sandbox.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class IphoneCarPlayConfigurationApi19Test {

    @Test
    fun findSelectsTheCarPlayConfigurationFromRawDescriptors() {
        val selection = IphoneCarPlayConfigurationApi19.find(
            connection(IphoneDescriptorFixtures.carPlayRawDescriptors()),
        )

        assertNotNull(selection)
        selection!!
        assertEquals(IphoneDescriptorFixtures.CARPLAY_CONFIGURATION_VALUE, selection.id)
        assertTrue(selection.carPlayMode)
        assertNull(selection.platformConfiguration)
        assertNotNull(selection.parsedConfiguration)
        assertTrue(selection.description.contains("ff.fe.2"))
    }

    @Test
    fun findPrefersTheConfigurationWithAppleEthernet() {
        val selection = IphoneCarPlayConfigurationApi19.find(
            connection(IphoneDescriptorFixtures.carPlayRawDescriptorsWithEthernetSecond()),
        )

        assertEquals(5, selection?.id)
        assertEquals(true, selection?.carPlayMode)
    }

    @Test
    fun findReportsUsbMuxPlusNcmWithoutAppleEthernetAsNotCarPlayMode() {
        val raw = IphoneDescriptorFixtures.deviceDescriptor() +
            IphoneDescriptorFixtures.configuration(
                IphoneDescriptorFixtures.CARPLAY_CONFIGURATION_VALUE,
                IphoneDescriptorFixtures.usbMux(),
                IphoneDescriptorFixtures.ncmControl(),
                IphoneDescriptorFixtures.ncmData(),
            )

        val selection = IphoneCarPlayConfigurationApi19.find(connection(raw))

        assertEquals(IphoneDescriptorFixtures.CARPLAY_CONFIGURATION_VALUE, selection?.id)
        assertEquals(false, selection?.carPlayMode)
    }

    @Test
    fun findReturnsNullWithoutCarPlayConfigurationOrDescriptors() {
        assertNull(
            IphoneCarPlayConfigurationApi19.find(connection(IphoneDescriptorFixtures.usbMuxOnlyRawDescriptors())),
        )
        assertNull(IphoneCarPlayConfigurationApi19.find(connection(null)))
        assertNull(IphoneCarPlayConfigurationApi19.find(null))
    }

    @Test
    fun usbMuxInterfacePrefersTheFlatActiveList() {
        val listed = usbInterface(
            IphoneDescriptorFixtures.USBMUX_INTERFACE_ID, 0xff, 0xfe, 0x02,
            endpoint(0x04), endpoint(0x85),
        )
        val selection = IphoneCarPlayConfigurationApi19.find(
            connection(IphoneDescriptorFixtures.carPlayRawDescriptors()),
        )!!

        assertSame(listed, IphoneCarPlayConfigurationApi19.usbMuxInterface(selection, device(listed)))
    }

    @Test
    fun usbMuxInterfaceIsMaterializedFromDescriptorsWhenTheListPredatesTheSwitch() {
        val selection = IphoneCarPlayConfigurationApi19.find(
            connection(IphoneDescriptorFixtures.carPlayRawDescriptors()),
        )!!

        val usbMux = IphoneCarPlayConfigurationApi19.usbMuxInterface(selection, device())

        assertNotNull(usbMux)
        usbMux!!
        assertEquals(IphoneDescriptorFixtures.USBMUX_INTERFACE_ID, usbMux.id)
        assertEquals(0xff, usbMux.interfaceClass)
        assertEquals(0xfe, usbMux.interfaceSubclass)
        assertEquals(0x02, usbMux.interfaceProtocol)
        val endpoints = IphoneCarPlayConfiguration.usbMuxEndpoints(usbMux)
        assertNotNull(endpoints)
        assertEquals(0x04, endpoints!!.first.address)
        assertEquals(0x85, endpoints.second.address)
    }

    @Test
    fun claimableInterfacesMergesTheFlatListAndTheChosenConfiguration() {
        val listed = usbInterface(9, 0x08, 0x06, 0x50)
        val selection = IphoneCarPlayConfigurationApi19.find(
            connection(IphoneDescriptorFixtures.carPlayRawDescriptors()),
        )!!

        val claimable = IphoneCarPlayConfigurationApi19.claimableInterfaces(device(listed), selection)

        assertSame(listed, claimable[9])
        assertEquals(
            setOf(9, IphoneDescriptorFixtures.USBMUX_INTERFACE_ID,
                IphoneDescriptorFixtures.NCM_CONTROL_INTERFACE_ID,
                IphoneDescriptorFixtures.NCM_DATA_INTERFACE_ID,
                IphoneDescriptorFixtures.APPLE_ETHERNET_INTERFACE_ID),
            claimable.keys,
        )
    }

    @Test
    fun describeAllListsEveryParsedConfiguration() {
        val described = IphoneCarPlayConfigurationApi19.describeAll(
            connection(IphoneDescriptorFixtures.carPlayRawDescriptors()),
        )

        assertEquals(2, described.size)
        assertTrue(described[0].startsWith("1["))
        assertTrue(described[1].startsWith("4["))
        assertTrue(described[1].contains("ff.fd.1"))
    }

    private fun connection(raw: ByteArray?): UsbDeviceConnection {
        val connection = Mockito.mock(UsbDeviceConnection::class.java)
        Mockito.`when`(connection.rawDescriptors).thenReturn(raw)
        return connection
    }

    private fun endpoint(address: Int): UsbEndpoint =
        ReflectionHelpers.callConstructor(
            UsbEndpoint::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, address),
            ClassParameter.from(Int::class.javaPrimitiveType, 0x02),
            ClassParameter.from(Int::class.javaPrimitiveType, 512),
            ClassParameter.from(Int::class.javaPrimitiveType, 0),
        )

    private fun usbInterface(id: Int, interfaceClass: Int, subclass: Int, protocol: Int, vararg endpoints: UsbEndpoint): UsbInterface {
        // The SDK 28 sandbox shape: alternate setting and name are constructor arguments and
        // endpoints move to setEndpoints; Api19UsbFactory covers the API 19 shape at runtime.
        val usbInterface = ReflectionHelpers.callConstructor<UsbInterface>(
            UsbInterface::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, id),
            ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ClassParameter.from(String::class.java, null),
            ClassParameter.from(Int::class.javaPrimitiveType, interfaceClass),
            ClassParameter.from(Int::class.javaPrimitiveType, subclass),
            ClassParameter.from(Int::class.javaPrimitiveType, protocol),
        )
        UsbInterface::class.java.getMethod("setEndpoints", Array<Parcelable>::class.java)
            .invoke(usbInterface, endpoints as Any)
        return usbInterface
    }

    private fun device(vararg interfaces: UsbInterface): UsbDevice {
        val configuration = ReflectionHelpers.callConstructor<android.hardware.usb.UsbConfiguration>(
            android.hardware.usb.UsbConfiguration::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, 1),
            ClassParameter.from(String::class.java, null),
            ClassParameter.from(Int::class.javaPrimitiveType, 0x80),
            ClassParameter.from(Int::class.javaPrimitiveType, 250),
        )
        android.hardware.usb.UsbConfiguration::class.java
            .getMethod("setInterfaces", Array<Parcelable>::class.java)
            .invoke(configuration, interfaces as Any)
        val device = ReflectionHelpers.callConstructor<UsbDevice>(
            UsbDevice::class.java,
            ClassParameter.from(String::class.java, "/dev/bus/usb/001/002"),
            ClassParameter.from(Int::class.javaPrimitiveType, 0x05ac),
            ClassParameter.from(Int::class.javaPrimitiveType, 0x12a8),
            ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ClassParameter.from(String::class.java, "Apple Inc."),
            ClassParameter.from(String::class.java, "iPhone"),
            ClassParameter.from(String::class.java, "7.0"),
            ClassParameter.from(String::class.java, "serial"),
        )
        UsbDevice::class.java.getMethod("setConfigurations", Array<Parcelable>::class.java)
            .invoke(device, arrayOf(configuration) as Any)
        return device
    }
}
