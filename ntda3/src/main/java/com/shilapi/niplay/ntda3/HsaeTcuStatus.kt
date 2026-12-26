package com.shilapi.niplay.ntda3

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import java.io.Closeable

/**
 * Strictly read-only 4G TCU (`ProtocolService` / `IDeviceManager`) telemetry snapshot.
 *
 * Only non-mutating transactions `7, 8, 12, 17, 18` are ever sent; registration and WLAN toggle
 * transactions are intentionally absent.
 */
data class TcuTelemetry(
    val serviceAvailable: Boolean? = null,
    val deviceReady: Boolean? = null,
    val deviceRegistered: Boolean? = null,
    val wlanEnabled: Boolean? = null,
    val signalQuality: Int? = null,
    val networkModeCode: Int? = null,
    val networkModeLabel: String? = null,
    val updatedAtElapsedMs: Long = 0L,
)

/** Wire protocol constants and pure Parcel readers for `ProtocolService` `IDeviceManager`. */
object HsaeTcuProtocol {
    const val SERVICE_PACKAGE = "com.lanyou.tcu.protocol.protocolservice"
    const val SERVICE_CLASS = "com.lanyou.tcu.protocol.ProtocolService"
    const val SERVICE_ACTION = "com.lanyou.tcu.protocol.remoteservice"
    const val INTERFACE_DESCRIPTOR = "com.lanyou.tcu.protocol.protocolservice.IDeviceManager"

    // Verified from P350 DaDiagnose com/lanyou/tcu/protocolservicelibrary/a + b$a$a:
    const val TX_IS_DEVICE_READY = 7
    const val TX_IS_DEVICE_REGISTED = 8
    const val TX_GET_WLAN_ENABLE_STATE = 12
    const val TX_GET_MOBILE_SIGNAL_QUALITY = 17
    const val TX_GET_NETWORK_MODE_QUALITY = 18

    /** Verified from P350 ProtocolService Module4GHandler.handleBusinessData (076580..076606). */
    fun decodeNetworkMode(code: Int?): String? = when (code) {
        2 -> "2G (GSM)"
        3 -> "3G"
        4 -> "4G (LTE)"
        5 -> "OTHER"
        else -> null
    }

    fun readSnapshot(
        binder: IBinder,
        nowElapsedMs: Long = 0L,
    ): TcuTelemetry {
        val ready = transactBoolean(binder, TX_IS_DEVICE_READY)
        val registered = transactBoolean(binder, TX_IS_DEVICE_REGISTED)
        val wlanEnabled = transactBoolean(binder, TX_GET_WLAN_ENABLE_STATE)
        val signal = transactInt(binder, TX_GET_MOBILE_SIGNAL_QUALITY)?.takeIf { it >= 0 }
        val modeCode = transactInt(binder, TX_GET_NETWORK_MODE_QUALITY)?.takeIf { it > 0 }
        return TcuTelemetry(
            serviceAvailable = true,
            deviceReady = ready,
            deviceRegistered = registered,
            wlanEnabled = wlanEnabled,
            signalQuality = signal,
            networkModeCode = modeCode,
            networkModeLabel = decodeNetworkMode(modeCode),
            updatedAtElapsedMs = nowElapsedMs,
        )
    }

    internal fun transactBoolean(binder: IBinder, code: Int): Boolean? =
        transactInt(binder, code)?.let { it != 0 }

    internal fun transactInt(binder: IBinder, code: Int): Int? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(INTERFACE_DESCRIPTOR)
            val ok = binder.transact(code, data, reply, 0)
            if (!ok) return null
            reply.readException()
            reply.readInt()
        } catch (_: Throwable) {
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}

/**
 * Lazy, strictly read-only Binder client for `com.lanyou.tcu.protocol.ProtocolService`.
 * Never starts/stops/mutates the TCU service; binds on demand when the Vehicle Detail page polls.
 */
class HsaeTcuClient(
    context: Context,
    private val elapsedRealtimeMillis: () -> Long = SystemClock::elapsedRealtime,
    private val onDiagnostic: (String) -> Unit = {},
) : Closeable {
    private val appContext = context.applicationContext
    private val lock = Any()
    @Volatile private var binder: IBinder? = null
    private var bound = false
    private var bindAttempted = false
    private var closed = false
    private var loggedUnavailable = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            synchronized(lock) {
                if (closed) return
                binder = service
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(lock) {
                binder = null
            }
        }
    }

    fun read(): TcuTelemetry? {
        val activeBinder: IBinder?
        synchronized(lock) {
            if (closed) return null
            if (!bindAttempted) {
                ensureBoundLocked()
            }
            activeBinder = binder
        }
        val target = activeBinder ?: return TcuTelemetry(
            serviceAvailable = if (bound) null else false,
            updatedAtElapsedMs = elapsedRealtimeMillis(),
        )
        return HsaeTcuProtocol.readSnapshot(target, elapsedRealtimeMillis())
    }

    private fun ensureBoundLocked() {
        bindAttempted = true
        val intent = Intent(HsaeTcuProtocol.SERVICE_ACTION).apply {
            setClassName(HsaeTcuProtocol.SERVICE_PACKAGE, HsaeTcuProtocol.SERVICE_CLASS)
        }
        val ok = runCatching {
            appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.onFailure { error ->
            if (!loggedUnavailable) {
                loggedUnavailable = true
                onDiagnostic("TCU status unavailable: ${error.message ?: error.javaClass.simpleName}")
            }
        }.getOrDefault(false)
        bound = ok
        if (!ok && !loggedUnavailable) {
            loggedUnavailable = true
            onDiagnostic("TCU status unavailable: bindService returned false")
        }
    }

    override fun close() {
        val shouldUnbind: Boolean
        synchronized(lock) {
            if (closed) return
            closed = true
            binder = null
            shouldUnbind = bound
            bound = false
        }
        if (shouldUnbind) {
            runCatching { appContext.unbindService(connection) }
        }
    }
}
