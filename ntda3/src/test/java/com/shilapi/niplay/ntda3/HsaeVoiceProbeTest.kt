package com.shilapi.niplay.ntda3

import android.os.IInterface
import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HsaeVoiceProbeTest {

    @Test
    fun probeFailureIsLoudAndReturnsFalse() {
        val diagnostics = mutableListOf<String>()
        // The system class loader has no autosdk classes, so the probe must fail loudly.
        val probe = HsaeVoiceProbe(ClassLoader.getSystemClassLoader(), diagnostics::add)

        val started = probe.start()

        assertFalse(started)
        assertTrue(diagnostics.single().startsWith("Vendor VR probe unavailable: "))
    }

    @Test
    fun vrStateChangesProduceExactlyOneDiagnosticPerChange() {
        val diagnostics = mutableListOf<String>()
        val probe = HsaeVoiceProbe(ClassLoader.getSystemClassLoader(), diagnostics::add)

        probe.onVrStateChanged(1)
        probe.onVrStateChanged(1)
        probe.onVrStateChanged(0)

        assertEquals(2, diagnostics.size)
        assertTrue(diagnostics[0].contains("Vendor VR state"))
        assertTrue(diagnostics[0].endsWith("1"))
        assertTrue(diagnostics[1].endsWith("0"))
    }

    @Test
    fun probeCanOnlyTouchRegistrationMethodsNeverVrControl() {
        // Read-only by construction: this pins that nobody adds startVR/stopVR/hideVR to
        // the probe without this test going red.
        assertEquals(setOf("setVRListener", "resetVRListener"), HsaeVoiceProbe.TOUCHED_VENDOR_METHODS)
    }

    private interface FakeVrListener : IInterface {
        fun onVrState(state: Int)
    }

    @Test
    fun vrListenerBinderDeliversOnVrStateAndSyncVrStateParcels() {
        val diagnostics = mutableListOf<String>()
        val probe = HsaeVoiceProbe(ClassLoader.getSystemClassLoader(), diagnostics::add)
        val listener = HsaeAutosdk.newVrListenerProxy(
            classLoader = FakeVrListener::class.java.classLoader!!,
            listenerClass = FakeVrListener::class.java,
            label = "HsaeVoiceProbeListener",
            onVrState = probe::onVrStateChanged,
            onSyncVrState = probe::onVrStateChanged,
        ) as FakeVrListener

        val binder = listener.asBinder()
        assertNotNull(binder)
        for ((tx, state) in listOf(
            HsaeAutosdk.TX_ON_VR_STATE to 1,
            HsaeAutosdk.TX_SYNC_VR_STATE to 2,
        )) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(HsaeAutosdk.VR_LISTENER_DESCRIPTOR)
                data.writeInt(state)
                assertTrue(binder.transact(tx, data, reply, 0))
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
        assertEquals(2, diagnostics.size)
        assertTrue(diagnostics[0].endsWith("1"))
        assertTrue(diagnostics[1].endsWith("2"))

        // After close(), late in-flight Binder callbacks must be ignored.
        probe.close()
        probe.onVrStateChanged(1)
        assertEquals(2, diagnostics.size)
    }
}
