package com.shilapi.niplay.ntda3

import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HsaeVrListenerBinderTest {

    private interface FakeVrListener : IInterface {
        fun onVrState(state: Int)
        fun syncVrState(state: Int)
    }

    @Test
    fun newVrListenerProxyReturnsStableRealBinderAndHandlesAllSevenTransactions() {
        val states = mutableListOf<Int>()
        val listener = HsaeAutosdk.newVrListenerProxy(
            classLoader = FakeVrListener::class.java.classLoader!!,
            listenerClass = FakeVrListener::class.java,
            label = "TestVrListener",
            onVrState = states::add,
        ) as FakeVrListener

        val firstBinder = listener.asBinder()
        val secondBinder = listener.asBinder()
        assertNotNull(firstBinder)
        assertSame(firstBinder, secondBinder)

        // INTERFACE_TRANSACTION writes the exact AIDL descriptor.
        val ifaceData = Parcel.obtain()
        val ifaceReply = Parcel.obtain()
        try {
            assertTrue(firstBinder.transact(IBinder.INTERFACE_TRANSACTION, ifaceData, ifaceReply, 0))
            ifaceReply.setDataPosition(0)
            assertEquals(HsaeAutosdk.VR_LISTENER_DESCRIPTOR, ifaceReply.readString())
        } finally {
            ifaceData.recycle()
            ifaceReply.recycle()
        }

        // Codes 1, 2, 6 take an int; codes 3, 4 take no payload.
        for (code in listOf(
            HsaeAutosdk.TX_ON_PROGRESS,
            HsaeAutosdk.TX_ON_VR_ITEM_SELECTED,
            HsaeAutosdk.TX_ON_SR_STATE,
        )) {
            transactInt(firstBinder, code, 42)
        }
        for (code in listOf(HsaeAutosdk.TX_ON_VR_PAGE_UP, HsaeAutosdk.TX_ON_VR_PAGE_DOWN)) {
            transactVoid(firstBinder, code)
        }
        assertTrue(states.isEmpty())

        // Codes 5 (onVrState) and 7 (syncVrState) are routed independently; null onSyncVrState drops 7 cleanly.
        val syncStates = mutableListOf<Int>()
        val vrOnlyStates = mutableListOf<Int>()
        val vrOnlyListener = HsaeAutosdk.newVrListenerProxy(
            classLoader = FakeVrListener::class.java.classLoader!!,
            listenerClass = FakeVrListener::class.java,
            label = "VrOnlyListener",
            onVrState = vrOnlyStates::add,
        ) as FakeVrListener
        transactInt(vrOnlyListener.asBinder(), HsaeAutosdk.TX_SYNC_VR_STATE, 1)
        assertTrue(vrOnlyStates.isEmpty())
        transactInt(vrOnlyListener.asBinder(), HsaeAutosdk.TX_ON_VR_STATE, 1)
        assertEquals(listOf(1), vrOnlyStates)

        val splitStates = mutableListOf<Int>()
        val splitListener = HsaeAutosdk.newVrListenerProxy(
            classLoader = FakeVrListener::class.java.classLoader!!,
            listenerClass = FakeVrListener::class.java,
            label = "SplitVrListener",
            onVrState = splitStates::add,
            onSyncVrState = syncStates::add,
        ) as FakeVrListener
        transactInt(splitListener.asBinder(), HsaeAutosdk.TX_ON_VR_STATE, HsaeVoiceKeyHandoff.VR_STATE_ACTIVE)
        transactInt(splitListener.asBinder(), HsaeAutosdk.TX_SYNC_VR_STATE, HsaeVoiceKeyHandoff.VR_STATE_IDLE)
        assertEquals(listOf(HsaeVoiceKeyHandoff.VR_STATE_ACTIVE), splitStates)
        assertEquals(listOf(HsaeVoiceKeyHandoff.VR_STATE_IDLE), syncStates)

        // Direct in-process invocation continues to work for JVM fakes.
        listener.onVrState(1)
        listener.syncVrState(2)
        assertEquals(listOf(1), states)
        splitListener.syncVrState(9)
        assertEquals(listOf(HsaeVoiceKeyHandoff.VR_STATE_IDLE, 9), syncStates)

        // Object semantics stay identity-based.
        assertEquals(listener, listener)
        assertEquals(System.identityHashCode(listener), listener.hashCode())
        assertTrue(listener.toString().startsWith("TestVrListener@"))
    }

    @Test
    fun dismissVendorVrPrefersStopSrViewThenFallsBackToStopVrThenHideVr() {
        val stopSrOnly = object {
            var stopSrViewCalls = 0
            @Suppress("unused")
            fun stopSrView() {
                stopSrViewCalls++
            }
            @Suppress("unused")
            fun stopVR() {
                error("stopVR must not be called when stopSrView exists")
            }
        }
        val stopVrOnly = object {
            var stopVrCalls = 0
            @Suppress("unused")
            fun stopVR() {
                stopVrCalls++
            }
            @Suppress("unused")
            fun hideVR() {
                error("hideVR must not be called when stopVR exists")
            }
        }
        val hideVrOnly = object {
            var hideVrCalls = 0
            @Suppress("unused")
            fun hideVR() {
                hideVrCalls++
            }
        }

        class ExposedHandoff : HsaeVoiceKeyHandoff(
            classLoader = ClassLoader.getSystemClassLoader(),
            onDiagnostic = {},
            isCarPlayActive = { true },
            onVoiceKeyPressed = {},
        ) {
            fun callDismiss(fakeProxy: Any): String {
                val field = HsaeVoiceKeyHandoff::class.java.getDeclaredField("voiceProxy")
                field.isAccessible = true
                field.set(this, fakeProxy)
                return dismissVendorVr()
            }
        }

        val handoff = ExposedHandoff()
        assertEquals("stopSrView", handoff.callDismiss(stopSrOnly))
        assertEquals(1, stopSrOnly.stopSrViewCalls)

        assertEquals("stopVR", handoff.callDismiss(stopVrOnly))
        assertEquals(1, stopVrOnly.stopVrCalls)

        assertEquals("hideVR", handoff.callDismiss(hideVrOnly))
        assertEquals(1, hideVrOnly.hideVrCalls)
    }

    private fun transactInt(binder: IBinder, code: Int, value: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(HsaeAutosdk.VR_LISTENER_DESCRIPTOR)
            data.writeInt(value)
            assertTrue(binder.transact(code, data, reply, 0))
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun transactVoid(binder: IBinder, code: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(HsaeAutosdk.VR_LISTENER_DESCRIPTOR)
            assertTrue(binder.transact(code, data, reply, 0))
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
