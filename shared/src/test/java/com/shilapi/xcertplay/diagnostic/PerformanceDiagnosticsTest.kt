package com.shilapi.xcertplay.diagnostic

import android.content.Context
import android.content.pm.ApplicationInfo
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PerformanceDiagnosticsTest {

    @Before
    @After
    fun reset() {
        PerformanceDiagnostics.resetForTesting()
    }

    @Test
    fun doesNotInstallOnNonDebuggableBuild() {
        val context = mock(Context::class.java)
        val appInfo = ApplicationInfo().apply {
            flags = 0 // not debuggable
        }
        `when`(context.applicationInfo).thenReturn(appInfo)

        PerformanceDiagnostics.install(context)

        assertFalse(PerformanceDiagnostics.isInstalled())
    }

    @Test
    fun installsOnDebuggableBuild() {
        val context = mock(Context::class.java)
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        `when`(context.applicationInfo).thenReturn(appInfo)

        PerformanceDiagnostics.install(context)

        assertTrue(PerformanceDiagnostics.isInstalled())
    }

    @Test
    fun installIsIdempotent() {
        val context = mock(Context::class.java)
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        `when`(context.applicationInfo).thenReturn(appInfo)

        PerformanceDiagnostics.install(context)
        assertTrue(PerformanceDiagnostics.isInstalled())

        PerformanceDiagnostics.install(context)
        assertTrue(PerformanceDiagnostics.isInstalled())
    }

    @Test
    fun installsWithRealContext() {
        val app = RuntimeEnvironment.getApplication()
        PerformanceDiagnostics.install(app, force = true)
        assertTrue(PerformanceDiagnostics.isInstalled())
    }
}
