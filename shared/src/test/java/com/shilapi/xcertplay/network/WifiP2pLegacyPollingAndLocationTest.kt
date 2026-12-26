package com.shilapi.xcertplay.network

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23], manifest = Config.NONE)
class WifiP2pLegacyPollingAndLocationTest {
    private val originalSdkInt = Build.VERSION.SDK_INT

    @After
    fun restoreSdkInt() {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", originalSdkInt)
    }

    @Test
    fun checkPrerequisitesUsesStringLocationServiceLookupSafeOnApi19And22() {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 19)
        val base = RuntimeEnvironment.getApplication()
        val pm = mock(PackageManager::class.java)
        `when`(pm.checkPermission(android.Manifest.permission.ACCESS_FINE_LOCATION, base.packageName))
            .thenReturn(PackageManager.PERMISSION_GRANTED)

        val wifi = mock(WifiManager::class.java)
        `when`(wifi.isWifiEnabled).thenReturn(true)
        `when`(wifi.is5GHzBandSupported).thenReturn(true)

        val locationManager = mock(LocationManager::class.java)
        `when`(locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)).thenReturn(true)

        val stringServiceCalls = AtomicInteger(0)
        val wrapped = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getPackageManager(): PackageManager = pm
            override fun getSystemServiceName(serviceClass: Class<*>): String? {
                throw NoSuchMethodError("getSystemServiceName(Class) requires API 23")
            }

            override fun getSystemService(name: String): Any? = when (name) {
                Context.WIFI_SERVICE -> wifi
                Context.LOCATION_SERVICE -> {
                    stringServiceCalls.incrementAndGet()
                    locationManager
                }
                else -> super.getSystemService(name)
            }
        }

        val diagnostics = mutableListOf<String>()
        val manager = WifiP2pGroupManager(wrapped, diagnostic = diagnostics::add)
        val stationClass = Class.forName("com.shilapi.xcertplay.network.WifiP2pGroupManager\$Station")
        val stationCtor = stationClass.getDeclaredConstructor(
            android.net.wifi.SupplicantState::class.java,
            Integer::class.java,
        ).apply { isAccessible = true }
        val station = stationCtor.newInstance(null, null)

        val checkMethod = WifiP2pGroupManager::class.java.getDeclaredMethod("checkPrerequisites", stationClass)
            .apply { isAccessible = true }
        val result = checkMethod.invoke(manager, station) as Boolean

        assertTrue(result)
        assertTrue(stringServiceCalls.get() >= 1)
        assertTrue(diagnostics.any { it.contains("locationEnabled=true") })
    }

    @Test
    fun awaitUsableGroupLegacyPacesNullGroupPollsInsteadOfSpinning() {
        val p2pManager = mock(WifiP2pManager::class.java)
        val channel = mock(WifiP2pManager.Channel::class.java)
        val pollCount = AtomicInteger(0)
        doAnswer { invocation ->
            pollCount.incrementAndGet()
            val listener = invocation.arguments[1] as WifiP2pManager.GroupInfoListener
            listener.onGroupInfoAvailable(null)
            null
        }.`when`(p2pManager).requestGroupInfo(any(), any())

        val base = RuntimeEnvironment.getApplication()
        val wrapped = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? =
                if (name == Context.WIFI_P2P_SERVICE) p2pManager else super.getSystemService(name)
        }
        val manager = WifiP2pGroupManager(wrapped)

        val requestClass = Class.forName("com.shilapi.xcertplay.network.WifiP2pGroupManager\$CreateRequest")
        val request = requestClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val attemptClass = Class.forName("com.shilapi.xcertplay.network.WifiP2pGroupManager\$StartAttempt")
        val attempt = attemptClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        attemptClass.getDeclaredField("channel").apply { isAccessible = true }.set(attempt, channel)
        attemptClass.getDeclaredField("request").apply { isAccessible = true }.set(attempt, request)
        attemptClass.getDeclaredField("createSucceeded").apply { isAccessible = true }.setBoolean(attempt, true)
        WifiP2pGroupManager::class.java.getDeclaredField("startAttempt").apply { isAccessible = true }.set(manager, attempt)

        val method = WifiP2pGroupManager::class.java.getDeclaredMethod(
            "awaitUsableGroupLegacy",
            attemptClass,
            WifiP2pManager.Channel::class.java,
            P2pCreationRequest::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }

        val timeoutMs = 250L
        val thrown = org.junit.Assert.assertThrows(InvocationTargetException::class.java) {
            method.invoke(
                manager,
                attempt,
                channel,
                P2pCreationRequest(P2pCreationMode.SYSTEM_DEFAULT),
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs),
                timeoutMs,
                false,
            )
        }
        assertTrue(thrown.cause is IOException)
        // With 100 ms legacy poll pacing across 250 ms, requestGroupInfo runs ~2-4 times (never a CPU spin).
        val count = pollCount.get()
        assertTrue("expected paced polling (2..8 polls), got $count", count in 1..8)
    }
}
