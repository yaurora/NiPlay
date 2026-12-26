package com.shilapi.niplay.ntda3

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class HsaeAutosdkTest {

    @Test
    fun loadersAreSharedSingleInstancesPerJar() {
        val context = RuntimeEnvironment.getApplication()

        assertSame(HsaeAutosdk.autosdkClassLoader(context), HsaeAutosdk.autosdkClassLoader(context))
        assertSame(HsaeAutosdk.anwSdkClassLoader(context), HsaeAutosdk.anwSdkClassLoader(context))
        // Two jars, two loaders — but only one of each, so vendor classes have one identity.
        assertNotSame(HsaeAutosdk.autosdkClassLoader(context), HsaeAutosdk.anwSdkClassLoader(context))
    }

    @Test
    fun missingServiceFailsLoudlyWithItsName() {
        val error = assertThrows(IOException::class.java) { HsaeAutosdk.service("no.such.binder") }

        assertEquals("ANW service unavailable: no.such.binder", error.message)
        assertFalse(HsaeAutosdk.binderPublished("no.such.binder"))
    }

    /** Convergence nail for the F16 debt: vendor clients must not own a DexClassLoader. */
    @Test
    fun vendorClientsReachVendorJarsOnlyThroughTheSeam() {
        val socketClient = sourceOf("AnwSocketClient.kt")
        val wifiBackend = sourceOf("HsaWifiBackend.kt")
        val seam = sourceOf("HsaeAutosdk.kt")

        assertFalse(
            "AnwSocketClient must load vendor code through HsaeAutosdk, never a private DexClassLoader",
            socketClient.contains("DexClassLoader("),
        )
        assertTrue("AnwSocketClient must reference HsaeAutosdk", socketClient.contains("HsaeAutosdk"))
        assertFalse(
            "HsaWifiBackend must load vendor code through HsaeAutosdk, never a private DexClassLoader",
            wifiBackend.contains("DexClassLoader("),
        )
        assertTrue("HsaWifiBackend must reference HsaeAutosdk", wifiBackend.contains("HsaeAutosdk"))
        assertTrue("the seam must load the AnwSdkService APK", seam.contains("/system/app/AnwSdkService.apk"))
        assertTrue("the seam must load the autosdk jar", seam.contains("/system/framework/autosdk.jar"))
        // binderPublished and the IOException lookup share one ServiceManager reflection.
        assertEquals(1, Regex("getService\"").findAll(seam).count())
    }

    private fun sourceOf(name: String): String {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(4) {
            val candidate = File(dir, "src/main/java/com/shilapi/niplay/ntda3/$name")
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile ?: return@repeat
        }
        throw AssertionError("$name not found from ${System.getProperty("user.dir")}")
    }
}
