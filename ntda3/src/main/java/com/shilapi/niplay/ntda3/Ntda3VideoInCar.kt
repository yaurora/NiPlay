package com.shilapi.niplay.ntda3

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.shilapi.xcertplay.airplay.CarPlayMediaButton
import com.shilapi.xcertplay.airplay.VideoInCar
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayVideoListener
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class Ntda3VideoInCarStatus(
    val attached: Boolean = false,
    val negotiated: Boolean? = null,
    val allowed: Boolean = false,
    val parkedReason: Ntda3ParkedReason? = null,
    val lastFailureReason: Ntda3VideoFailureReason? = null,
    val lastFailureDetail: String? = null,
)

/**
 * iOS 26.4+/27 VideoInCar coordinator for NTDA3 (100% API 19 safe).
 * Receives iPhone queue/playback commands on a CarPlay session, bridges app custom schemes via
 * `unhandledURL` and modern HTTPS/HLS via [Ntda3VideoProxyServer], and drives
 * [Ntda3VideoPlayerActivity] while [VideoInCar.allowed] stays true.
 */
internal object Ntda3VideoInCar : CarPlayVideoListener {
    private const val TAG = "NiPlay-Video"
    const val SKIP_MILLIS = 10_000
    private const val URL_TIMEOUT_SECONDS = 10L

    /** What the iPhone answered to [resolveOnIphone]. */
    internal class LoadedUrl(
        val status: Int?,
        val data: ByteArray?,
        val location: String?,
        val contentType: String? = null,
    )

    private class PendingUrlRequest {
        val latch = CountDownLatch(1)
        val response = AtomicReference<Map<*, *>?>()
        @Volatile var cancelled = false

        fun complete(value: Map<*, *>) {
            response.set(value)
            latch.countDown()
        }

        fun cancel() {
            cancelled = true
            latch.countDown()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val sender = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ntda3-video-in-car").apply { isDaemon = true }
    }
    private val proxyLock = Any()
    private val statusListenerLock = Any()
    @Volatile private var proxyServer: Ntda3VideoProxyServer? = null
    @Volatile internal var proxyFactoryForTest: (() -> Ntda3VideoProxyServer?)? = null

    @Volatile private var appContext: Context? = null
    @Volatile private var controller: CarPlayController? = null
    @Volatile private var readParkedDecisionProvider: () -> Ntda3ParkedDecision = {
        Ntda3ParkedDecision(null, Ntda3ParkedReason.NO_SIGNAL)
    }
    @Volatile private var diagnosticCallback: ((String) -> Unit)? = null
    @Volatile private var statusListener: ((Ntda3VideoInCarStatus) -> Unit)? = null

    @Volatile private var streamId: Long? = null
    @Volatile private var itemUuid: Any? = null
    @Volatile var url: String? = null
        private set
    @Volatile var streaming: Boolean = false
        private set
    @Volatile var startMillis: Int = 0
        private set
    @Volatile var playing: Boolean = false
        private set
    @Volatile var pendingSeekMillis: Int? = null
    @Volatile internal var launchPending: Boolean = false

    @Volatile private var negotiatedState: Boolean? = null
    @Volatile private var lastParkedReason: Ntda3ParkedReason? = null
    @Volatile internal var lastFailureReason: Ntda3VideoFailureReason? = null
        private set
    @Volatile internal var lastFailureDetail: String? = null
        private set

    private val pendingUrls = ConcurrentHashMap<Long, PendingUrlRequest>()
    private val nextUrlRequest = AtomicLong(1)

    private var activityRef: WeakReference<Ntda3VideoPlayerActivity>? = null
    var activity: Ntda3VideoPlayerActivity?
        get() = activityRef?.get()
        set(value) {
            activityRef = value?.let(::WeakReference)
        }

    fun setStatusListener(listener: ((Ntda3VideoInCarStatus) -> Unit)?) {
        synchronized(statusListenerLock) {
            statusListener = listener
        }
        listener?.invoke(currentStatus())
    }

    fun clearStatusListener(listener: (Ntda3VideoInCarStatus) -> Unit) {
        synchronized(statusListenerLock) {
            if (statusListener === listener) {
                statusListener = null
            }
        }
    }

    fun currentStatus(): Ntda3VideoInCarStatus = Ntda3VideoInCarStatus(
        attached = controller != null,
        negotiated = negotiatedState,
        allowed = VideoInCar.allowed,
        parkedReason = lastParkedReason,
        lastFailureReason = lastFailureReason,
        lastFailureDetail = lastFailureDetail,
    )

    fun attach(context: Context, next: CarPlayController, readParkedProvider: () -> Boolean?) {
        attach(
            context = context,
            next = next,
            onDiagnostic = null,
            evaluateParkedProvider = {
                val parked = readParkedProvider()
                val reason = when (parked) {
                    true -> Ntda3ParkedReason.PARKED
                    false -> Ntda3ParkedReason.BRAKE_RELEASED
                    null -> Ntda3ParkedReason.NO_SIGNAL
                }
                Ntda3ParkedDecision(parked, reason)
            },
        )
    }

    fun attach(
        context: Context,
        next: CarPlayController,
        onDiagnostic: ((String) -> Unit)?,
        evaluateParkedProvider: () -> Ntda3ParkedDecision,
    ) {
        appContext = context.applicationContext
        controller = next
        diagnosticCallback = onDiagnostic
        readParkedDecisionProvider = evaluateParkedProvider
        negotiatedState = null
        lastParkedReason = null
        lastFailureReason = null
        lastFailureDetail = null
        next.videoListener = this
        notifyStatusChanged()
    }

    fun detach(target: CarPlayController? = null) {
        if (target != null && controller != null && controller !== target) return
        main.removeCallbacksAndMessages(null)
        cancelPendingUrls()
        closeProxy()
        resetStateLocked()
        target?.videoListener = null
        controller = null
        diagnosticCallback = null
        readParkedDecisionProvider = { Ntda3ParkedDecision(null, Ntda3ParkedReason.NO_SIGNAL) }
        appContext = null
        val current = activity
        if (current != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                current.finish()
            } else {
                main.post { current.finish() }
            }
        }
        notifyStatusChanged()
    }

    fun isPlayerVisible(): Boolean =
        activity?.let { !it.isFinishing && !it.isDestroyed } == true

    /**
     * Returns a loopback proxy URL for [Ntda3VideoPlayerActivity] (`MediaPlayer`) so custom iOS
     * app schemes (`unhandledURL`), modern HTTPS (TLSv1.2+), and HLS playlists work on API 19.
     */
    fun playbackUrlForPlayer(): String? {
        val rawUrl = url ?: return null
        val proxy = ensureProxyStarted()
        if (proxy == null) {
            lastFailureReason = Ntda3VideoFailureReason.UNKNOWN
            lastFailureDetail = "local video proxy failed to start"
            logDiagnostic("VideoInCar local video proxy failed to start; aborting playback")
            notifyStatusChanged()
            return null
        }
        return proxy.buildPlaybackUrl(rawUrl, streaming)
    }

    override fun readParked(): Boolean? {
        val decision = readParkedDecisionProvider()
        if (lastParkedReason != decision.reason) {
            lastParkedReason = decision.reason
            notifyStatusChanged()
        }
        return decision.parked
    }

    override fun onVideoNegotiated(negotiated: Boolean) {
        negotiatedState = negotiated
        logDiagnostic("VideoInCar SETUP negotiated=$negotiated")
        notifyStatusChanged()
    }

    override fun onVideoAllowedChanged(allowed: Boolean) {
        notifyStatusChanged()
        if (!allowed) main.post { closePlayer("the car is no longer parked") }
    }

    override fun onVideoSessionEnded() {
        negotiatedState = null
        main.post {
            stop()
            streamId = null
            notifyStatusChanged()
        }
    }

    override fun onVideoUiRequested() {
        main.post { show() }
    }

    override fun onVideoMessage(streamId: Long, message: Map<String, Any?>) {
        main.post { handle(streamId, message) }
    }

    fun onMediaKey(index: Int): Boolean {
        val player = activity ?: return false
        val dispatch = {
            when (index) {
                CarPlayMediaButton.NEXT -> player.skip(SKIP_MILLIS)
                CarPlayMediaButton.PREVIOUS -> player.skip(-SKIP_MILLIS)
                else -> setPlaying(!playing)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatch()
        } else {
            main.post(dispatch)
        }
        return true
    }

    fun setPlaying(next: Boolean) {
        playing = next
        activity?.applyRate()
        streamId?.let { reply(it, VideoInCar.playbackStateNotification(next, itemUuid)) }
    }

    fun onPlayerFailed(code: Int) {
        val failureReason = lastFailureReason ?: when (code) {
            VideoInCar.ERROR_NETWORK -> Ntda3VideoFailureReason.NO_NETWORK
            VideoInCar.ERROR_DECODER -> Ntda3VideoFailureReason.DECODER
            else -> Ntda3VideoFailureReason.UNKNOWN
        }
        val effectiveCode = when (failureReason) {
            Ntda3VideoFailureReason.FAIRPLAY_DRM,
            Ntda3VideoFailureReason.UNSUPPORTED_SCHEME, -> VideoInCar.ERROR_INCOMPATIBLE_ASSET
            Ntda3VideoFailureReason.NO_NETWORK,
            Ntda3VideoFailureReason.TLS_ERROR,
            Ntda3VideoFailureReason.IPHONE_TIMEOUT,
            Ntda3VideoFailureReason.UPSTREAM_HTTP, -> VideoInCar.ERROR_NETWORK
            else -> code
        }
        lastFailureReason = failureReason
        if (lastFailureDetail == null) lastFailureDetail = "code=$effectiveCode"
        Log.w(TAG, "video item cannot play code=$effectiveCode reason=$failureReason detail=$lastFailureDetail")
        logDiagnostic("VideoInCar playback failed reason=$failureReason code=$effectiveCode")
        notifyStatusChanged()
        streamId?.let { reply(it, VideoInCar.errorNotification(itemUuid, effectiveCode)) }
        appContext?.let { ctx ->
            val toastRes = when (failureReason) {
                Ntda3VideoFailureReason.FAIRPLAY_DRM -> R.string.niplay_video_fairplay_unsupported
                Ntda3VideoFailureReason.NO_NETWORK -> R.string.niplay_video_no_internet
                else -> R.string.niplay_video_cannot_play
            }
            val toast = {
                Toast.makeText(ctx, toastRes, Toast.LENGTH_LONG).show()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) toast() else main.post(toast)
        }
        stop()
    }

    fun onPlayerClosed(positionMillis: Int?) {
        positionMillis?.let { startMillis = it }
        if (playing) setPlaying(false)
    }

    /**
     * Asks the iPhone to load a custom-scheme URL through its app resource loader (`unhandledURL`),
     * using pure API-19 [CountDownLatch] synchronization (no API-24 `CompletableFuture`).
     * Blocking; must only be invoked from a proxy worker thread.
     */
    internal fun resolveOnIphone(targetUrl: String): LoadedUrl? {
        val stream = streamId ?: return null
        val uuid = itemUuid
        val id = nextUrlRequest.getAndIncrement()
        val pending = PendingUrlRequest()
        pendingUrls[id] = pending
        val message = linkedMapOf<String, Any?>(
            "type" to "unhandledURL",
            "kind" to "request",
            "request" to linkedMapOf(
                "FCUP_Response_URL" to targetUrl,
                "FCUP_Response_IsContentKeyRequest" to false,
                "FCUP_Response_RequestID" to id,
            ),
        )
        if (uuid != null) {
            message["item"] = linkedMapOf("uuid" to uuid)
        }
        reply(stream, message, onSendFailed = { pending.cancel() })
        val scheme = runCatching { Uri.parse(targetUrl).scheme }.getOrNull().orEmpty()
        Log.i(TAG, "asked iPhone to load $scheme URL request=$id")
        val response = try {
            val completed = pending.latch.await(URL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!completed || pending.cancelled) {
                Log.w(TAG, "no iPhone unhandledURL answer for request=$id")
                null
            } else {
                pending.response.get()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } finally {
            pendingUrls.remove(id)
        }
        response ?: return null
        val headers = response["FCUP_Response_Headers"] as? Map<*, *>
        val location = (headers?.get("Location") ?: headers?.get("location")) as? String
        val contentType = (headers?.get("Content-Type") ?: headers?.get("content-type")) as? String
        return LoadedUrl(
            status = (response["FCUP_Response_StatusCode"] as? Number)?.toInt(),
            data = response["FCUP_Response_Data"] as? ByteArray,
            location = location,
            contentType = contentType,
        )
    }

    internal fun handleForTest(streamId: Long, message: Map<String, Any?>) = handle(streamId, message)

    internal fun resetForTest() {
        cancelPendingUrls()
        closeProxy()
        proxyFactoryForTest = null
        resetStateLocked()
        controller = null
        diagnosticCallback = null
        synchronized(statusListenerLock) {
            statusListener = null
        }
        readParkedDecisionProvider = { Ntda3ParkedDecision(null, Ntda3ParkedReason.NO_SIGNAL) }
        appContext = null
        activityRef = null
    }

    private fun handle(streamId: Long, message: Map<String, Any?>) {
        this.streamId = streamId
        val request = message["kind"] == "request"
        when (val type = message["type"] as? String) {
            "insertPlayQueueItem" -> {
                val item = VideoInCar.parseItem(message, iphoneLoadsAppSchemes = true)
                if (item == null) {
                    val rawItem = message["item"] as? Map<*, *>
                    val rawUuid = rawItem?.get("uuid")
                    val rawLoc = rawItem?.get("Content-Location") as? String
                    val scheme = rawLoc?.substringBefore(':', "")?.lowercase(Locale.US).orEmpty()
                    lastFailureReason = if (scheme == "skd") {
                        Ntda3VideoFailureReason.FAIRPLAY_DRM
                    } else {
                        Ntda3VideoFailureReason.UNSUPPORTED_SCHEME
                    }
                    lastFailureDetail = "rejected scheme=$scheme"
                    Log.w(TAG, "queue item scheme unsupported ($scheme); reporting incompatible asset")
                    logDiagnostic("VideoInCar rejected item scheme=$scheme")
                    notifyStatusChanged()
                    reply(streamId, VideoInCar.errorNotification(rawUuid, VideoInCar.ERROR_INCOMPATIBLE_ASSET))
                    return
                }
                cancelPendingUrls()
                lastFailureReason = null
                lastFailureDetail = null
                url = item.url
                itemUuid = item.uuid
                val queued = message["item"] as? Map<*, *>
                streaming = queued?.get("mediaType") == "streaming"
                startMillis = item.startMillis
                pendingSeekMillis = null
                val scheme = item.url.substringBefore(':', "").lowercase(Locale.US)
                logDiagnostic("VideoInCar queued scheme=$scheme streaming=$streaming")
                notifyStatusChanged()
                activity?.load()
            }
            "setRate" -> {
                playing = ((message["rate"] as? Number)?.toDouble() ?: 0.0) > 0.0
                if (playing && VideoInCar.allowed && !isPlayerVisible()) show()
                activity?.applyRate()
            }
            "seek" -> {
                VideoInCar.seekMillis(message)?.let {
                    pendingSeekMillis = it
                    activity?.applySeek()
                }
                if (request) reply(streamId, VideoInCar.seekResponse(message["messageID"]))
            }
            "playbackInfo" -> if (request) {
                reply(streamId, VideoInCar.playbackInfoResponse(message["messageID"], itemUuid, playerState()))
            }
            "property" -> if (request) {
                reply(streamId, VideoInCar.propertyResponse(message["messageID"], message["property"], playerState()))
            }
            "unhandledURL" -> onUrlLoaded(message)
            "stop", "removePlayQueueItem" -> stop()
            "setProperty" -> Unit
            else -> Log.i(TAG, "video message $type keys=${message.keys}")
        }
    }

    private fun onUrlLoaded(message: Map<String, Any?>) {
        val response = message["response"] as? Map<*, *> ?: return
        val id = (response["FCUP_Response_RequestID"] as? Number)?.toLong() ?: return
        Log.i(TAG, "iPhone unhandledURL answer request=$id responseKeys=${response.keys}")
        pendingUrls[id]?.complete(response)
    }

    private fun ensureProxyStarted(): Ntda3VideoProxyServer? = synchronized(proxyLock) {
        proxyServer?.takeIf { it.port > 0 }?.let { return it }
        val customFactory = proxyFactoryForTest
        val created = if (customFactory != null) {
            customFactory() ?: return null
        } else {
            Ntda3VideoProxyServer(
                resolveOnIphone = ::resolveOnIphone,
                onFailure = { reason, detail ->
                    lastFailureReason = reason
                    lastFailureDetail = detail
                    logDiagnostic("VideoInCar proxy failure reason=$reason ($detail)")
                    notifyStatusChanged()
                },
                openConnection = { url ->
                    (url.openConnection() as HttpURLConnection).also { conn ->
                        appContext?.let { ctx -> Ntda3OtaTls.configure(conn, ctx) }
                    }
                },
            )
        }
        return runCatching {
            created.start()
            proxyServer = created
            created
        }.onFailure { error ->
            Log.w(TAG, "Failed to start local video proxy", error)
            created.close()
        }.getOrNull()
    }

    private fun closeProxy() {
        val existing = synchronized(proxyLock) {
            proxyServer.also { proxyServer = null }
        }
        runCatching { existing?.close() }
    }

    private fun cancelPendingUrls() {
        val entries = ArrayList<PendingUrlRequest>()
        val iterator = pendingUrls.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            entries.add(entry.value)
            iterator.remove()
        }
        entries.forEach { it.cancel() }
    }

    private fun playerState(): VideoInCar.PlayerState? =
        activity?.state() ?: url?.let { VideoInCar.PlayerState(false, false, startMillis / 1000.0, 0.0, 0.0) }

    private fun reply(streamId: Long, message: Map<String, Any?>, onSendFailed: (() -> Unit)? = null) {
        val target = controller
        if (target == null) {
            onSendFailed?.invoke()
            return
        }
        sender.execute {
            val sent = runCatching { target.sendVideoMessage(streamId, message) }
                .onFailure { Log.w(TAG, "reply ${message["type"]} failed: ${it.javaClass.simpleName}") }
                .getOrDefault(false)
            if (!sent) {
                Log.w(TAG, "reply ${message["type"]} not sent")
                onSendFailed?.invoke()
            }
        }
    }

    private fun show() {
        val context = appContext ?: return
        when {
            url == null -> Log.w(TAG, "video player requested without a playable item")
            !VideoInCar.allowed -> Log.w(TAG, "video player requested while not parked")
            isPlayerVisible() || launchPending -> Unit
            else -> {
                launchPending = true
                try {
                    context.startActivity(
                        Intent(context, Ntda3VideoPlayerActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    )
                } catch (error: Throwable) {
                    launchPending = false
                    throw error
                }
            }
        }
    }

    private fun closePlayer(reason: String) {
        launchPending = false
        val player = activity ?: return
        Log.i(TAG, "closing video player: $reason")
        player.finish()
    }

    private fun stop() {
        launchPending = false
        cancelPendingUrls()
        closeProxy()
        url = null
        itemUuid = null
        streaming = false
        playing = false
        pendingSeekMillis = null
        activity?.finish()
    }

    private fun resetStateLocked() {
        launchPending = false
        streamId = null
        itemUuid = null
        url = null
        streaming = false
        startMillis = 0
        playing = false
        pendingSeekMillis = null
        negotiatedState = null
        lastParkedReason = null
        lastFailureReason = null
        lastFailureDetail = null
    }

    private fun logDiagnostic(message: String) {
        diagnosticCallback?.invoke(message)
    }

    private fun notifyStatusChanged() {
        val listener = statusListener ?: return
        val snapshot = currentStatus()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener(snapshot)
        } else {
            main.post { statusListener?.invoke(currentStatus()) }
        }
    }
}
