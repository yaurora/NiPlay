package com.shilapi.ntda3usb

import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileDescriptor

class UsbDeviceModeTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun udcFile(content: String?): File {
        val file = File(temp.root, "ci_hdrc_state")
        if (content != null) file.writeText(content) else file.delete()
        return file
    }

    private fun hostBusDir(present: Boolean): File {
        val dir = File(temp.root, "usb2")
        if (present) dir.mkdirs() else dir.deleteRecursively()
        return dir
    }

    @Test
    fun peripheralStatesIncludingDefaultClassifyAsDeviceActiveAndNeverToggle() {
        val states = listOf("powered", "attached", "default", "addressed", "configured", "suspended")
        for (state in states) {
            var toggles = 0
            val result = UsbDeviceMode.ensureDeviceMode(
                udcStateFile = udcFile("$state\n"),
                hostBusDir = hostBusDir(present = false),
                toggle = { toggles++; Result.success(Unit) },
            )
            assertEquals(UsbPortRole.DEVICE_ACTIVE, result.roleBefore)
            assertEquals(UsbPortRole.DEVICE_ACTIVE, result.roleAfter)
            assertFalse(result.toggled)
            assertTrue(result.verified)
            assertEquals(0, toggles)
        }
    }

    @Test
    fun notAttachedWithoutUsb2HostBusIsDeviceUnattachedAndNeverToggles() {
        var toggles = 0
        val result = UsbDeviceMode.ensureDeviceMode(
            udcStateFile = udcFile("not attached\n"),
            hostBusDir = hostBusDir(present = false),
            toggle = { toggles++; Result.success(Unit) },
        )

        assertEquals(UsbPortRole.DEVICE_UNATTACHED, result.roleBefore)
        assertEquals(UsbPortRole.DEVICE_UNATTACHED, result.roleAfter)
        assertFalse(result.toggled)
        assertTrue(result.verified)
        assertEquals(0, toggles)
    }

    @Test
    fun absentDiagnoseBinderReturnsToggledFalseSoBootServiceRetries() {
        val result = UsbDeviceMode.ensureDeviceMode(
            udcStateFile = udcFile("not attached\n"),
            hostBusDir = hostBusDir(present = true),
            toggle = { UsbDeviceMode.toggleUsbMode(serviceFinder = { null }) },
        )
        assertEquals(UsbPortRole.HOST, result.roleBefore)
        assertFalse(result.toggled)
        assertFalse(result.verified)
        assertTrue(result.detail.contains("not published"))
    }

    @Test
    fun unreadableOrUnknownUdcStateClassifiesAsIndeterminateAndRefusesLoudly() {
        var toggles = 0
        val missingResult = UsbDeviceMode.ensureDeviceMode(
            udcStateFile = udcFile(null),
            hostBusDir = hostBusDir(present = true),
            toggle = { toggles++; Result.success(Unit) },
        )
        assertEquals(UsbPortRole.INDETERMINATE, missingResult.roleBefore)
        assertFalse(missingResult.toggled)
        assertFalse(missingResult.verified)
        assertEquals(0, toggles)

        val unknownResult = UsbDeviceMode.ensureDeviceMode(
            udcStateFile = udcFile("mystery\n"),
            hostBusDir = hostBusDir(present = true),
            toggle = { toggles++; Result.success(Unit) },
        )
        assertEquals(UsbPortRole.INDETERMINATE, unknownResult.roleBefore)
        assertFalse(unknownResult.toggled)
        assertFalse(unknownResult.verified)
        assertEquals(0, toggles)
    }

    @Test
    fun hostRoleTogglesOnceAndVerifiesTransitionOutOfHost() {
        val udc = udcFile("not attached\n")
        val usb2 = hostBusDir(present = true)
        var toggles = 0
        var polls = 0
        var now = 0L

        val result = UsbDeviceMode.ensureDeviceMode(
            udcStateFile = udc,
            hostBusDir = usb2,
            toggle = {
                toggles++
                // Transition completes on the 2nd post-toggle poll.
                Result.success(Unit)
            },
            timeoutMillis = 2_000L,
            pollMillis = 100L,
            sleep = { dt ->
                now += dt
                polls++
                if (polls >= 2) {
                    usb2.deleteRecursively()
                    udc.writeText("configured\n")
                }
            },
            nowMillis = { now },
        )

        assertEquals(UsbPortRole.HOST, result.roleBefore)
        assertEquals(UsbPortRole.DEVICE_ACTIVE, result.roleAfter)
        assertTrue(result.toggled)
        assertTrue(result.verified)
        assertEquals(1, toggles)
    }

    @Test
    fun hostTimeoutAfterToggleReportsUnverifiedWithoutSecondToggle() {
        val udc = udcFile("not attached\n")
        val usb2 = hostBusDir(present = true)
        var toggles = 0
        var now = 0L

        val result = UsbDeviceMode.ensureDeviceMode(
            udcStateFile = udc,
            hostBusDir = usb2,
            toggle = {
                toggles++
                Result.success(Unit)
            },
            timeoutMillis = 500L,
            pollMillis = 100L,
            sleep = { dt -> now += dt },
            nowMillis = { now },
        )

        assertEquals(UsbPortRole.HOST, result.roleBefore)
        assertEquals(UsbPortRole.HOST, result.roleAfter)
        assertTrue(result.toggled)
        assertFalse(result.verified)
        assertEquals(1, toggles)
    }

    @Test
    fun toggleFailureMarksToggledTrueToPreventBlindRetry() {
        val udc = udcFile("not attached\n")
        val usb2 = hostBusDir(present = true)
        val result = UsbDeviceMode.ensureDeviceMode(
            udcStateFile = udc,
            hostBusDir = usb2,
            toggle = { Result.failure(IllegalStateException("binder timeout")) },
        )

        assertTrue(result.toggled)
        assertFalse(result.verified)
        assertEquals("binder timeout", result.detail)
    }

    @Test
    fun toggleUsbModeInvokesInjectedDiagnoseStubAndFailsWhenBinderMissing() {
        val missingBinderResult = UsbDeviceMode.toggleUsbMode(
            serviceFinder = { null },
            stubClassProvider = { FakeDiagnoseStub::class.java },
        )
        assertTrue(missingBinderResult.isFailure)

        FakeDiagnoseStub.lastCommand = -1
        val fakeBinder = FakeBinder()
        val okResult = UsbDeviceMode.toggleUsbMode(
            serviceFinder = { fakeBinder },
            stubClassProvider = { FakeDiagnoseStub::class.java },
        )
        assertTrue(okResult.isSuccess)
        assertEquals(0, FakeDiagnoseStub.lastCommand)
    }

    object FakeDiagnoseStub {
        var lastCommand: Int = -1

        @JvmStatic
        @Suppress("unused")
        fun asInterface(binder: IBinder): FakeDiagnose = FakeDiagnose()
    }

    class FakeDiagnose {
        @Suppress("unused")
        fun usbDiagnose(command: Int) {
            FakeDiagnoseStub.lastCommand = command
        }
    }

    private class FakeBinder : IBinder {
        override fun getInterfaceDescriptor(): String? = null
        override fun pingBinder(): Boolean = true
        override fun isBinderAlive(): Boolean = true
        override fun queryLocalInterface(descriptor: String): IInterface? = null
        override fun dump(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = false
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = Unit
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = false
    }
}
