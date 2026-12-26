package com.shilapi.xcertplay.network

import android.content.Context
import android.content.ContextWrapper
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import java.io.IOException
import java.util.Collections
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23], manifest = Config.NONE)
class WifiP2pLegacyAbortCleanupTest {
    private var savedSdkInt = 23

    @Before
    fun setUp() {
        savedSdkInt = Build.VERSION.SDK_INT
        if (savedSdkInt < Build.VERSION_CODES.Q) {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 19)
        }
    }

    @After
    fun tearDown() {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", savedSdkInt)
    }
    @Test
    fun unidentifiedLegacyOwnedGroupPredicateMatchesOnlyApiUnder29DirectOwner() {
        val manager = newManager(mock(WifiP2pManager::class.java))
        val goDirect = group(isOwner = true, name = "DIRECT-ab-Test")
        val clientDirect = group(isOwner = false, name = "DIRECT-ab-Test")
        val goOther = group(isOwner = true, name = "CustomHotspot")
        val goBlank = group(isOwner = true, name = " ")

        assertTrue(manager.isLegacyUnidentifiedOwnedGroup(goDirect, allowUnidentifiedLegacyOwned = true))
        assertFalse(manager.isLegacyUnidentifiedOwnedGroup(goDirect, allowUnidentifiedLegacyOwned = false))
        assertFalse(manager.isLegacyUnidentifiedOwnedGroup(clientDirect, allowUnidentifiedLegacyOwned = true))
        assertFalse(manager.isLegacyUnidentifiedOwnedGroup(goOther, allowUnidentifiedLegacyOwned = true))
        assertFalse(manager.isLegacyUnidentifiedOwnedGroup(goBlank, allowUnidentifiedLegacyOwned = true))
    }

    @Test
    @Config(sdk = [29], manifest = Config.NONE)
    fun unidentifiedLegacyOwnedGroupPredicateIsDisabledOnApi29AndAbove() {
        val manager = newManager(mock(WifiP2pManager::class.java))
        val goDirect = group(isOwner = true, name = "DIRECT-ab-Test")

        assertFalse(manager.isLegacyUnidentifiedOwnedGroup(goDirect, allowUnidentifiedLegacyOwned = true))
    }

    @Test
    fun cleanupFailedStartOnApi19ReclaimsUnidentifiedDirectGroupAndClearsLegacyChannelWhenCreateSucceeded() {
        val p2pManager = mock(WifiP2pManager::class.java)
        val channel = mock(WifiP2pManager.Channel::class.java)
        val directGroup = group(isOwner = true, name = "DIRECT-xy-Android")
        val diagnostics = Collections.synchronizedList(mutableListOf<String>())
        stubGroupInfoAndRemove(p2pManager, directGroup)
        stubLegacySetChannels(p2pManager)

        val manager = newManager(p2pManager) { diagnostics += it }
        setField(manager, "legacyRestrictionOwned", true)

        val attempt = newAttempt(channel, createSucceeded = true)
        invokeCleanupFailedStart(manager, attempt)

        verify(p2pManager).removeGroup(eq(channel), any())
        assertFalse(getBooleanField(manager, "legacyRestrictionOwned"))
        assertTrue(diagnostics.any { it.contains("legacy channel restriction cleared=true") })
    }

    @Test
    fun cleanupFailedStartSkipsWhenCreateDidNotSucceedOrNotGroupOwner() {
        val p2pManagerNotCreated = mock(WifiP2pManager::class.java)
        val channel1 = mock(WifiP2pManager.Channel::class.java)
        stubGroupInfoAndRemove(p2pManagerNotCreated, group(isOwner = true, name = "DIRECT-xy-Android"))
        stubLegacySetChannels(p2pManagerNotCreated)

        val manager1 = newManager(p2pManagerNotCreated)
        setField(manager1, "legacyRestrictionOwned", true)
        invokeCleanupFailedStart(manager1, newAttempt(channel1, createSucceeded = false))

        verify(p2pManagerNotCreated, never()).removeGroup(any(), any())
        assertTrue(getBooleanField(manager1, "legacyRestrictionOwned"))

        val p2pManagerClient = mock(WifiP2pManager::class.java)
        val channel2 = mock(WifiP2pManager.Channel::class.java)
        stubGroupInfoAndRemove(p2pManagerClient, group(isOwner = false, name = "DIRECT-xy-Android"))
        stubLegacySetChannels(p2pManagerClient)

        val manager2 = newManager(p2pManagerClient)
        setField(manager2, "legacyRestrictionOwned", true)
        invokeCleanupFailedStart(manager2, newAttempt(channel2, createSucceeded = true))

        verify(p2pManagerClient, never()).removeGroup(any(), any())
        assertTrue(getBooleanField(manager2, "legacyRestrictionOwned"))
    }

    @Test
    fun detachedCreateListenerOnSuccessRemovesUnidentifiedDirectGroupOnApi19() {
        val p2pManager = mock(WifiP2pManager::class.java)
        val channel = mock(WifiP2pManager.Channel::class.java)
        stubGroupInfoAndRemove(p2pManager, group(isOwner = true, name = "DIRECT-detached"))

        val manager = newManager(p2pManager)
        val attempt = newAttempt(channel, createSucceeded = false)
        setField(attempt, "stopped", true)
        val request = getField(attempt, "request")
        val listenerMethod = WifiP2pGroupManager::class.java.declaredMethods.first { it.name == "createActionListener" }
            .apply { isAccessible = true }
        val listener = listenerMethod.invoke(manager, attempt, request) as WifiP2pManager.ActionListener

        listener.onSuccess()

        verify(p2pManager).removeGroup(eq(channel), any())
    }

    @Test
    fun closeAndCleanupFailedStartCallCancelConnectBeforeRemoveGroupWhenRequestInFlight() {
        val p2pManager = mock(WifiP2pManager::class.java)
        val channel = mock(WifiP2pManager.Channel::class.java)
        val events = Collections.synchronizedList(mutableListOf<String>())
        doAnswer { invocation ->
            events += "cancelConnect"
            (invocation.arguments[1] as WifiP2pManager.ActionListener).onSuccess()
            null
        }.`when`(p2pManager).cancelConnect(any(), any())
        doAnswer { invocation ->
            events += "requestGroupInfo"
            (invocation.arguments[1] as WifiP2pManager.GroupInfoListener).onGroupInfoAvailable(group(true, "DIRECT-xy"))
            null
        }.`when`(p2pManager).requestGroupInfo(any(), any())
        doAnswer { invocation ->
            events += "removeGroup"
            (invocation.arguments[1] as WifiP2pManager.ActionListener).onSuccess()
            null
        }.`when`(p2pManager).removeGroup(any(), any())

        val manager = newManager(p2pManager)
        val attempt = newAttempt(channel, createSucceeded = true)
        // request.completed is false (in flight)
        invokeCleanupFailedStart(manager, attempt)

        assertEquals(listOf("cancelConnect", "requestGroupInfo", "removeGroup"), events)
        assertTrue(getBooleanField(attempt, "channelClosed"))

        events.clear()
        val managerForClose = newManager(p2pManager)
        val closeAttempt = newAttempt(channel, createSucceeded = true)
        setField(managerForClose, "startAttempt", closeAttempt)
        setField(managerForClose, "channel", channel)
        managerForClose.close()

        assertEquals(listOf("cancelConnect", "requestGroupInfo", "removeGroup"), events)
        assertTrue(getBooleanField(closeAttempt, "channelClosed"))
    }

    @Test
    fun detachedCreateListenerUsesTemporaryChannelWhenAttemptChannelWasAlreadyClosed() {
        val p2pManager = mock(WifiP2pManager::class.java)
        val closedChannel = mock(WifiP2pManager.Channel::class.java)
        val tempChannel = mock(WifiP2pManager.Channel::class.java)
        `when`(p2pManager.initialize(any(), any(), any())).thenReturn(tempChannel)
        stubGroupInfoAndRemove(p2pManager, group(isOwner = true, name = "DIRECT-detached-temp"))
        stubLegacySetChannels(p2pManager)

        val manager = newManager(p2pManager)
        setField(manager, "legacyRestrictionOwned", true)
        val attempt = newAttempt(closedChannel, createSucceeded = false)
        setField(attempt, "stopped", true)
        setField(attempt, "channelClosed", true)
        val request = getField(attempt, "request")
        val listenerMethod = WifiP2pGroupManager::class.java.declaredMethods.first { it.name == "createActionListener" }
            .apply { isAccessible = true }
        val listener = listenerMethod.invoke(manager, attempt, request) as WifiP2pManager.ActionListener

        listener.onSuccess()

        verify(p2pManager, never()).removeGroup(eq(closedChannel), any())
        verify(p2pManager).initialize(any(), any(), any())
        verify(p2pManager).removeGroup(eq(tempChannel), any())
        assertFalse(getBooleanField(manager, "legacyRestrictionOwned"))
    }

    @Test
    fun awaitUsableGroupLegacyRecordsObservedCreatedNameBeforeIncompleteDetailsTimeout() {
        val p2pManager = mock(WifiP2pManager::class.java)
        val channel = mock(WifiP2pManager.Channel::class.java)
        val partialGroup = group(isOwner = true, name = "DIRECT-early-ssid")
        stubGroupInfoAndRemove(p2pManager, partialGroup)

        val manager = newManager(p2pManager)
        val attempt = newAttempt(channel, createSucceeded = true)
        setField(manager, "startAttempt", attempt)
        val creation = P2pCreationRequest(P2pCreationMode.SYSTEM_DEFAULT)

        val method = WifiP2pGroupManager::class.java.getDeclaredMethod(
            "awaitUsableGroupLegacy",
            attempt.javaClass,
            WifiP2pManager.Channel::class.java,
            P2pCreationRequest::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }

        val thrown = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
            method.invoke(
                manager,
                attempt,
                channel,
                creation,
                System.nanoTime() + 80_000_000L,
                80L,
                false,
            )
        }
        assertTrue(thrown.cause is IOException)
        assertEquals("DIRECT-early-ssid", getNullableField(manager, "observedCreatedName"))
    }

    private fun stubGroupInfoAndRemove(p2pManager: WifiP2pManager, group: WifiP2pGroup?) {
        doAnswer { invocation ->
            val listener = invocation.arguments[1] as WifiP2pManager.GroupInfoListener
            listener.onGroupInfoAvailable(group)
            null
        }.`when`(p2pManager).requestGroupInfo(any(), any())
        doAnswer { invocation ->
            val listener = invocation.arguments[1] as WifiP2pManager.ActionListener
            listener.onSuccess()
            null
        }.`when`(p2pManager).removeGroup(any(), any())
    }

    private fun stubLegacySetChannels(p2pManager: WifiP2pManager) {
        val method = runCatching {
            WifiP2pManager::class.java.getMethod(
                "setWifiP2pChannels",
                WifiP2pManager.Channel::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                WifiP2pManager.ActionListener::class.java,
            )
        }.getOrNull() ?: return
        val stubber = doAnswer { invocation ->
            (invocation.arguments[3] as WifiP2pManager.ActionListener).onSuccess()
            null
        }.`when`(p2pManager)
        method.invoke(stubber, any(), anyInt(), anyInt(), any())
    }

    private fun newManager(
        p2pManager: WifiP2pManager,
        diagnostic: (String) -> Unit = {},
    ): WifiP2pGroupManager {
        val base = RuntimeEnvironment.getApplication()
        val wrapped = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? =
                if (name == Context.WIFI_P2P_SERVICE) p2pManager else super.getSystemService(name)
        }
        return WifiP2pGroupManager(wrapped, diagnostic = diagnostic)
    }

    private fun newAttempt(channel: WifiP2pManager.Channel, createSucceeded: Boolean): Any {
        val requestClass = Class.forName("com.shilapi.xcertplay.network.WifiP2pGroupManager\$CreateRequest")
        val requestCtor = requestClass.getDeclaredConstructor().apply { isAccessible = true }
        val request = requestCtor.newInstance()

        val attemptClass = Class.forName("com.shilapi.xcertplay.network.WifiP2pGroupManager\$StartAttempt")
        val attemptCtor = attemptClass.getDeclaredConstructor().apply { isAccessible = true }
        val attempt = attemptCtor.newInstance()
        setField(attempt, "channel", channel)
        setField(attempt, "request", request)
        setField(attempt, "createSucceeded", createSucceeded)
        return attempt
    }

    private fun invokeCleanupFailedStart(manager: WifiP2pGroupManager, attempt: Any) {
        val method = WifiP2pGroupManager::class.java.getDeclaredMethod(
            "cleanupFailedStart",
            attempt.javaClass,
        ).apply { isAccessible = true }
        method.invoke(manager, attempt)
    }

    private fun group(isOwner: Boolean, name: String?): WifiP2pGroup = mock(WifiP2pGroup::class.java).also {
        `when`(it.isGroupOwner).thenReturn(isOwner)
        `when`(it.networkName).thenReturn(name)
    }

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun getField(target: Any, name: String): Any =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun getNullableField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun getBooleanField(target: Any, name: String): Boolean =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.getBoolean(target)
}
