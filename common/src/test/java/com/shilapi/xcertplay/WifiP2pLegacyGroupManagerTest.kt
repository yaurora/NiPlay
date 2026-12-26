package com.shilapi.xcertplay

import android.Manifest
import android.content.Context
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import com.shilapi.xcertplay.network.WifiP2pGroupManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowWifiP2pManager
import org.robolectric.util.ReflectionHelpers
import java.net.InetAddress
import java.util.concurrent.ExecutionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE,
    shadows = [WifiP2pLegacyGroupManagerTest.P2pRadio::class, WifiP2pLegacyGroupManagerTest.P2pChannel::class])
class WifiP2pLegacyGroupManagerTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val radio get() = shadowOf(context.getSystemService(WifiP2pManager::class.java)) as P2pRadio
    private val memory get() = context.getSharedPreferences("carplay_wifi_p2p_success", Context.MODE_PRIVATE)

    @Before fun setup() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val wifi = context.getSystemService(WifiManager::class.java)
        wifi.isWifiEnabled = true
        // A station on 5180 MHz implies a 5 GHz radio; Robolectric reports none by default.
        shadowOf(wifi).setIs5GHzBandSupported(true)
        shadowOf(wifi.connectionInfo).setFrequency(5180)
        shadowOf(wifi.connectionInfo).setSupplicantState(SupplicantState.COMPLETED)
        radio.interfaceAddresses = listOf(InetAddress.getByName("192.168.49.1"))
    }

    @Test fun selectedChannelIsRequestedThroughTheHiddenApiAndReportedUnverified() {
        val logs = mutableListOf<String>()
        WifiP2pGroupManager(context, logs::add, preferredChannel = 149).use { manager ->
            val info = background { manager.start(5000) }
            assertEquals(6, radio.listeningChannel)
            assertEquals(149, radio.operatingChannel)
            assertEquals(1, radio.systemCreations)
            assertEquals("DIRECT-legacy-test", info.ssid)
            assertEquals(0, info.channel)
            assertEquals(149, info.iap2ChannelHint)
            assertNull(info.frequencyMHz)
            assertEquals("Unknown", info.bandLabel)
            assertTrue(logs.any { it.contains("legacy channel applied channel=149 frequencyMHz=5745") })
            assertTrue(logs.any { it.contains("verified=false") })
            assertTrue(logs.any { it.contains("actualMHz=unavailable matched=unverified") })
            manager.onCarPlayConfirmed()
        }
        assertNull(memory.getString("confirmed", null))
    }

    @Test fun automaticStartPinsFiveGhzAndKeepsItsChannelUnknownWhenTheFrameworkRefuses() {
        radio.rejectChannels = true
        val logs = mutableListOf<String>()
        WifiP2pGroupManager(context, logs::add).use { manager ->
            val info = background { manager.start(8000) }
            assertEquals(1, radio.systemCreations)
            assertEquals(0, info.channel)
            assertEquals(0, info.iap2ChannelHint)
            assertNull(info.frequencyMHz)
            assertEquals("Unknown", info.bandLabel)
            assertTrue(logs.any { it.contains("legacy channel rejected code=") })
        }
    }

    @Test fun aChipWithoutFiveGhzIsAskedForTwoGhzFirst() {
        // #582: an i.MX8 head unit (Android 8.1) reported no 5 GHz band and no station, and was asked for 36.
        val wifi = context.getSystemService(WifiManager::class.java)
        shadowOf(wifi).setIs5GHzBandSupported(false)
        shadowOf(wifi.connectionInfo).setSupplicantState(SupplicantState.DISCONNECTED)
        val logs = mutableListOf<String>()
        WifiP2pGroupManager(context, logs::add).use { manager ->
            val info = background { manager.start(5000) }
            assertEquals(6, radio.channelRequests.first())
            assertEquals(0, info.channel)
            assertNull(info.frequencyMHz)
            assertTrue(logs.any { it.contains("Wi-Fi P2P 5 GHz skipped") })
        }
    }

    @Test fun validationAcceptsTheSameGroupAndAddressWithoutAClient() {
        newManager().use { manager ->
            background { manager.start(5000) }

            background { manager.validateReady() }

            assertTrue(radio.group!!.clientList.isEmpty())
        }
    }

    @Test fun validationRejectsAReplacementGroup() {
        newManager().use { manager ->
            background { manager.start(5000) }
            radio.group = radio.makeGroup("DIRECT-another-app")

            val error = failure { manager.validateReady() }

            assertTrue(error.message!!.contains("replaced"))
        }
    }

    @Test fun validationRejectsADisappearedGroup() {
        newManager().use { manager ->
            background { manager.start(5000) }
            radio.group = null

            val error = failure { manager.validateReady() }

            assertTrue(error.message!!.contains("disappeared"))
        }
    }

    @Test fun validationRejectsLossOfThePublishedAddress() {
        newManager().use { manager ->
            background { manager.start(5000) }
            radio.interfaceAddresses = emptyList()

            val error = failure { manager.validateReady() }

            assertTrue(error.message!!.contains("192.168.49.1"))
        }
    }

    @Test fun requiredFiveGhzDoesNotTreatLegacyRequestedChannelAsActual() {
        val logs = mutableListOf<String>()
        WifiP2pGroupManager(context, logs::add, preferredChannel = 149, require5GHz = true).use { manager ->
            val error = failure { manager.start(5000) }

            assertTrue(error.message!!.contains("actual band is unknown"))
            assertTrue(logs.any {
                it.contains("actual band=unknown (") &&
                    it.contains("requestedBand=5GHz requestedChannel=149") &&
                    it.contains("requestedMHz=5745 actualMHz=unavailable matched=unverified")
            })
        }
        assertEquals(1, radio.systemCreations)
        assertEquals(1, radio.removals)
    }

    @Test fun rejectedSelectedChannelFailsInsteadOfFallingBackToTwoGhz() {
        radio.rejectChannels = true
        WifiP2pGroupManager(context, preferredChannel = 149).use { manager ->
            val error = failure { manager.start(5000) }
            assertTrue(error.message!!.contains("channel 149"))
        }
        assertEquals(0, radio.systemCreations)
        assertNull(memory.getString("confirmed", null))
    }

    @Test fun defaultRetryClearsTheSuccessfulPinFromRejectedCreations() {
        radio.rejectPinnedCreation = true
        WifiP2pGroupManager(context).use { manager ->
            assertEquals(0, background { manager.start(8000) }.channel)
            assertEquals(0, radio.operatingChannel)
            assertEquals(0, radio.channelRequests.last())
        }
        assertEquals(6, radio.systemCreations)
        assertEquals(1, radio.channelRequests.count { it == 0 })
    }

    @Test fun closingOurGroupReleasesOnlyOurRestriction() {
        val manager = WifiP2pGroupManager(context, preferredChannel = 149)
        background { manager.start(5000) }
        background { manager.close() }
        assertEquals(listOf(149, 0), radio.channelRequests)
        assertEquals(1, radio.removals)
    }

    @Test fun closingAfterAReplacementPreservesItsGroupAndChannelState() {
        val logs = mutableListOf<String>()
        val manager = WifiP2pGroupManager(context, logs::add, preferredChannel = 149)
        background { manager.start(5000) }
        val replacement = radio.makeGroup("DIRECT-another-app")
        radio.group = replacement
        background { manager.close() }
        assertSame(replacement, radio.group)
        assertEquals(0, radio.removals)
        assertEquals(listOf(149), radio.channelRequests)
        assertTrue(logs.any { it.contains("legacy channel cleanup skipped=another_app_owns_group") })
    }

    @Test fun failedClearStopsDefaultCreationAndDoesNotClaimRestoration() {
        radio.rejectPinnedCreation = true
        radio.rejectClear = true
        val logs = mutableListOf<String>()
        WifiP2pGroupManager(context, logs::add).use { manager ->
            assertTrue(failure { manager.start(8000) }.message!!.contains("clear its previous"))
        }
        assertEquals(5, radio.systemCreations)
        assertTrue(logs.any { it.contains("restriction cleared=false") })
        assertTrue(logs.none { it.contains("restriction cleared=true") })
    }

    @Test fun unansweredSelectionStopsWithoutRetryAndLateCallbackCannotRepin() {
        radio.deferSelection = true
        WifiP2pGroupManager(context, preferredChannel = 149).use { manager ->
            assertTrue(failure { manager.start(5000) }.message!!.contains("did not respond"))
            assertEquals(listOf(149, 0), radio.channelRequests)
            assertEquals(0, radio.systemCreations)
            radio.deferredListener!!.onSuccess()
            assertEquals(0, radio.operatingChannel)
            assertEquals(listOf(149, 0), radio.channelRequests)
        }
    }

    @Test fun closeDuringSelectionWaitsForCompensationBeforeClosingTheChannel() {
        radio.deferSelection = true
        val manager = WifiP2pGroupManager(context, preferredChannel = 149)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val starting = workers.submit<Any> { manager.start(5000) }
            assertTrue(radio.selectionIssued.await(2, TimeUnit.SECONDS))
            val closing = workers.submit { manager.close() }
            val deadline = System.nanoTime() + 1_000_000_000L
            while (!ReflectionHelpers.getField<Boolean>(manager, "closed") && System.nanoTime() < deadline) {
                Thread.sleep(1)
            }
            assertTrue(ReflectionHelpers.getField(manager, "closed"))
            radio.deferredListener!!.onSuccess()
            closing.get(5, TimeUnit.SECONDS)
            try { starting.get(5, TimeUnit.SECONDS); fail("Closed startup must fail") }
            catch (_: ExecutionException) { }
            assertEquals(0, radio.systemCreations)
            assertEquals(listOf(149, 0), radio.channelRequests)
        } finally { workers.shutdownNow(); manager.close() }
    }

    @Test fun interruptedSelectionStillCompensatesAndPreservesTheInterrupt() {
        radio.deferSelection = true
        val manager = WifiP2pGroupManager(context, preferredChannel = 149)
        val interrupted = AtomicBoolean(false)
        val starting = Thread {
            try { manager.start(5000); fail("Interrupted startup must fail") }
            catch (_: java.io.IOException) { interrupted.set(Thread.currentThread().isInterrupted) }
        }
        try {
            starting.start()
            assertTrue(radio.selectionIssued.await(2, TimeUnit.SECONDS))
            starting.interrupt()
            starting.join(5000)
            assertTrue(!starting.isAlive)
            assertTrue(interrupted.get())
            assertEquals(listOf(149, 0), radio.channelRequests)
            assertEquals(0, radio.systemCreations)
        } finally { manager.close() }
    }

    @Test fun missingExactGroupInterfaceStopsAndRemovesOnlyOurGroup() {
        radio.missingInterface = true
        WifiP2pGroupManager(context, preferredChannel = 149).use { manager ->
            assertTrue(failure { manager.start(300) }.message!!.contains("usable Wi-Fi P2P group"))
        }
        assertEquals(1, radio.systemCreations)
        assertEquals(1, radio.removals)
        assertEquals(listOf(149, 0), radio.channelRequests)
    }

    @Test fun invokedSetterThrowingAfterMutationStopsAndCompensates() {
        radio.throwAfterSelection = true
        WifiP2pGroupManager(context, preferredChannel = 149).use { manager ->
            assertTrue(failure { manager.start(3000) }.message!!.contains("unknown outcome"))
        }
        assertEquals(0, radio.systemCreations)
        assertEquals(listOf(149, 0), radio.channelRequests)
        assertEquals(0, radio.operatingChannel)
    }

    @Test fun legacyFiveGhzOrChannelPinnedNeverReusesUnverifiedExistingGroup() {
        val wifi = context.getSystemService(WifiManager::class.java)
        shadowOf(wifi.connectionInfo).setSupplicantState(SupplicantState.DISCONNECTED)
        val ownedName = "DIRECT-legacy-test"
        context.getSharedPreferences("carplay_wifi_p2p", Context.MODE_PRIVATE)
            .edit().putString("owned_ssid", ownedName).commit()
        radio.group = radio.makeGroup(ownedName)

        WifiP2pGroupManager(
            context,
            preferredChannel = com.shilapi.xcertplay.network.WifiP2pChannels.AUTO_5_GHZ,
            interfaceAddressReader = { radio.interfaceAddresses },
        ).use { manager ->
            background { manager.start(5000) }
            assertEquals(1, radio.removals)
            assertEquals(1, radio.systemCreations)
        }
        assertEquals(2, radio.removals)
    }

    @Test fun legacyAutoWithoutStationOrFiveGhzRequirementReusesReadyOwnedGroup() {
        val wifi = context.getSystemService(WifiManager::class.java)
        shadowOf(wifi.connectionInfo).setSupplicantState(SupplicantState.DISCONNECTED)
        val ownedName = "DIRECT-legacy-test"
        context.getSharedPreferences("carplay_wifi_p2p", Context.MODE_PRIVATE)
            .edit().putString("owned_ssid", ownedName).commit()
        radio.group = radio.makeGroup(ownedName)

        WifiP2pGroupManager(
            context,
            preferredChannel = com.shilapi.xcertplay.network.WifiP2pChannels.AUTO,
            interfaceAddressReader = { radio.interfaceAddresses },
        ).use { manager ->
            val info = background { manager.start(5000) }
            assertEquals(ownedName, info.ssid)
            assertEquals(0, radio.removals)
            assertEquals(0, radio.systemCreations)
        }
        assertEquals(1, radio.removals)
    }

    @Test fun hasAssociatedClientReflectsLiveGroupClientList() {
        WifiP2pGroupManager(context, preferredChannel = 36).use { manager ->
            val info = background { manager.start(5000) }
            assertEquals(36, info.iap2ChannelHint)
            assertFalse(background { manager.hasAssociatedClient() })

            val client = WifiP2pDevice().apply { deviceAddress = "aa:bb:cc:dd:ee:ff" }
            WifiP2pGroup::class.java.getMethod("addClient", WifiP2pDevice::class.java)
                .invoke(radio.group!!, client)
            assertTrue(background { manager.hasAssociatedClient() })

            manager.close()
            assertFalse(background { manager.hasAssociatedClient() })
        }
    }

    @Test fun postResetStaleUnformedLegacyGroupBypassesBusyRemoveAndWaitsForGroupFormed() {
        val ownedName = "DIRECT-legacy-test"
        context.getSharedPreferences("carplay_wifi_p2p", Context.MODE_PRIVATE)
            .edit().putString("owned_ssid", ownedName).commit()
        radio.group = radio.makeGroup(ownedName, passphrase = "stale-passphrase")
        radio.rejectRemovalReason = WifiP2pManager.BUSY
        radio.connectionGroupFormed = false
        radio.interfaceAddresses = emptyList()
        var connectionPollsAfterCreate = 0
        radio.onConnectionInfoQuery = {
            if (radio.systemCreations > 0 && ++connectionPollsAfterCreate >= 2) {
                radio.group = radio.makeGroup(ownedName, passphrase = "fresh-passphrase")
                radio.interfaceAddresses = listOf(radio.connectionAddress)
                radio.connectionGroupFormed = true
            }
        }
        val logs = mutableListOf<String>()

        WifiP2pGroupManager(
            context,
            logs::add,
            preferredChannel = com.shilapi.xcertplay.network.WifiP2pChannels.AUTO_5_GHZ,
            interfaceAddressReader = { radio.interfaceAddresses },
        ).use { manager ->
            val info = background { manager.start(5000) }
            assertEquals(ownedName, info.ssid)
            assertEquals("fresh-passphrase", info.passphrase)
            assertEquals(1, radio.removals)
            assertEquals(1, radio.systemCreations)
            assertTrue(logs.any { it.contains("bypassing stale unformed legacy group") })
            // Cleanup after switching groupFormed back to true can remove normally.
            radio.rejectRemovalReason = null
        }
        assertEquals(2, radio.removals)
    }

    @Test fun busyRemoveWithLiveAddressDoesNotBypassReclaim() {
        val ownedName = "DIRECT-legacy-test"
        context.getSharedPreferences("carplay_wifi_p2p", Context.MODE_PRIVATE)
            .edit().putString("owned_ssid", ownedName).commit()
        radio.group = radio.makeGroup(ownedName, passphrase = "stale-passphrase")
        radio.rejectRemovalReason = WifiP2pManager.BUSY
        radio.connectionGroupFormed = false
        radio.interfaceAddresses = listOf(radio.connectionAddress)

        WifiP2pGroupManager(
            context,
            preferredChannel = com.shilapi.xcertplay.network.WifiP2pChannels.AUTO_5_GHZ,
            interfaceAddressReader = { radio.interfaceAddresses },
        ).use { manager ->
            val error = failure { manager.start(5000) }
            assertEquals("Wi-Fi Direct reset did not finish", error.message)
            assertEquals(0, radio.systemCreations)
        }
    }

    @Test fun validationSucceedsWhenLegacyGroupInfoRepliesAfterInitialPollWindow() {
        newManager().use { manager ->
            background { manager.start(5000) }
            val expectedGroup = radio.group
            radio.groupInfoHandler = { listener ->
                Thread({
                    Thread.sleep(650)
                    listener.onGroupInfoAvailable(expectedGroup)
                }, "delayed-group-info").apply {
                    isDaemon = true
                    start()
                }
            }

            background { manager.validateReady() }
        }
    }

    @Test fun validationFailsPromptlyWhenClosedDuringDelayedGroupInfoReply() {
        val manager = WifiP2pGroupManager(
            context,
            interfaceAddressReader = { radio.interfaceAddresses },
            validateReadyTimeoutMillis = 5_000L,
        )
        background { manager.start(5000) }
        val queryIssued = CountDownLatch(1)
        radio.groupInfoHandler = { _ ->
            queryIssued.countDown()
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val startedNanos = System.nanoTime()
            val future = executor.submit<Pair<Throwable?, Long>> {
                try {
                    manager.validateReady()
                    null to System.nanoTime()
                } catch (error: Throwable) {
                    error to System.nanoTime()
                }
            }
            assertTrue("requestGroupInfo was not invoked", queryIssued.await(2, TimeUnit.SECONDS))
            // Keep validateReady()'s in-flight query un-replied while letting close()'s cleanup query complete.
            radio.groupInfoHandler = null
            manager.close()
            val (error, finishedNanos) = future.get(2, TimeUnit.SECONDS)
            val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(finishedNanos - startedNanos)
            assertTrue("Expected failure on close, got $error", error != null)
            assertEquals("Wi-Fi P2P group changed during validation", error!!.message)
            assertTrue("validateReady took ${elapsedMillis}ms after close", elapsedMillis < 1_500L)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun validationTimesOutAfterConfiguredWindow() {
        WifiP2pGroupManager(
            context,
            interfaceAddressReader = { radio.interfaceAddresses },
            validateReadyTimeoutMillis = 150L,
        ).use { manager ->
            background { manager.start(5000) }
            radio.groupInfoHandler = { _ -> }

            val error = failure { manager.validateReady() }

            assertEquals("Wi-Fi P2P group validation timed out", error.message)
        }
    }

    private fun newManager() = WifiP2pGroupManager(
        context, interfaceAddressReader = { radio.interfaceAddresses },
    )

    private fun failure(block: () -> Any): Throwable {
        try { background(block); fail("Expected failure") }
        catch (failure: ExecutionException) { return failure.cause!! }
        error("unreachable")
    }

    private fun <T> background(block: () -> T): T {
        val executor = Executors.newSingleThreadExecutor()
        return try { executor.submit<T> { block() }.get(20, TimeUnit.SECONDS) }
        finally { executor.shutdownNow() }
    }

    @Implements(WifiP2pManager.Channel::class)
    class P2pChannel {
        @Implementation protected fun close() {}
    }

    @Implements(WifiP2pManager::class)
    class P2pRadio : ShadowWifiP2pManager() {
        var rejectChannels = false
        var systemCreations = 0
        var group: WifiP2pGroup? = null
        var interfaceName = "p2p0"
        var connectionAddress: InetAddress = InetAddress.getByName("192.168.49.1")
        var interfaceAddresses = listOf(connectionAddress)
        var removals = 0
        val channelRequests = mutableListOf<Int>()
        var rejectPinnedCreation = false
        var rejectClear = false
        var rejectRemovalReason: Int? = null
        var connectionGroupFormed = true
        var onConnectionInfoQuery: (() -> Unit)? = null
        @Volatile var groupInfoHandler: ((WifiP2pManager.GroupInfoListener) -> Unit)? = null
        var deferSelection = false
        var missingInterface = false
        var throwAfterSelection = false
        @Volatile var deferredListener: WifiP2pManager.ActionListener? = null
        val selectionIssued = CountDownLatch(1)

        @Implementation override fun setWifiP2pChannels(
            channel: WifiP2pManager.Channel,
            listenChannel: Int,
            operatingChannel: Int,
            listener: WifiP2pManager.ActionListener,
        ) {
            channelRequests.add(operatingChannel)
            if (rejectChannels || (rejectClear && operatingChannel == 0)) {
                listener.onFailure(WifiP2pManager.ERROR)
                return
            }
            super.setWifiP2pChannels(channel, listenChannel, operatingChannel, listener)
            if (throwAfterSelection && operatingChannel != 0) throw IllegalStateException("vendor failed after mutation")
            if (deferSelection && operatingChannel != 0) {
                deferredListener = listener
                selectionIssued.countDown()
            } else listener.onSuccess()
        }

        @Implementation override fun requestGroupInfo(
            channel: WifiP2pManager.Channel,
            listener: WifiP2pManager.GroupInfoListener,
        ) {
            val handler = groupInfoHandler
            if (handler != null) handler(listener) else listener.onGroupInfoAvailable(group)
        }

        @Implementation override fun requestConnectionInfo(
            channel: WifiP2pManager.Channel,
            listener: WifiP2pManager.ConnectionInfoListener,
        ) {
            onConnectionInfoQuery?.invoke()
            listener.onConnectionInfoAvailable(WifiP2pInfo().apply {
                groupFormed = connectionGroupFormed
                isGroupOwner = connectionGroupFormed
                groupOwnerAddress = if (connectionGroupFormed) connectionAddress else null
            })
        }

        @Implementation override fun createGroup(
            channel: WifiP2pManager.Channel,
            listener: WifiP2pManager.ActionListener,
        ) {
            systemCreations++
            if (rejectPinnedCreation && operatingChannel != 0) {
                listener.onFailure(WifiP2pManager.ERROR)
                return
            }
            if (onConnectionInfoQuery == null) {
                group = makeGroup()
            }
            listener.onSuccess()
        }

        @Implementation override fun createGroup(
            channel: WifiP2pManager.Channel,
            config: WifiP2pConfig?,
            listener: WifiP2pManager.ActionListener,
        ) {
            group = makeGroup()
            listener.onSuccess()
        }

        @Implementation override fun removeGroup(
            channel: WifiP2pManager.Channel,
            listener: WifiP2pManager.ActionListener,
        ) {
            removals++
            val failure = rejectRemovalReason
            if (failure != null) {
                listener.onFailure(failure)
                return
            }
            group = null
            listener.onSuccess()
        }

        fun makeGroup(name: String = "DIRECT-legacy-test", passphrase: String = "legacy-passphrase") = WifiP2pGroup().apply {
            shadowOf(this).setIsGroupOwner(true)
            shadowOf(this).setNetworkName(name)
            shadowOf(this).setPassphrase(passphrase)
            shadowOf(this).setInterface(if (missingInterface) "" else interfaceName)
        }
    }
}
