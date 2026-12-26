package com.shilapi.xcertplay.network

import android.net.wifi.p2p.WifiP2pGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class WifiP2pGroupInterfaceTest {
    @Test
    fun missingModernGetterReadsTheGroupOwnedApi19Field() {
        val group = mock(WifiP2pGroup::class.java)
        `when`(group.getInterface()).thenThrow(NoSuchMethodError())
        setInterfaceField(group, "p2p0")

        assertEquals("p2p0", legacyGroupInterface(group))
    }

    @Test
    fun availableModernGetterRemainsAuthoritative() {
        val group = mock(WifiP2pGroup::class.java)
        `when`(group.getInterface()).thenReturn(null)
        setInterfaceField(group, "p2p-stale")

        assertNull(legacyGroupInterface(group))

        `when`(group.getInterface()).thenReturn("p2p-modern")
        assertEquals("p2p-modern", legacyGroupInterface(group))
    }

    private fun setInterfaceField(group: WifiP2pGroup, value: String) {
        WifiP2pGroup::class.java.getDeclaredField("mInterface").apply { isAccessible = true }.set(group, value)
    }
}
