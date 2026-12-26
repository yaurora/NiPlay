package com.shilapi.ntda3usb

import android.content.Context
import android.os.IBinder
import android.util.Log
import dalvik.system.DexClassLoader
import java.io.File

internal enum class UsbPortRole {
    DEVICE_ACTIVE,
    DEVICE_UNATTACHED,
    HOST,
    INDETERMINATE,
}

internal data class EnsureResult(
    val roleBefore: UsbPortRole,
    val roleAfter: UsbPortRole,
    val toggled: Boolean,
    val verified: Boolean,
    val detail: String,
)

/**
 * NTDA3 USB OTG role control, mirrored from the factory diagnose UI:
 * `/sys/class/udc/ci_hdrc.0/state` + `/sys/bus/usb/devices/usb2` classify the real
 * controller role (F18), and Diagnose.usbDiagnose(USB_MODE) toggles it only from HOST.
 */
internal class DiagnoseServiceUnavailableException(message: String) : IllegalStateException(message)

internal object UsbDeviceMode {

    fun classifyRole(
        udcStateFile: File = DEFAULT_UDC_STATE_FILE,
        hostBusDir: File = DEFAULT_HOST_BUS_DIR,
    ): UsbPortRole {
        val state = runCatching {
            udcStateFile.takeIf { it.isFile }?.readText()?.trim()?.lowercase()
        }.getOrNull().orEmpty()
        return when {
            state in PERIPHERAL_STATES -> UsbPortRole.DEVICE_ACTIVE
            state == STATE_NOT_ATTACHED -> {
                if (hostBusDir.exists()) UsbPortRole.HOST else UsbPortRole.DEVICE_UNATTACHED
            }
            else -> UsbPortRole.INDETERMINATE
        }
    }

    fun gadgetActive(
        udcStateFile: File = DEFAULT_UDC_STATE_FILE,
        hostBusDir: File = DEFAULT_HOST_BUS_DIR,
    ): Boolean {
        val role = classifyRole(udcStateFile, hostBusDir)
        safeLog("role=$role")
        return role == UsbPortRole.DEVICE_ACTIVE || role == UsbPortRole.DEVICE_UNATTACHED
    }

    @Volatile private var autosdkLoader: DexClassLoader? = null

    private val modeLock = Any()

    fun ensureDeviceMode(
        context: Context? = null,
        udcStateFile: File = DEFAULT_UDC_STATE_FILE,
        hostBusDir: File = DEFAULT_HOST_BUS_DIR,
        toggle: () -> Result<Unit> = { toggleUsbMode(context) },
        timeoutMillis: Long = VERIFY_TIMEOUT_MILLIS,
        pollMillis: Long = POLL_MILLIS,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    ): EnsureResult = synchronized(modeLock) {
        val before = classifyRole(udcStateFile, hostBusDir)
        safeLog("ensure before=$before")
        when (before) {
            UsbPortRole.DEVICE_ACTIVE,
            UsbPortRole.DEVICE_UNATTACHED -> return@synchronized EnsureResult(
                roleBefore = before,
                roleAfter = before,
                toggled = false,
                verified = true,
                detail = "already in device mode ($before)",
            )
            UsbPortRole.INDETERMINATE -> return@synchronized EnsureResult(
                roleBefore = before,
                roleAfter = before,
                toggled = false,
                verified = false,
                detail = "refusing blind toggle on indeterminate OTG role",
            )
            UsbPortRole.HOST -> Unit
        }

        val toggleResult = toggle()
        if (toggleResult.isFailure) {
            val error = toggleResult.exceptionOrNull()
            val after = classifyRole(udcStateFile, hostBusDir)
            val verified = after == UsbPortRole.DEVICE_ACTIVE || after == UsbPortRole.DEVICE_UNATTACHED
            // Only an unavailable diagnose binder guarantees no toggle was invoked; any ambiguous
            // failure after attempting the binder call is marked toggled=true so callers never retry blindly.
            val toggled = error !is DiagnoseServiceUnavailableException
            return@synchronized EnsureResult(
                roleBefore = before,
                roleAfter = after,
                toggled = toggled,
                verified = verified,
                detail = error?.message ?: error?.javaClass?.simpleName ?: "toggle failed",
            )
        }

        val deadline = nowMillis() + timeoutMillis.coerceAtLeast(0L)
        var after = classifyRole(udcStateFile, hostBusDir)
        while (after != UsbPortRole.DEVICE_ACTIVE &&
            after != UsbPortRole.DEVICE_UNATTACHED &&
            nowMillis() < deadline
        ) {
            sleep(pollMillis)
            after = classifyRole(udcStateFile, hostBusDir)
        }
        val verified = after == UsbPortRole.DEVICE_ACTIVE || after == UsbPortRole.DEVICE_UNATTACHED
        safeLog("ensure after=$after verified=$verified")
        EnsureResult(
            roleBefore = before,
            roleAfter = after,
            toggled = true,
            verified = verified,
            detail = if (verified) "switched $before -> $after" else "post-toggle verification timed out ($after)",
        )
    }

    fun toggleUsbMode(
        context: Context? = null,
        serviceFinder: (String) -> IBinder? = ::findServiceBinder,
        stubClassProvider: () -> Class<*> = { loadDiagnoseStubClass(context) },
    ): Result<Unit> = runCatching {
        val binder = serviceFinder(DIAGNOSE_SERVICE)
            ?: throw DiagnoseServiceUnavailableException("diagnose binder not published yet")
        val diagnose = stubClassProvider()
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)
        diagnose.javaClass
            .getMethod("usbDiagnose", Int::class.javaPrimitiveType)
            .invoke(diagnose, USB_MODE_DIAGNOSE)
    }

    internal fun findServiceBinder(serviceName: String): IBinder? =
        Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, serviceName) as? IBinder

    internal fun loadDiagnoseStubClass(
        context: Context?,
        autosdkJar: File = File(AUTOSDK_JAR_PATH),
    ): Class<*> {
        val loader = if (context != null && autosdkJar.isFile) {
            autosdkClassLoader(context, autosdkJar)
        } else {
            UsbDeviceMode::class.java.classLoader
        }
        return Class.forName(DIAGNOSE_STUB_CLASS, true, loader)
    }

    @Synchronized
    private fun autosdkClassLoader(context: Context, autosdkJar: File): DexClassLoader =
        autosdkLoader ?: DexClassLoader(
            autosdkJar.absolutePath,
            File(context.cacheDir, "hsae-dex").apply { mkdirs() }.absolutePath,
            "/system/lib",
            UsbDeviceMode::class.java.classLoader,
        ).also { autosdkLoader = it }

    private fun safeLog(message: String) {
        runCatching { Log.i(TAG, message) }
    }

    private const val TAG = "NiPlayUSB"
    private const val AUTOSDK_JAR_PATH = "/system/framework/autosdk.jar"
    private const val DIAGNOSE_STUB_CLASS = "com.hsae.autosdk.diagnose.IDiagnose\$Stub"
    private const val UDC_STATE = "/sys/class/udc/ci_hdrc.0/state"
    private const val HOST_BUS_DIR = "/sys/bus/usb/devices/usb2"
    private val DEFAULT_UDC_STATE_FILE = File(UDC_STATE)
    private val DEFAULT_HOST_BUS_DIR = File(HOST_BUS_DIR)
    private const val STATE_NOT_ATTACHED = "not attached"
    private val PERIPHERAL_STATES = setOf("powered", "attached", "default", "addressed", "configured", "suspended")
    private const val VERIFY_TIMEOUT_MILLIS = 2_000L
    private const val POLL_MILLIS = 100L
    private const val DIAGNOSE_SERVICE = "com.hsae.auto.IBINDER_DIAGNOSE"
    private const val USB_MODE_DIAGNOSE = 0 // DiagnoseConst$USB_DIAGNOSE.USB_MODE ordinal
}
