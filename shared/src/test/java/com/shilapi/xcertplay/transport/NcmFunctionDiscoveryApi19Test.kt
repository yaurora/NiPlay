package com.shilapi.xcertplay.transport

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.Parcelable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * The API 19 NCM discovery path over the flat active interface list. Robolectric has no SDK 19
 * sandbox, so the framework objects are built through the same public constructors the P360
 * framework still has (which is exactly what [Api19UsbFactory] materializes at runtime).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class NcmFunctionDiscoveryApi19Test {

    @Test
    fun activeDataSettingWithBulkEndpointsIsUsedDirectly() {
        val control = usbInterface(
            IphoneDescriptorFixtures.NCM_CONTROL_INTERFACE_ID,
            NcmFunctionDiscovery.CONTROL_CLASS, 0x0d,
            endpoint(0x83, attributes = 0x03, maxPacketSize = 64),
        )
        val data = usbInterface(IphoneDescriptorFixtures.NCM_DATA_INTERFACE_ID, 0x0a, 0, endpoint(0x81), endpoint(0x02))

        val function = NcmFunctionDiscovery.findApi19(device(control, data)) {
            throw AssertionError("raw descriptors must not be read when the active setting has bulk endpoints")
        }

        assertNotNull(function)
        function!!
        assertFalse(function.requiresDataAlternateSwitch)
        assertSame(data, function.data)
        assertEquals(0x81, function.bulkIn.address)
        assertEquals(0x02, function.bulkOut.address)
        assertEquals(0x83, function.statusIn?.address)
    }

    @Test
    fun emptyDataSettingTakesTheBulkPairFromAlternateSettingOne() {
        val control = usbInterface(
            IphoneDescriptorFixtures.NCM_CONTROL_INTERFACE_ID,
            NcmFunctionDiscovery.CONTROL_CLASS, 0x0d,
            endpoint(0x83, attributes = 0x03, maxPacketSize = 64),
        )
        val data = usbInterface(IphoneDescriptorFixtures.NCM_DATA_INTERFACE_ID, 0x0a, 0)

        val function = NcmFunctionDiscovery.findApi19(device(control, data)) {
            IphoneDescriptorFixtures.carPlayRawDescriptors()
        }

        assertNotNull(function)
        function!!
        assertTrue(function.requiresDataAlternateSwitch)
        assertEquals(IphoneDescriptorFixtures.NCM_DATA_INTERFACE_ID, function.data.id)
        assertEquals(0x81, function.bulkIn.address)
        assertEquals(0x02, function.bulkOut.address)
        assertEquals(0x02, function.bulkIn.type)
        assertEquals(0x80, function.bulkIn.direction)
        assertEquals(0x83, function.statusIn?.address)
    }

    @Test
    fun deviceSnapshotPredatingTheConfigurationSwitchDiscoversFromRawDescriptors() {
        // The flat list still shows the old configuration after the ioctl switch (#518):
        // nothing CarPlay-shaped is listed, so the whole function comes from the descriptors.
        val function = NcmFunctionDiscovery.findApi19(device()) {
            IphoneDescriptorFixtures.carPlayRawDescriptors()
        }

        assertNotNull(function)
        function!!
        assertTrue(function.requiresDataAlternateSwitch)
        assertEquals(IphoneDescriptorFixtures.NCM_CONTROL_INTERFACE_ID, function.control.id)
        assertEquals(IphoneDescriptorFixtures.NCM_DATA_INTERFACE_ID, function.data.id)
        assertEquals(0x81, function.bulkIn.address)
        assertEquals(0x02, function.bulkOut.address)
        assertEquals(0x83, function.statusIn?.address)
    }

    @Test
    fun returnsNullWithoutAnNcmFunctionAnywhere() {
        val usbMux = usbInterface(IphoneDescriptorFixtures.USBMUX_INTERFACE_ID, 0xff, 0xfe, endpoint(0x04), endpoint(0x85))

        assertNull(
            NcmFunctionDiscovery.findApi19(device(usbMux)) {
                IphoneDescriptorFixtures.usbMuxOnlyRawDescriptors()
            },
        )
    }

    @Test
    fun returnsNullWhenTheDescriptorsCarryNoBulkDataAlternateSetting() {
        val control = usbInterface(IphoneDescriptorFixtures.NCM_CONTROL_INTERFACE_ID, NcmFunctionDiscovery.CONTROL_CLASS, 0x0d)
        val data = usbInterface(IphoneDescriptorFixtures.NCM_DATA_INTERFACE_ID, 0x0a, 0)
        val raw = IphoneDescriptorFixtures.deviceDescriptor() +
            IphoneDescriptorFixtures.configuration(
                IphoneDescriptorFixtures.CARPLAY_CONFIGURATION_VALUE,
                IphoneDescriptorFixtures.usbMux(),
                IphoneDescriptorFixtures.ncmControl(),
                IphoneDescriptorFixtures.ncmDataWithoutBulkAlternate(),
                IphoneDescriptorFixtures.appleEthernet(),
            )

        assertNull(NcmFunctionDiscovery.findApi19(device(control, data)) { raw })
    }

    private fun endpoint(address: Int, attributes: Int = 0x02, maxPacketSize: Int = 512): UsbEndpoint =
        ReflectionHelpers.callConstructor(
            UsbEndpoint::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, address),
            ClassParameter.from(Int::class.javaPrimitiveType, attributes),
            ClassParameter.from(Int::class.javaPrimitiveType, maxPacketSize),
            ClassParameter.from(Int::class.javaPrimitiveType, 0),
        )

    private fun usbInterface(id: Int, interfaceClass: Int, subclass: Int, vararg endpoints: UsbEndpoint): UsbInterface {
        // The SDK 28 sandbox shape: alternate setting and name are constructor arguments and
        // endpoints move to setEndpoints; Api19UsbFactory covers the API 19 shape at runtime.
        val usbInterface = ReflectionHelpers.callConstructor<UsbInterface>(
            UsbInterface::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, id),
            ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ClassParameter.from(String::class.java, null),
            ClassParameter.from(Int::class.javaPrimitiveType, interfaceClass),
            ClassParameter.from(Int::class.javaPrimitiveType, subclass),
            ClassParameter.from(Int::class.javaPrimitiveType, 0),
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
