package com.shilapi.niplay.ntda3

import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import java.io.IOException
import java.lang.ref.WeakReference
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Resolves a safe process-scoped [Context] for persistent ANW Binder bindings.
 *
 * Unwraps lifecycle-bound [Activity] and [Service] contexts to [Context.getApplicationContext] so
 * a shared [ServiceConnection] never leaks an Activity/Service, while preserving custom
 * application-wrapping [ContextWrapper] test doubles used in unit tests.
 */
internal fun safeProcessBindContext(context: Context): Context {
    if (context is Application) return context
    var current: Context? = context
    while (current is ContextWrapper) {
        if (current is Activity || current is Service) {
            return runCatching { context.applicationContext }.getOrNull() ?: context
        }
        val next = current.baseContext
        if (next == null || next === current) break
        current = next
    }
    return context
}

internal fun isDeadObjectException(error: Throwable?): Boolean {
    var current = error
    var depth = 0
    while (current != null && depth < 8) {
        if (current is DeadObjectException) return true
        val next = when (current) {
            is InvocationTargetException -> current.targetException ?: current.cause
            else -> current.cause
        }
        if (next === current) break
        current = next
        depth += 1
    }
    return false
}

/**
 * Process-scoped cache of reflected ANW/HSAE [Method] objects keyed by `(Class, name, params)`.
 *
 * Uses only Android API 19 (KitKat) safe primitives (`ConcurrentHashMap.get` / `putIfAbsent`) and
 * caches missing methods to avoid repeated `NoSuchMethodException` lookups on optional firmware
 * probes (such as `ANWBT_GetConnectStatus` / `ANWBT_GetBTPowerStatus`).
 */
internal object AnwServiceMethodCache {
    val PARAM_EMPTY: Array<Class<*>> = emptyArray()
    val PARAM_INT: Array<Class<*>> = arrayOf(Int::class.javaPrimitiveType!!)
    val PARAM_INT_INT: Array<Class<*>> = arrayOf(
        Int::class.javaPrimitiveType!!,
        Int::class.javaPrimitiveType!!,
    )
    val PARAM_STRING: Array<Class<*>> = arrayOf(String::class.java)
    val PARAM_IBINDER: Array<Class<*>> = arrayOf(IBinder::class.java)
    val PARAM_PROFILE_INFO: Array<Class<*>> = arrayOf(
        Int::class.javaPrimitiveType!!,
        Array<String>::class.java,
        Array<String>::class.java,
        Int::class.javaPrimitiveType!!,
    )
    val PARAM_PAIRED_LIST: Array<Class<*>> = arrayOf(
        IntArray::class.java,
        Array<String>::class.java,
        Array<String>::class.java,
        IntArray::class.java,
    )

    private const val MAX_CACHE_ENTRIES = 256

    private class MethodKey(
        private val owner: Class<*>,
        private val name: String,
        private val parameterTypes: Array<out Class<*>>,
    ) {
        private val hash: Int = computeHash(owner, name, parameterTypes)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is MethodKey) return false
            return hash == other.hash &&
                owner === other.owner &&
                name == other.name &&
                parameterTypes.contentEquals(other.parameterTypes)
        }

        override fun hashCode(): Int = hash

        private companion object {
            fun computeHash(owner: Class<*>, name: String, types: Array<out Class<*>>): Int {
                var h = owner.hashCode()
                h = 31 * h + name.hashCode()
                h = 31 * h + types.contentHashCode()
                return h
            }
        }
    }

    private sealed class LookupResult {
        class Found(val method: Method) : LookupResult()
        object Missing : LookupResult()
    }

    private val cache = ConcurrentHashMap<MethodKey, LookupResult>()
    private val missCount = AtomicInteger(0)

    fun getMethod(
        targetClass: Class<*>,
        name: String,
        parameterTypes: Array<out Class<*>> = PARAM_EMPTY,
    ): Method = getMethodOrNull(targetClass, name, parameterTypes)
        ?: throw NoSuchMethodException(
            "${targetClass.name}.$name(${parameterTypes.joinToString { it.name }})",
        )

    fun getMethodOrNull(
        targetClass: Class<*>,
        name: String,
        parameterTypes: Array<out Class<*>> = PARAM_EMPTY,
    ): Method? {
        val key = MethodKey(targetClass, name, parameterTypes)
        cache[key]?.let { existing ->
            return (existing as? LookupResult.Found)?.method
        }
        missCount.incrementAndGet()
        val resolved = try {
            val method = targetClass.getMethod(name, *parameterTypes)
            method.isAccessible = true
            LookupResult.Found(method)
        } catch (_: NoSuchMethodException) {
            LookupResult.Missing
        }
        if (cache.size >= MAX_CACHE_ENTRIES) {
            cache.clear()
        }
        val stableKey = MethodKey(targetClass, name, parameterTypes.copyOf())
        val stored = cache.putIfAbsent(stableKey, resolved) ?: resolved
        return (stored as? LookupResult.Found)?.method
    }

    internal fun missCountForTesting(): Int = missCount.get()

    internal fun clearForTesting() {
        cache.clear()
        missCount.set(0)
    }
}

/**
 * Thread-confined reusable out-parameter containers for high-frequency ANW AIDL queries.
 *
 * Verified against stock `IAnwPhoneLink$Stub$Proxy` / `IAnwPhoneLink$Stub` (`AnwSdkService.apk`):
 * - `ANWBT_SocketGetDeviceInfobyIndexEx(int, out SocketConnectInfo[])` only writes `info.length`
 *   into `_data` and populates `info[0]` from `_reply.readTypedArray`.
 * - `ANWBT_SPPGetDeviceInfobyIndexEx(int, out int[], out String[], out String[], out BT_Service[])`
 *   only writes array lengths into `_data` and populates elements from `_reply`.
 * - `ANWBT_GetConnectedDeviceInfo(int, out String[], out String[], int)` and `ANWBT_GetPairedList`
 *   follow the same out-array contract.
 *
 * Every slot is cleared BEFORE the call and AGAIN in `finally` after extracting an immutable
 * result so stale data from slot N can never leak into slot N+1 even on early returns or errors.
 * When used inside `AnwSharedServiceBinding.callOnBinderThread`, each timed binder worker owns its
 * own `ThreadLocal` buffer, preventing data races even if a previous binder call timed out.
 */
internal object AnwQueryOutBuffers {
    private const val PAIRED_LIST_CAPACITY = 20

    private class ThreadBuffers {
        var socketInfoType: Class<*>? = null
        var socketInfoArray: Any? = null

        var sppServiceType: Class<*>? = null
        var sppServiceArray: Any? = null
        val sppConnectStatus = IntArray(1)
        val sppAddresses = arrayOfNulls<String>(1)
        val sppNames = arrayOfNulls<String>(1)

        val profileAddress = arrayOfNulls<String>(1)
        val profileName = arrayOfNulls<String>(1)

        val pairedCount = IntArray(1)
        val pairedNames = arrayOfNulls<String>(PAIRED_LIST_CAPACITY)
        val pairedAddresses = arrayOfNulls<String>(PAIRED_LIST_CAPACITY)
        val pairedCods = IntArray(PAIRED_LIST_CAPACITY)
    }

    private val localBuffers = object : ThreadLocal<ThreadBuffers>() {
        override fun initialValue(): ThreadBuffers = ThreadBuffers()
    }

    fun <R> withSocketInfoArray(type: Class<*>, block: (infosArray: Any) -> R): R {
        val holder = localBuffers.get()!!
        val infos = if (holder.socketInfoType === type && holder.socketInfoArray != null) {
            holder.socketInfoArray!!
        } else {
            ReflectArray.newInstance(type, 1).also {
                holder.socketInfoType = type
                holder.socketInfoArray = it
            }
        }
        ReflectArray.set(infos, 0, null)
        return try {
            block(infos)
        } finally {
            ReflectArray.set(infos, 0, null)
        }
    }

    fun <R> withSppQueryBuffers(
        serviceType: Class<*>,
        block: (
            connectStatus: IntArray,
            addresses: Array<String?>,
            names: Array<String?>,
            servicesArray: Any,
        ) -> R,
    ): R {
        val holder = localBuffers.get()!!
        val services = if (holder.sppServiceType === serviceType && holder.sppServiceArray != null) {
            holder.sppServiceArray!!
        } else {
            ReflectArray.newInstance(serviceType, 1).also {
                holder.sppServiceType = serviceType
                holder.sppServiceArray = it
            }
        }
        holder.sppConnectStatus[0] = 0
        holder.sppAddresses[0] = ""
        holder.sppNames[0] = ""
        ReflectArray.set(services, 0, null)
        return try {
            block(holder.sppConnectStatus, holder.sppAddresses, holder.sppNames, services)
        } finally {
            holder.sppConnectStatus[0] = 0
            holder.sppAddresses[0] = null
            holder.sppNames[0] = null
            ReflectArray.set(services, 0, null)
        }
    }

    fun <R> withProfileInfoBuffers(
        block: (address: Array<String?>, name: Array<String?>) -> R,
    ): R {
        val holder = localBuffers.get()!!
        holder.profileAddress[0] = null
        holder.profileName[0] = null
        return try {
            block(holder.profileAddress, holder.profileName)
        } finally {
            holder.profileAddress[0] = null
            holder.profileName[0] = null
        }
    }

    fun <R> withPairedListBuffers(
        block: (
            count: IntArray,
            names: Array<String?>,
            addresses: Array<String?>,
            cods: IntArray,
        ) -> R,
    ): R {
        val holder = localBuffers.get()!!
        holder.pairedCount[0] = 0
        Arrays.fill(holder.pairedNames, null)
        Arrays.fill(holder.pairedAddresses, null)
        Arrays.fill(holder.pairedCods, 0)
        return try {
            block(holder.pairedCount, holder.pairedNames, holder.pairedAddresses, holder.pairedCods)
        } finally {
            holder.pairedCount[0] = 0
            Arrays.fill(holder.pairedNames, null)
            Arrays.fill(holder.pairedAddresses, null)
            Arrays.fill(holder.pairedCods, 0)
        }
    }
}

/** Per-caller cancellation token that unblocks a waiting [AnwSharedServiceBinding.acquireBinder]. */
internal class BindCancelToken {
    @Volatile var cancelled: Boolean = false
        private set

    private val lock = Any()
    private val listeners = mutableListOf<() -> Unit>()

    fun onCancel(action: () -> Unit) {
        val runNow = synchronized(lock) {
            if (cancelled) {
                true
            } else {
                listeners += action
                false
            }
        }
        if (runNow) runCatching(action)
    }

    fun removeOnCancel(action: () -> Unit) {
        synchronized(lock) {
            listeners.remove(action)
        }
    }

    fun cancel() {
        val toRun = synchronized(lock) {
            if (cancelled) return
            cancelled = true
            listeners.toList().also { listeners.clear() }
        }
        toRun.forEach { runCatching(it) }
    }
}

internal data class AnwBoundProxy(
    val binder: IBinder,
    val proxy: Any,
)

/**
 * Process-scoped shared Binder manager for `com.anwsdk.service.AnwPhoneLink`.
 *
 * Eliminates repeated `bindService`/`unbindService` and worker-pool churn across:
 * - Stage 0 wireless pre-gate (`AnwSocketClient.proactivelyConnectKnownDevice`)
 * - Foreground Bluetooth auto-connector polling (`AnwSocketClient.readBluetoothSnapshot`)
 * - Wireless CarPlay RFCOMM bootstrap (`AnwSocketClient`)
 * - CarPlay A2DP/HFP audio suppression (`HsaeBluetoothAudio.AnwPhoneLinkA2dpBridge`)
 *
 * Safely handles `onServiceDisconnected`, `IBinder.DeathRecipient`, `Binder.isBinderAlive == false`,
 * and `DeadObjectException` by tearing down the dead connection, marking slot state dirty,
 * notifying per-session clients so they drop stale callbacks, and rebinding on the next request.
 */
internal class AnwSharedServiceBinding(
    private val resolveBindContext: (Context) -> Context = ::safeProcessBindContext,
    private val asInterface: (Context, IBinder) -> Any = ::defaultAnwAsInterface,
    private val loadAnwClass: (Context, String) -> Class<*> = ::defaultLoadAnwClass,
) {
    private class PendingBindAttempt(
        bindContext: Context,
        val connection: ServiceConnection,
    ) {
        val bindContextRef = WeakReference(bindContext)
        val monitor = Object()
        var waiters = 0
        @Volatile var completed = false
        @Volatile var failedError: IOException? = null

        fun markCompleted(error: IOException? = null) {
            synchronized(monitor) {
                if (error != null && failedError == null) {
                    failedError = error
                }
                completed = true
                monitor.notifyAll()
            }
        }
    }

    private data class StaleBinding(
        val contextRef: WeakReference<Context>?,
        val connection: ServiceConnection?,
        val binder: IBinder?,
        val deathRecipient: IBinder.DeathRecipient?,
    ) {
        fun cleanup() {
            val b = binder
            val r = deathRecipient
            if (b != null && r != null) {
                runCatching { b.unlinkToDeath(r, 0) }
            }
            val ctx = contextRef?.get()
            val conn = connection
            if (ctx != null && conn != null) {
                runCatching { ctx.unbindService(conn) }
            }
        }
    }

    private val lock = Any()
    private val proxyBuildLock = Any()
    private var boundContextRef: WeakReference<Context>? = null
    private var activeConnection: ServiceConnection? = null
    @Volatile private var remoteBinder: IBinder? = null
    private var tracksLiveness: Boolean = false
    private var deathRecipient: IBinder.DeathRecipient? = null
    @Volatile private var cachedProxyBinder: IBinder? = null
    @Volatile private var cachedProxy: Any? = null
    private var pendingAttempt: PendingBindAttempt? = null
    private val disconnectListeners = CopyOnWriteArrayList<() -> Unit>()

    /** Process-scoped 30-slot orphan cleanup policy synchronized with Binder lifecycle. */
    val slotScanPolicy = AnwOrphanSlotScanPolicy()

    // Bounded daemon pool reused across timed ANW binder calls so one wedged vendor transact
    // cannot block callers or trigger unbounded thread creation on KitKat.
    private val binderExecutor: ExecutorService = ThreadPoolExecutor(
        0,
        MAX_BINDER_THREADS,
        BINDER_THREAD_KEEP_ALIVE_SECONDS,
        TimeUnit.SECONDS,
        SynchronousQueue(),
    ) { runnable ->
        Thread(runnable, "niplay-anw-binder").apply { isDaemon = true }
    }

    fun addDisconnectListener(listener: () -> Unit) {
        disconnectListeners.addIfAbsent(listener)
    }

    fun removeDisconnectListener(listener: () -> Unit) {
        disconnectListeners.remove(listener)
    }

    fun loadVendorClass(context: Context, className: String): Class<*> =
        loadAnwClass(context, className)

    fun isServiceReachable(context: Context): Boolean {
        val targetContext = resolveBindContext(context)
        if (isBoundFor(targetContext)) return true
        val intent = Intent(ACTION).setPackage(PACKAGE)
        return runCatching {
            targetContext.packageManager?.resolveService(intent, 0) != null
        }.getOrDefault(false)
    }

    fun isBoundFor(context: Context): Boolean {
        val targetContext = resolveBindContext(context)
        return synchronized(lock) {
            val binder = remoteBinder
            binder != null &&
                boundContextRef?.get() === targetContext &&
                (!tracksLiveness || runCatching { binder.isBinderAlive }.getOrDefault(false))
        }
    }

    fun currentProxyIfAlive(expectedBinder: IBinder?): Any? {
        if (expectedBinder == null) return null
        return synchronized(lock) {
            if (remoteBinder === expectedBinder && cachedProxyBinder === expectedBinder) {
                if (!tracksLiveness || runCatching { expectedBinder.isBinderAlive }.getOrDefault(false)) {
                    cachedProxy
                } else {
                    null
                }
            } else {
                null
            }
        }
    }

    fun acquireBinder(
        context: Context,
        timeoutMillis: Long = DEFAULT_BIND_TIMEOUT_MILLIS,
        cancelToken: BindCancelToken? = null,
        onConnectionRegistered: ((ServiceConnection) -> Unit)? = null,
    ): IBinder {
        if (cancelToken?.cancelled == true) {
            throw IOException("ANW PhoneLink client is closed")
        }
        val targetContext = resolveBindContext(context)
        val staleToClean = mutableListOf<StaleBinding>()
        var supersededPending: PendingBindAttempt? = null
        var notifyDead = false
        val attempt: PendingBindAttempt
        val shouldBind: Boolean

        synchronized(lock) {
            if (cancelToken?.cancelled == true) {
                throw IOException("ANW PhoneLink client is closed")
            }
            val currentBinder = remoteBinder
            if (currentBinder != null) {
                val contextMatches = boundContextRef?.get() === targetContext
                val alive = !tracksLiveness || runCatching { currentBinder.isBinderAlive }.getOrDefault(false)
                if (contextMatches && alive) {
                    activeConnection?.let { conn -> onConnectionRegistered?.invoke(conn) }
                    return currentBinder
                }
                detachActiveLocked()?.let { staleToClean += it }
                notifyDead = contextMatches && !alive
            }

            val existingPending = pendingAttempt
            if (existingPending != null && existingPending.bindContextRef.get() === targetContext) {
                existingPending.waiters += 1
                attempt = existingPending
                shouldBind = false
            } else {
                if (existingPending != null) {
                    staleToClean += StaleBinding(
                        existingPending.bindContextRef,
                        existingPending.connection,
                        null,
                        null,
                    )
                    supersededPending = existingPending
                    pendingAttempt = null
                    if (activeConnection === existingPending.connection) {
                        activeConnection = null
                        boundContextRef = null
                    }
                }
                lateinit var connection: ServiceConnection
                val newAttempt = PendingBindAttempt(
                    bindContext = targetContext,
                    connection = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                            handleServiceConnected(this, targetContext, service)
                        }

                        override fun onServiceDisconnected(name: ComponentName?) {
                            invalidateBinding(
                                expectedBinder = null,
                                expectedConnection = this,
                                notifyListeners = true,
                            )
                        }
                    }.also { connection = it },
                )
                newAttempt.waiters = 1
                pendingAttempt = newAttempt
                activeConnection = connection
                boundContextRef = WeakReference(targetContext)
                attempt = newAttempt
                shouldBind = true
            }
        }

        supersededPending?.markCompleted(IOException("ANW PhoneLink binding superseded"))
        staleToClean.forEach { it.cleanup() }
        if (notifyDead) {
            slotScanPolicy.markDirty()
            notifyDisconnectListeners()
        }
        onConnectionRegistered?.invoke(attempt.connection)

        if (shouldBind) {
            val bound = try {
                // Package-pinned so the action intent cannot resolve into another app's service.
                targetContext.bindService(
                    Intent(ACTION).setPackage(PACKAGE),
                    attempt.connection,
                    Context.BIND_AUTO_CREATE,
                )
            } catch (error: Exception) {
                val ioError = IOException(
                    "ANW PhoneLink service bind failed: ${error.message ?: error.javaClass.simpleName}",
                    error,
                )
                failPendingBind(attempt, ioError, decrementWaiter = true)
                throw ioError
            }
            if (!bound) {
                val ioError = IOException("ANW PhoneLink service is unavailable (bindService returned false)")
                failPendingBind(attempt, ioError, decrementWaiter = true)
                throw ioError
            }
        }

        val wakeOnCancel: () -> Unit = {
            synchronized(attempt.monitor) { attempt.monitor.notifyAll() }
        }
        cancelToken?.onCancel(wakeOnCancel)
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(0L))
        var interrupted = false
        try {
            synchronized(attempt.monitor) {
                while (!attempt.completed && cancelToken?.cancelled != true) {
                    val remainingNanos = deadlineNanos - System.nanoTime()
                    if (remainingNanos <= 0L) break
                    val waitMs = remainingNanos / 1_000_000L
                    val waitNs = (remainingNanos % 1_000_000L).toInt()
                    attempt.monitor.wait(waitMs, waitNs)
                }
            }
        } catch (_: InterruptedException) {
            interrupted = true
            Thread.currentThread().interrupt()
        } finally {
            cancelToken?.removeOnCancel(wakeOnCancel)
        }

        var unbindPending: ServiceConnection? = null
        val result: IBinder?
        val errorToThrow: IOException?

        synchronized(lock) {
            attempt.waiters = (attempt.waiters - 1).coerceAtLeast(0)
            when {
                interrupted -> {
                    unbindPending = detachPendingIfLastWaiterLocked(attempt)
                    result = null
                    errorToThrow = IOException("Interrupted waiting for AnwPhoneLink binding")
                }
                cancelToken?.cancelled == true -> {
                    unbindPending = detachPendingIfLastWaiterLocked(attempt)
                    result = null
                    errorToThrow = IOException("ANW PhoneLink client is closed")
                }
                attempt.failedError != null -> {
                    result = null
                    errorToThrow = attempt.failedError
                }
                attempt.completed -> {
                    val live = remoteBinder
                    if (live != null && activeConnection === attempt.connection) {
                        result = live
                        errorToThrow = null
                    } else {
                        result = null
                        errorToThrow = IOException("ANW PhoneLink binder disconnected during binding")
                    }
                }
                else -> {
                    unbindPending = detachPendingIfLastWaiterLocked(attempt)
                    result = null
                    errorToThrow = IOException("Timed out waiting for AnwPhoneLink binding")
                }
            }
        }

        unbindPending?.let { conn -> runCatching { targetContext.unbindService(conn) } }
        if (errorToThrow != null) throw errorToThrow
        return result!!
    }

    fun acquireProxy(
        context: Context,
        timeoutMillis: Long = DEFAULT_BIND_TIMEOUT_MILLIS,
        cancelToken: BindCancelToken? = null,
        onConnectionRegistered: ((ServiceConnection) -> Unit)? = null,
    ): AnwBoundProxy {
        val binder = acquireBinder(context, timeoutMillis, cancelToken, onConnectionRegistered)
        synchronized(lock) {
            val cached = cachedProxy
            if (cached != null && cachedProxyBinder === binder && remoteBinder === binder) {
                return AnwBoundProxy(binder, cached)
            }
        }
        synchronized(proxyBuildLock) {
            synchronized(lock) {
                val cached = cachedProxy
                if (cached != null && cachedProxyBinder === binder && remoteBinder === binder) {
                    return AnwBoundProxy(binder, cached)
                }
            }
            val proxy = asInterface(context, binder)
            synchronized(lock) {
                if (remoteBinder === binder) {
                    cachedProxyBinder = binder
                    cachedProxy = proxy
                }
            }
            return AnwBoundProxy(binder, proxy)
        }
    }

    fun onBinderCallFailed(binder: IBinder?, error: Throwable?) {
        if (binder == null) return
        if (isDeadObjectException(error)) {
            invalidateBinding(expectedBinder = binder, expectedConnection = null, notifyListeners = true)
        }
    }

    fun <T> callOnBinderThread(
        timeoutMillis: Long,
        description: String,
        onLateSuccess: ((T) -> Unit)? = null,
        call: () -> T,
    ): T {
        val stateLock = Any()
        var timedOut = false
        var hasResult = false
        var lateResult: T? = null
        val future = try {
            binderExecutor.submit<T> {
                val result = call()
                val runLate = synchronized(stateLock) {
                    if (timedOut) {
                        true
                    } else {
                        hasResult = true
                        lateResult = result
                        false
                    }
                }
                if (runLate && onLateSuccess != null) {
                    runCatching { onLateSuccess(result) }
                }
                result
            }
        } catch (rejected: RejectedExecutionException) {
            throw IOException("ANW $description binder executor saturated", rejected)
        }
        return try {
            future.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (timeout: TimeoutException) {
            val (shouldRunLate, captured) = synchronized(stateLock) {
                timedOut = true
                if (hasResult) true to lateResult else false to null
            }
            if (shouldRunLate && onLateSuccess != null) {
                @Suppress("UNCHECKED_CAST")
                runCatching { onLateSuccess(captured as T) }
            }
            future.cancel(true)
            throw IOException("ANW $description binder call timed out after ${timeoutMillis}ms", timeout)
        } catch (execution: ExecutionException) {
            throw execution.cause as? Exception ?: execution
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("ANW $description binder call interrupted", interrupted)
        }
    }

    fun unbind() {
        val stale: StaleBinding?
        val pending: PendingBindAttempt?
        synchronized(lock) {
            pending = pendingAttempt
            pendingAttempt = null
            stale = detachActiveLocked()
        }
        pending?.markCompleted(IOException("ANW PhoneLink binding unbound"))
        stale?.cleanup()
        slotScanPolicy.markDirty()
    }

    internal fun resetForTesting() {
        unbind()
        disconnectListeners.clear()
        slotScanPolicy.reset()
    }

    private fun handleServiceConnected(
        connection: ServiceConnection,
        targetContext: Context,
        service: IBinder?,
    ) {
        if (service == null) {
            val attemptToFail: PendingBindAttempt?
            val shouldUnbind: Boolean
            synchronized(lock) {
                if (activeConnection !== connection) return
                attemptToFail = pendingAttempt?.takeIf { it.connection === connection }
                pendingAttempt = null
                activeConnection = null
                boundContextRef = null
                shouldUnbind = true
            }
            if (shouldUnbind) {
                runCatching { targetContext.unbindService(connection) }
            }
            attemptToFail?.markCompleted(
                IOException("ANW PhoneLink binder missing after onServiceConnected"),
            )
            return
        }

        // Link death notification BEFORE publishing remoteBinder or waking waiters so a binder
        // that is already dead at onServiceConnected never slips out to a waiting caller.
        val isStillActive = synchronized(lock) { activeConnection === connection }
        if (!isStillActive) return

        val recipient = IBinder.DeathRecipient {
            invalidateBinding(
                expectedBinder = service,
                expectedConnection = connection,
                notifyListeners = true,
            )
        }
        var linkedRecipient: IBinder.DeathRecipient? = recipient
        try {
            service.linkToDeath(recipient, 0)
        } catch (dead: DeadObjectException) {
            val pendingToFail: PendingBindAttempt?
            val shouldUnbind: Boolean
            synchronized(lock) {
                if (activeConnection !== connection) return
                pendingToFail = pendingAttempt?.takeIf { it.connection === connection }
                pendingAttempt = null
                detachActiveLocked()
                shouldUnbind = true
            }
            if (shouldUnbind) {
                runCatching { targetContext.unbindService(connection) }
            }
            slotScanPolicy.markDirty()
            pendingToFail?.markCompleted(IOException("ANW PhoneLink binder died during connect", dead))
            notifyDisconnectListeners()
            return
        } catch (_: RemoteException) {
            linkedRecipient = null
        } catch (_: Throwable) {
            linkedRecipient = null
        }

        val liveAtConnect = runCatching { service.isBinderAlive }.getOrDefault(false)
        val pendingToWake: PendingBindAttempt?
        val becameStale: Boolean
        synchronized(lock) {
            if (activeConnection !== connection) {
                pendingToWake = null
                becameStale = true
            } else {
                remoteBinder = service
                tracksLiveness = liveAtConnect
                deathRecipient = linkedRecipient
                cachedProxyBinder = null
                cachedProxy = null
                pendingToWake = pendingAttempt?.takeIf { it.connection === connection }
                pendingAttempt = null
                becameStale = false
            }
        }
        if (becameStale) {
            if (linkedRecipient != null) {
                runCatching { service.unlinkToDeath(linkedRecipient, 0) }
            }
            return
        }
        pendingToWake?.markCompleted(null)
    }

    private fun failPendingBind(
        attempt: PendingBindAttempt,
        error: IOException,
        decrementWaiter: Boolean,
    ) {
        synchronized(lock) {
            if (decrementWaiter) {
                attempt.waiters = (attempt.waiters - 1).coerceAtLeast(0)
            }
            if (pendingAttempt === attempt) {
                pendingAttempt = null
            }
            if (activeConnection === attempt.connection) {
                activeConnection = null
                boundContextRef = null
                remoteBinder = null
                tracksLiveness = false
                deathRecipient = null
                cachedProxyBinder = null
                cachedProxy = null
            }
        }
        attempt.markCompleted(error)
    }

    private fun detachPendingIfLastWaiterLocked(attempt: PendingBindAttempt): ServiceConnection? {
        if (!attempt.completed && attempt.waiters == 0 && pendingAttempt === attempt) {
            pendingAttempt = null
            if (activeConnection === attempt.connection) {
                activeConnection = null
                boundContextRef = null
                remoteBinder = null
                tracksLiveness = false
                deathRecipient = null
                cachedProxyBinder = null
                cachedProxy = null
            }
            return attempt.connection
        }
        return null
    }

    private fun detachActiveLocked(): StaleBinding? {
        val conn = activeConnection
        val ctxRef = boundContextRef
        val binder = remoteBinder
        val recipient = deathRecipient
        activeConnection = null
        boundContextRef = null
        remoteBinder = null
        tracksLiveness = false
        deathRecipient = null
        cachedProxyBinder = null
        cachedProxy = null
        return if (conn != null || binder != null) {
            StaleBinding(ctxRef, conn, binder, recipient)
        } else {
            null
        }
    }

    private fun invalidateBinding(
        expectedBinder: IBinder?,
        expectedConnection: ServiceConnection?,
        notifyListeners: Boolean,
    ) {
        val stale: StaleBinding?
        val pending: PendingBindAttempt?
        synchronized(lock) {
            if (expectedConnection != null && activeConnection !== expectedConnection) return
            if (expectedBinder != null && remoteBinder !== expectedBinder) return
            if (activeConnection == null && remoteBinder == null) return
            pending = pendingAttempt?.takeIf {
                expectedConnection == null || it.connection === expectedConnection
            }
            if (pending != null) {
                pendingAttempt = null
            }
            stale = detachActiveLocked()
        }
        pending?.markCompleted(IOException("ANW PhoneLink service disconnected"))
        stale?.cleanup()
        slotScanPolicy.markDirty()
        if (notifyListeners) {
            notifyDisconnectListeners()
        }
    }

    private fun notifyDisconnectListeners() {
        for (listener in disconnectListeners) {
            runCatching(listener)
        }
    }

    companion object {
        const val ACTION = "com.anwsdk.service.AnwPhoneLink"
        const val PACKAGE = "com.anwsdk.service"
        const val DEFAULT_BIND_TIMEOUT_MILLIS = 3_000L
        private const val MAX_BINDER_THREADS = 6
        private const val BINDER_THREAD_KEEP_ALIVE_SECONDS = 30L

        val shared = AnwSharedServiceBinding()

        internal fun resetForTesting() {
            shared.resetForTesting()
        }

        private fun defaultLoadAnwClass(context: Context, className: String): Class<*> =
            HsaeAutosdk.anwSdkClassLoader(context).loadClass(className)

        private fun defaultAnwAsInterface(context: Context, binder: IBinder): Any {
            val stubClass = defaultLoadAnwClass(context, "com.anwsdk.service.IAnwPhoneLink\$Stub")
            val asInterfaceMethod = AnwServiceMethodCache.getMethod(
                stubClass,
                "asInterface",
                AnwServiceMethodCache.PARAM_IBINDER,
            )
            return asInterfaceMethod.invoke(null, binder)
                ?: throw IOException("IAnwPhoneLink.Stub.asInterface returned null")
        }
    }
}
