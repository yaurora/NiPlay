package com.shilapi.xcertplay.diagnostic

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.StrictMode
import android.util.Log

/**
 * Early-stage developer performance guards and leak detection.
 * Activated strictly on debuggable builds; completely disabled on release builds.
 */
object PerformanceDiagnostics {
    private const val TAG = "DiPlayPerf"

    @Volatile
    private var installed = false

    fun install(context: Context, force: Boolean = false) {
        if (installed && !force) return
        val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!isDebuggable && !force) return
        installed = true

        Log.i(TAG, "Installing developer StrictMode policies for performance and leak detection")

        val threadPolicyBuilder = StrictMode.ThreadPolicy.Builder()
            .detectDiskReads()
            .detectDiskWrites()
            .detectNetwork()
            .penaltyLog()

        if (Build.VERSION.SDK_INT >= 23) {
            threadPolicyBuilder.detectResourceMismatches()
        }
        StrictMode.setThreadPolicy(threadPolicyBuilder.build())

        val vmPolicyBuilder = StrictMode.VmPolicy.Builder()
            .detectLeakedSqlLiteObjects()
            .detectLeakedClosableObjects()
            .detectActivityLeaks()
            .detectLeakedRegistrationObjects()
            .penaltyLog()

        if (Build.VERSION.SDK_INT >= 23) {
            vmPolicyBuilder.detectCleartextNetwork()
        }
        if (Build.VERSION.SDK_INT >= 26) {
            vmPolicyBuilder.detectContentUriWithoutPermission()
        }
        StrictMode.setVmPolicy(vmPolicyBuilder.build())
    }

    internal fun isInstalled(): Boolean = installed

    internal fun resetForTesting() {
        installed = false
        StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.LAX)
        StrictMode.setVmPolicy(StrictMode.VmPolicy.LAX)
    }
}
