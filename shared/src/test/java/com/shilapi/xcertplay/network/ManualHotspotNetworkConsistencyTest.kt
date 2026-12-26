package com.shilapi.xcertplay.network

import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkInfo
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.util.ReflectionHelpers
import java.net.InetAddress

/**
 * F30: below API 23 [ManualHotspotInterfaces.sample] reads the active network twice and compares the
 * two answers. On that path the answer is a `NetworkInfo`, which declares no `equals`, and the stock
 * connectivity proxy parses a fresh instance for every non-null reply, so two unchanged reads are
 * different objects. An unchanged network must stay consistent, a real change must still reject the
 * sample, and the API 23+ `Network` path must keep its own comparison.
 *
 * Every legacy case drives the real `sample()` with `Build.VERSION.SDK_INT` narrowed to 19 around the
 * call and restored in a `finally`. Robolectric has no SDK 19 sandbox (its lowest is API 23), so this
 * host is a simulation of the API 19 read branch, not a device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ManualHotspotNetworkConsistencyTest {
    private val hotspotAddress = InetAddress.getByName("192.168.43.1")

    @Test
    fun twoLegacyReadsWithTheSameContentAreConsistent() {
        val first = reply()
        val second = reply()

        // The root cause: the same network comes back as a different object.
        assertNotSame(first, second)
        assertEquals(first.type, second.type)
        assertEquals(first.detailedState, second.detailedState)
        assertEquals(first.extraInfo, second.extraInfo)
        assertTrue(legacySample({ first }, { second }).consistent)
    }

    @Test
    fun aLegacyTypeOrSubtypeChangeIsNotConsistent() {
        val wifi = reply()
        assertFalse(legacySample({ wifi }, { reply(type = ConnectivityManager.TYPE_MOBILE) }).consistent)
        assertFalse(legacySample({ wifi }, { reply(subtype = 3) }).consistent)
        assertFalse(legacySample({ wifi }, { reply(typeName = "VENDOR_WIFI") }).consistent)
    }

    @Test
    fun aLegacyStateOrExtraInfoChangeIsNotConsistent() {
        val wifi = reply()
        assertFalse(legacySample({ wifi }, { reply(state = NetworkInfo.DetailedState.SUSPENDED) }).consistent)
        assertFalse(legacySample({ wifi }, { reply(extraInfo = "another network") }).consistent)
    }

    @Test
    fun aReusedLegacyReplyMutatedBetweenReadsIsNotConsistent() {
        val reused = reply()

        val sample = legacySample({ reused }, {
            ReflectionHelpers.setField(reused, "mExtraInfo", "another network")
            reused
        })

        // The second answer is the same object, so only a value read per answer can see the change.
        assertFalse(sample.consistent)
    }

    @Test
    fun legacyFailedReadsStayInconsistent() {
        assertFalse(legacySample({ throw IllegalStateException("connectivity service died") }, { reply() })
            .consistent)
        assertFalse(legacySample(
            { throw IllegalStateException("connectivity service died") },
            { throw IllegalStateException("connectivity service died") },
        ).consistent)
    }

    @Test
    fun twoAbsentLegacyReadsAreConsistentAndAbsentVersusPresentIsNot() {
        assertTrue(legacySample({ null }, { null }).consistent)
        assertFalse(legacySample({ null }, { reply() }).consistent)
        assertFalse(legacySample({ reply() }, { null }).consistent)
    }

    @Test
    fun theModernSampleAcceptsAStableNetworkAndRejectsAChangedOne() {
        // One sample reads the active network for its "before" probe, the default route and "after".
        assertTrue(modernSample(network(7), network(7), network(7)).consistent)
        assertFalse(modernSample(network(7), network(7), network(8)).consistent)
    }

    @Test
    fun aFailedModernActiveNetworkReadStaysInconsistent() {
        val manager = manager()
        `when`(manager.activeNetwork)
            .thenThrow(IllegalStateException("connectivity service died"))
            .thenReturn(network(7))
            .thenReturn(network(7))

        assertFalse(ManualHotspotInterfaces(connectivityContext(manager)).sample().consistent)
    }

    @Test
    fun repeatedLegacySamplesReachReadinessWithoutTheTolerantWindow() {
        val manager = manager()
        `when`(manager.activeNetworkInfo).thenAnswer { reply() }
        val interfaces = ManualHotspotInterfaces(connectivityContext(manager))
        var now = 0L
        val readiness = ManualHotspotReadiness(
            sample = {
                withLegacySdk {
                    HotspotNetworkSnapshot(
                        listOf(HotspotInterfaceSnapshot("wlan0", 7, true, listOf(hotspotAddress), true)),
                        setOf("wlan0"), emptySet(), null,
                        consistent = interfaces.sample().consistent,
                        apEnabled = true,
                    )
                }
            },
            cancelled = { false },
            pause = { now += it },
            nowMillis = { now },
        )

        assertEquals("wlan0", readiness.await(1_500).name)
        // Three stable samples: unchanged replies must not fall through to the half-budget window.
        assertEquals(500L, now)
    }

    /** The real sample over a connectivity service that answers one legacy reply per read. */
    @Suppress("DEPRECATION")
    private fun legacySample(vararg reads: () -> NetworkInfo?): HotspotNetworkSnapshot {
        val manager = manager()
        var read = 0
        `when`(manager.activeNetworkInfo).thenAnswer { reads[minOf(read++, reads.lastIndex)]() }
        val interfaces = ManualHotspotInterfaces(connectivityContext(manager))
        return withLegacySdk { interfaces.sample() }
    }

    /** One API 19 read branch, narrowed to the call and restored so no other test inherits it. */
    private fun <T> withLegacySdk(block: () -> T): T {
        val original = ReflectionHelpers.getStaticField<Int>(Build.VERSION::class.java, "SDK_INT")
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 19)
        try {
            return block()
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", original)
        }
    }

    /** One API 19 active-network answer: a fresh real `NetworkInfo` per read, as the proxy makes it. */
    @Suppress("DEPRECATION")
    private fun reply(
        type: Int = ConnectivityManager.TYPE_WIFI,
        subtype: Int = 0,
        state: NetworkInfo.DetailedState = NetworkInfo.DetailedState.CONNECTED,
        typeName: String? = "WIFI",
        extraInfo: String? = "test network",
    ): NetworkInfo = ShadowNetworkInfo
        .newInstance(state, type, subtype, true, NetworkInfo.State.CONNECTED)
        .apply {
            ReflectionHelpers.setField(this, "mTypeName", typeName)
            ReflectionHelpers.setField(this, "mSubtypeName", "")
            ReflectionHelpers.setField(this, "mExtraInfo", extraInfo)
        }

    /** An API 23+ `Network` for one network id, through the public handle form of the framework. */
    private fun network(id: Long): Network = Network.fromNetworkHandle((id shl 32) or NETWORK_HANDLE_TAG)

    /** [ManualHotspotInterfaces] over a connectivity service that answers one value per read. */
    private fun modernSample(vararg reads: Network): HotspotNetworkSnapshot {
        val manager = manager()
        var read = 0
        `when`(manager.activeNetwork).thenAnswer { reads[minOf(read++, reads.lastIndex)] }
        return ManualHotspotInterfaces(connectivityContext(manager)).sample()
    }

    private fun manager(): ConnectivityManager = mock(ConnectivityManager::class.java).apply {
        `when`(allNetworks).thenReturn(emptyArray())
    }

    private fun connectivityContext(manager: ConnectivityManager): Context =
        ConnectivityContext(RuntimeEnvironment.getApplication(), manager)

    private class ConnectivityContext(app: Context, private val manager: ConnectivityManager) :
        ContextWrapper(app) {
        override fun getSystemService(name: String): Any? =
            if (name == Context.CONNECTIVITY_SERVICE) manager else super.getSystemService(name)
    }

    private companion object {
        /** The low half of the framework's network handle, see `NetworkUtils.makeNetworkHandle`. */
        const val NETWORK_HANDLE_TAG = 0xCAFED00DL
    }
}
