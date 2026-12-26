package com.shilapi.xcertplay.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbConfigurationDescriptorParserTest {
    @Test
    fun parsesEveryConfigurationInTheBlob() {
        val configurations = UsbConfigurationDescriptorParser.parse(IphoneDescriptorFixtures.carPlayRawDescriptors())

        assertEquals(
            listOf(
                IphoneDescriptorFixtures.INITIAL_CONFIGURATION_VALUE,
                IphoneDescriptorFixtures.CARPLAY_CONFIGURATION_VALUE,
            ),
            configurations.map { it.id },
        )
        assertEquals(1, configurations[0].interfaces.size)
        // USBMUX, NCM control, NCM data alt 0, NCM data alt 1, Apple Ethernet.
        assertEquals(5, configurations[1].interfaces.size)
    }

    @Test
    fun parsesInterfaceAndEndpointFields() {
        val configurations = UsbConfigurationDescriptorParser.parse(IphoneDescriptorFixtures.carPlayRawDescriptors())
        val carPlay = configurations.single { it.id == IphoneDescriptorFixtures.CARPLAY_CONFIGURATION_VALUE }

        val usbMux = carPlay.usbMuxInterface()
        assertNotNull(usbMux)
        usbMux!!
        assertEquals(IphoneDescriptorFixtures.USBMUX_INTERFACE_ID, usbMux.id)
        assertEquals(0, usbMux.alternateSetting)
        assertEquals(0xff, usbMux.interfaceClass)
        assertEquals(0xfe, usbMux.interfaceSubclass)
        assertEquals(0x02, usbMux.interfaceProtocol)
        assertEquals(listOf(0x04, 0x85), usbMux.endpoints.map { it.address })
        assertEquals(0x00, usbMux.endpoints[0].direction)
        assertEquals(0x80, usbMux.endpoints[1].direction)
        assertEquals(0x02, usbMux.endpoints[0].type)
        assertEquals(512, usbMux.endpoints[0].maxPacketSize)

        val dataAlternate = carPlay.interfaces.single {
            it.interfaceClass == NcmFunctionDiscovery.DATA_CLASS &&
                it.alternateSetting == NcmFunctionDiscovery.DATA_ALTERNATE_SETTING
        }
        assertEquals(listOf(0x02, 0x81), dataAlternate.endpoints.map { it.address })

        val control = carPlay.interfaces.single { it.interfaceClass == NcmFunctionDiscovery.CONTROL_CLASS }
        assertEquals(0x0d, control.interfaceSubclass)
        assertEquals(0x03, control.endpoints.single().type)
        assertEquals(8, control.endpoints.single().interval)
    }

    @Test
    fun skipsCdcFunctionalDescriptors() {
        val configurations = UsbConfigurationDescriptorParser.parse(IphoneDescriptorFixtures.carPlayRawDescriptors())
        val carPlay = configurations.single { it.id == IphoneDescriptorFixtures.CARPLAY_CONFIGURATION_VALUE }

        // The functional descriptor between control interface and its endpoint is not an interface.
        assertTrue(carPlay.interfaces.none { it.interfaceClass == 0x24 })
        assertEquals(1, carPlay.interfaces.single { it.id == IphoneDescriptorFixtures.NCM_CONTROL_INTERFACE_ID }.endpoints.size)
    }

    @Test
    fun selectionPrefersTheConfigurationWithAppleEthernet() {
        val selected = UsbConfigurationDescriptorParser.selectCarPlayConfiguration(
            UsbConfigurationDescriptorParser.parse(IphoneDescriptorFixtures.carPlayRawDescriptorsWithEthernetSecond()),
        )

        assertEquals(5, selected?.id)
    }

    @Test
    fun selectionFallsBackToUsbMuxPlusNcmWithoutAppleEthernet() {
        val raw = IphoneDescriptorFixtures.deviceDescriptor() +
            IphoneDescriptorFixtures.configuration(
                IphoneDescriptorFixtures.CARPLAY_CONFIGURATION_VALUE,
                IphoneDescriptorFixtures.usbMux(),
                IphoneDescriptorFixtures.ncmControl(),
                IphoneDescriptorFixtures.ncmData(),
            )
        val selected = UsbConfigurationDescriptorParser.selectCarPlayConfiguration(
            UsbConfigurationDescriptorParser.parse(raw),
        )

        assertEquals(IphoneDescriptorFixtures.CARPLAY_CONFIGURATION_VALUE, selected?.id)
    }

    @Test
    fun selectionReturnsNullWithoutUsbMux() {
        val raw = IphoneDescriptorFixtures.deviceDescriptor() +
            IphoneDescriptorFixtures.configuration(
                IphoneDescriptorFixtures.CARPLAY_CONFIGURATION_VALUE,
                IphoneDescriptorFixtures.ncmControl(),
                IphoneDescriptorFixtures.ncmData(),
                IphoneDescriptorFixtures.appleEthernet(),
            )
        assertNull(
            UsbConfigurationDescriptorParser.selectCarPlayConfiguration(
                UsbConfigurationDescriptorParser.parse(raw),
            ),
        )
    }

    @Test
    fun selectionReturnsNullWithoutNcm() {
        assertNull(
            UsbConfigurationDescriptorParser.selectCarPlayConfiguration(
                UsbConfigurationDescriptorParser.parse(IphoneDescriptorFixtures.usbMuxOnlyRawDescriptors()),
            ),
        )
    }

    @Test
    fun truncatedTrailingDescriptorStopsParsingAndKeepsParsedConfigurations() {
        val truncated = IphoneDescriptorFixtures.carPlayRawDescriptors() +
            IphoneDescriptorFixtures.interfaceDescriptor(9, 0, 0xff, 0xfe, 0x02, 0).copyOf(3)

        val configurations = UsbConfigurationDescriptorParser.parse(truncated)

        assertEquals(2, configurations.size)
    }

    @Test
    fun zeroLengthDescriptorStopsParsingWithoutLooping() {
        val malformed = IphoneDescriptorFixtures.usbMuxOnlyRawDescriptors() + byteArrayOf(0, 0)

        val configurations = UsbConfigurationDescriptorParser.parse(malformed)

        assertEquals(1, configurations.size)
    }

    @Test
    fun emptyInputParsesToNoConfigurations() {
        assertTrue(UsbConfigurationDescriptorParser.parse(ByteArray(0)).isEmpty())
    }

    @Test
    fun describeMatchesTheApi21Shape() {
        val carPlay = UsbConfigurationDescriptorParser.parse(IphoneDescriptorFixtures.carPlayRawDescriptors())
            .single { it.id == IphoneDescriptorFixtures.CARPLAY_CONFIGURATION_VALUE }

        assertEquals(
            "1/0:ff.fe.2x2,2/0:2.d.0x1,3/0:a.0.0x0,3/1:a.0.0x2,4/0:ff.fd.1x2",
            carPlay.describe(),
        )
    }
}
