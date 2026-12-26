package com.shilapi.xcertplay.transport

import android.app.PendingIntent
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class Ticket04TransportHardeningTest {

    @Test
    fun ch341TransferRespectsClearHaltOnFailureFalse() {
        val connection = mock(UsbDeviceConnection::class.java)
        val usbInterface = mock(UsbInterface::class.java)
        val inEndpoint = mock(UsbEndpoint::class.java)
        val outEndpoint = mock(UsbEndpoint::class.java)
        `when`(connection.bulkTransfer(any(), any(), anyInt(), anyInt())).thenReturn(-1)
        val session = Ch341UsbSession(connection, usbInterface, inEndpoint, outEndpoint)
        val transfer = Ch341UsbSession::class.java.getDeclaredMethod(
            "transfer",
            UsbEndpoint::class.java,
            ByteArray::class.java,
            Int::class.javaPrimitiveType,
            String::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        try {
            transfer.invoke(session, inEndpoint, ByteArray(4), 100, "read", false)
            fail("Expected DeviceUnavailable")
        } catch (error: java.lang.reflect.InvocationTargetException) {
            assertTrue(error.cause is I2cTransportException.DeviceUnavailable)
        }
        verify(connection, never()).controlTransfer(anyInt(), anyInt(), anyInt(), anyInt(), any(), anyInt(), anyInt())
    }

    @Test
    fun ncmReadHostMacHandlesNullRawDescriptors() {
        val connection = mock(UsbDeviceConnection::class.java)
        `when`(connection.rawDescriptors).thenReturn(null)
        val method = NcmUsbBridge.Companion::class.java.getDeclaredMethod(
            "readNcmHostMac",
            UsbDeviceConnection::class.java,
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        assertNull(method.invoke(NcmUsbBridge.Companion, connection, 0))
    }

    @Test
    fun usbMuxDuplicateSynAckPreservesSequenceAndEnforcesReceiveBound() {
        val host = mock(Iap2UsbMuxHost::class.java)
        val conn = Iap2UsbMuxTcpConnection(host, 1234, 62078)
        val seqField = Iap2UsbMuxTcpConnection::class.java.getDeclaredField("nextSequence").apply { isAccessible = true }
        val ackField = Iap2UsbMuxTcpConnection::class.java.getDeclaredField("nextAcknowledgement").apply { isAccessible = true }

        // Initial SYN+ACK advances sequence by 1 and sets ack = seq + 1.
        conn.onPacket(flags = 0x12, sequence = 100, payload = ByteArray(0))
        assertEquals(1, seqField.getInt(conn))
        assertEquals(101, ackField.getInt(conn))

        // Duplicate SYN+ACK must NOT advance nextSequence or reset nextAcknowledgement.
        conn.onPacket(flags = 0x12, sequence = 100, payload = ByteArray(0))
        assertEquals(1, seqField.getInt(conn))
        assertEquals(101, ackField.getInt(conn))

        // Exceeding 4 MiB receive bound closes and fails cleanly instead of buffering unboundedly.
        conn.onPacket(flags = 0x10, sequence = 101, payload = ByteArray(4 * 1024 * 1024 + 1))
        try {
            conn.recv(16, 100)
            fail("Expected DeviceUnavailable on receive overflow")
        } catch (_: IphoneUsbException.DeviceUnavailable) {
            // Expected
        }
    }

    @Test
    @Config(sdk = [23, 29])
    fun permissionPendingIntentUsesZeroExtraFlagsBelowApi31() {
        val app = RuntimeEnvironment.getApplication()
        val usbManager = app.getSystemService(UsbManager::class.java)
        val ch341 = Ch341UsbHost(app, usbManager, Ch341DeviceMatcher(listOf(UsbDeviceId(0x1a86, 0x5512))))
        val iphone = IphoneUsbHost(app, usbManager, IphoneUsbMatcher.appleVendor())
        val chPi = Ch341UsbHost::class.java.getDeclaredMethod("permissionPendingIntent")
            .apply { isAccessible = true }.invoke(ch341) as PendingIntent
        val ipPi = IphoneUsbHost::class.java.getDeclaredMethod("permissionPendingIntent")
            .apply { isAccessible = true }.invoke(iphone) as PendingIntent
        assertEquals(PendingIntent.FLAG_UPDATE_CURRENT, shadowOf(chPi).flags)
        assertEquals(PendingIntent.FLAG_UPDATE_CURRENT, shadowOf(ipPi).flags)
    }

    @Test
    @Config(sdk = [31])
    fun permissionPendingIntentUsesFlagMutableOnApi31Plus() {
        val app = RuntimeEnvironment.getApplication()
        val usbManager = app.getSystemService(UsbManager::class.java)
        val ch341 = Ch341UsbHost(app, usbManager, Ch341DeviceMatcher(listOf(UsbDeviceId(0x1a86, 0x5512))))
        val iphone = IphoneUsbHost(app, usbManager, IphoneUsbMatcher.appleVendor())
        val chPi = Ch341UsbHost::class.java.getDeclaredMethod("permissionPendingIntent")
            .apply { isAccessible = true }.invoke(ch341) as PendingIntent
        val ipPi = IphoneUsbHost::class.java.getDeclaredMethod("permissionPendingIntent")
            .apply { isAccessible = true }.invoke(iphone) as PendingIntent
        val expected = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        assertEquals(expected, shadowOf(chPi).flags)
        assertEquals(expected, shadowOf(ipPi).flags)
    }
}
