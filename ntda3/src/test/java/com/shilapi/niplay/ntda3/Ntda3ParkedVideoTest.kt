package com.shilapi.niplay.ntda3

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.KeyEvent
import android.widget.TextView
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.BplistCodec
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.airplay.VideoInCar
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.CarPlayRuntimeConfig
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class Ntda3ParkedVideoTest {
    private lateinit var identityDirectory: File

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
        Ntda3VideoInCar.resetForTest()
        VideoInCar.allowed = false
        identityDirectory = LocalMfiAuthenticationClient.directory(app)
        identityDirectory.mkdirs()
    }

    @After
    fun tearDown() {
        Ntda3VideoInCar.resetForTest()
        VideoInCar.allowed = false
        identityDirectory.deleteRecursively()
    }

    @Test
    fun resolveParkedStateSafetyMatrixIsFailClosed() {
        assertEquals(Ntda3ParkedDecision(null, Ntda3ParkedReason.NO_SIGNAL), evaluateParkedState(null))
        assertNull(resolveParkedState(null))

        // Real P350 stationary cold-boot: MCU reports engaged handbrake (65H.BRAKE=1) while
        // 65H.AUTO_SPEED stays unemitted (speedKmh = null). Must evaluate as parked.
        assertEquals(
            Ntda3ParkedDecision(true, Ntda3ParkedReason.PARKED, null),
            evaluateParkedState(VehicleSignals(speedKmh = null, handbrakeState = 1)),
        )
        assertEquals(true, resolveParkedState(VehicleSignals(speedKmh = null, handbrakeState = 1)))
        assertEquals(true, resolveParkedState(VehicleSignals(speedKmh = null, parkState = 1)))
        assertEquals(true, resolveParkedState(VehicleSignals(speedKmh = 0, handbrakeState = 1)))
        assertEquals(true, resolveParkedState(VehicleSignals(speedKmh = 0, parkState = 1)))

        // Missing or negative-sentinel handbrake remains fail-closed (null -> allowed=false).
        assertEquals(
            Ntda3ParkedDecision(null, Ntda3ParkedReason.BRAKE_UNKNOWN, 0),
            evaluateParkedState(VehicleSignals(speedKmh = 0, handbrakeState = -1, parkState = -1)),
        )
        assertNull(resolveParkedState(VehicleSignals(speedKmh = null, handbrakeState = null, parkState = null)))

        // Motion, reversing, or released handbrake immediately blocks playback (false).
        assertEquals(
            Ntda3ParkedDecision(false, Ntda3ParkedReason.MOVING, 5),
            evaluateParkedState(VehicleSignals(speedKmh = 5, handbrakeState = 1)),
        )
        assertEquals(
            Ntda3ParkedDecision(false, Ntda3ParkedReason.REVERSING, 0),
            evaluateParkedState(VehicleSignals(speedKmh = 0, handbrakeState = 1, reverseBinderState = true)),
        )
        assertEquals(
            Ntda3ParkedDecision(false, Ntda3ParkedReason.REVERSING, null),
            evaluateParkedState(VehicleSignals(speedKmh = null, handbrakeState = 1, reverseState = 1)),
        )
        assertEquals(
            Ntda3ParkedDecision(false, Ntda3ParkedReason.BRAKE_RELEASED, 0),
            evaluateParkedState(VehicleSignals(speedKmh = 0, handbrakeState = 0)),
        )
        assertEquals(false, resolveParkedState(VehicleSignals(speedKmh = null, parkState = 0)))

        // Freshness checks remain fail-closed when stale or clock-rewound.
        assertEquals(
            true,
            resolveParkedState(
                VehicleSignals(speedKmh = 0, handbrakeState = 1, updatedAtElapsedMs = 5_000L),
                nowElapsedMs = 7_000L,
            ),
        )
        assertEquals(
            Ntda3ParkedDecision(null, Ntda3ParkedReason.STALE_SIGNAL, 0),
            evaluateParkedState(
                VehicleSignals(speedKmh = 0, handbrakeState = 1, updatedAtElapsedMs = 1_000L),
                nowElapsedMs = 7_000L,
            ),
        )
        assertEquals(
            Ntda3ParkedDecision(null, Ntda3ParkedReason.STALE_SIGNAL, 0),
            evaluateParkedState(
                VehicleSignals(speedKmh = 0, handbrakeState = 1, updatedAtElapsedMs = 5_000L),
                nowElapsedMs = 4_000L,
            ),
        )
    }

    @Test
    fun controllerAttachesVideoListenerBeforeStartWhenEnabled() {
        val context = RuntimeEnvironment.getApplication()
        val controller = mock(CarPlayController::class.java)
        var capturedAirPlay: AirPlayConfig? = null

        val session = Ntda3CarPlaySession(
            context = context,
            onStatus = {},
            onFirstFrame = {},
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(com.shilapi.xcertplay.media.AndroidMediaSink::class.java) },
            controllerFactory = { _: CarPlayRuntimeConfig, airPlay: AirPlayConfig, _: AirPlayIdentity,
                _: PairingStore, _: AirPlaySessionListener, _: CarPlayMediaEngine, _: (CarPlayStatus) -> Unit ->
                capturedAirPlay = airPlay
                controller
            },
            settingsProvider = { Ntda3Settings(videoInCarEnabled = true) },
            vehicleSignalsProvider = { VehicleSignals(speedKmh = 0, handbrakeState = 1) },
        )

        session.start(800, 480, CarPlayTransport.WIRED)
        assertTrue(capturedAirPlay!!.videoInCar)
        assertEquals(true, Ntda3VideoInCar.readParked())

        val order = inOrder(controller)
        order.verify(controller).videoListener = Ntda3VideoInCar
        order.verify(controller).start()

        session.close()
        verify(controller).videoListener = null
    }

    @Test
    fun acceptsCustomAppSchemeRejectsUnsafeSchemesPlaysWhenParkedAndFinishesOnMotion() {
        val context = RuntimeEnvironment.getApplication()
        val controller = mock(CarPlayController::class.java)
        val sentMessages = Collections.synchronizedList(mutableListOf<Pair<Long, Map<String, Any?>>>())
        val replyLatch = CountDownLatch(3)
        `when`(
            controller.sendVideoMessage(
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyMap(),
            ),
        ).thenAnswer { inv ->
            @Suppress("UNCHECKED_CAST")
            sentMessages += (inv.arguments[0] as Long) to (inv.arguments[1] as Map<String, Any?>)
            replyLatch.countDown()
            true
        }

        Ntda3VideoInCar.attach(context, controller) { true }

        // Local file and FairPlay skd:// schemes are rejected with ERROR_INCOMPATIBLE_ASSET (-12927).
        Ntda3VideoInCar.handleForTest(
            10L,
            mapOf(
                "type" to "insertPlayQueueItem",
                "item" to mapOf("Content-Location" to "file:///sdcard/v.mp4", "uuid" to "file-uuid"),
            ),
        )
        assertEquals(Ntda3VideoFailureReason.UNSUPPORTED_SCHEME, Ntda3VideoInCar.lastFailureReason)

        Ntda3VideoInCar.handleForTest(
            10L,
            mapOf(
                "type" to "insertPlayQueueItem",
                "item" to mapOf("Content-Location" to "skd://drm-key", "uuid" to "skd-uuid"),
            ),
        )
        assertEquals(Ntda3VideoFailureReason.FAIRPLAY_DRM, Ntda3VideoInCar.lastFailureReason)

        // Custom iOS app scheme is accepted and wrapped in a local loopback proxy URL.
        Ntda3VideoInCar.handleForTest(
            10L,
            mapOf(
                "type" to "insertPlayQueueItem",
                "item" to mapOf(
                    "Content-Location" to "myapp://video/42",
                    "uuid" to "app-uuid",
                    "mediaType" to "streaming",
                ),
            ),
        )
        assertEquals("myapp://video/42", Ntda3VideoInCar.url)
        assertNull(Ntda3VideoInCar.lastFailureReason)
        val proxiedAppUrl = Ntda3VideoInCar.playbackUrlForPlayer()
        assertNotNull(proxiedAppUrl)
        assertTrue("custom scheme must proxy via 127.0.0.1: $proxiedAppUrl",
            proxiedAppUrl!!.startsWith("http://127.0.0.1:") && proxiedAppUrl.contains("/playlist.m3u8?u="))

        // Valid HTTPS item sets URL and start position.
        Ntda3VideoInCar.handleForTest(
            10L,
            mapOf(
                "type" to "insertPlayQueueItem",
                "item" to mapOf(
                    "Content-Location" to "https://cdn.example/clip.mp4",
                    "uuid" to "good-uuid",
                    "Start-Position-Seconds" to 12.5,
                ),
            ),
        )
        // playbackInfo responds on stream 10L.
        Ntda3VideoInCar.handleForTest(
            10L,
            mapOf("type" to "playbackInfo", "kind" to "request", "messageID" to 7L),
        )
        assertTrue(replyLatch.await(2, TimeUnit.SECONDS))
        val fileErr = sentMessages.first { it.second["type"] == "error" && it.second["uuid"] == "file-uuid" }.second
        assertEquals(VideoInCar.ERROR_INCOMPATIBLE_ASSET.toLong(), (fileErr["error"] as Map<*, *>)["code"])
        val skdErr = sentMessages.first { it.second["type"] == "error" && it.second["uuid"] == "skd-uuid" }.second
        assertEquals(VideoInCar.ERROR_INCOMPATIBLE_ASSET.toLong(), (skdErr["error"] as Map<*, *>)["code"])
        val infoMsg = sentMessages.first { it.second["type"] == "playbackInfo" }.second
        assertEquals("response", infoMsg["kind"])

        // Inserting a new play queue item clears any leftover pending seek from an earlier item.
        Ntda3VideoInCar.pendingSeekMillis = 42_000
        Ntda3VideoInCar.handleForTest(
            10L,
            mapOf(
                "type" to "insertPlayQueueItem",
                "item" to mapOf("Content-Location" to "https://cdn.example/next.mp4", "uuid" to "next-uuid"),
            ),
        )
        assertNull(Ntda3VideoInCar.pendingSeekMillis)

        // When NOT parked, setRate(1) does not launch Ntda3VideoPlayerActivity.
        VideoInCar.allowed = false
        Ntda3VideoInCar.handleForTest(10L, mapOf("type" to "setRate", "rate" to 1.0))
        assertNull(shadowOf(context).nextStartedActivity)

        // When parked, setRate(1) launches Ntda3VideoPlayerActivity.
        VideoInCar.allowed = true
        Ntda3VideoInCar.handleForTest(10L, mapOf("type" to "setRate", "rate" to 1.0))
        val started: Intent? = shadowOf(context).nextStartedActivity
        assertNotNull(started)
        assertEquals(Ntda3VideoPlayerActivity::class.java.name, started!!.component!!.className)

        // Leaving P finishes the active player cleanly.
        val player = mock(Ntda3VideoPlayerActivity::class.java)
        Ntda3VideoInCar.activity = player
        Ntda3VideoInCar.onVideoAllowedChanged(false)
        shadowOf(Looper.getMainLooper()).idle()
        verify(player).finish()

        // Detach clears state cleanly.
        Ntda3VideoInCar.detach(controller)
        assertNull(Ntda3VideoInCar.url)
        assertFalse(Ntda3VideoInCar.playing)
    }

    @Test
    fun resolveOnIphoneRoundTripAndCancelOnStop() {
        val context = RuntimeEnvironment.getApplication()
        val controller = mock(CarPlayController::class.java)
        val expectedBytes = "#EXTM3U\nseg.ts".toByteArray(Charsets.UTF_8)
        val firstAnswered = AtomicBoolean(false)
        val secondSentLatch = CountDownLatch(1)
        `when`(
            controller.sendVideoMessage(
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyMap(),
            ),
        ).thenAnswer { inv ->
            val streamId = inv.arguments[0] as Long
            @Suppress("UNCHECKED_CAST")
            val msg = inv.arguments[1] as Map<String, Any?>
            if (msg["type"] == "unhandledURL") {
                val req = msg["request"] as Map<*, *>
                val reqId = (req["FCUP_Response_RequestID"] as Number).toLong()
                val reqUrl = req["FCUP_Response_URL"] as String
                if (reqUrl == "mainm3u8://host/index.m3u8" && firstAnswered.compareAndSet(false, true)) {
                    assertEquals(false, req["FCUP_Response_IsContentKeyRequest"])
                    assertEquals("item-1", (msg["item"] as Map<*, *>)["uuid"])
                    Ntda3VideoInCar.handleForTest(
                        streamId,
                        mapOf(
                            "type" to "unhandledURL",
                            "response" to mapOf(
                                "FCUP_Response_RequestID" to reqId,
                                "FCUP_Response_StatusCode" to 0,
                                "FCUP_Response_Data" to expectedBytes,
                                "FCUP_Response_Headers" to mapOf(
                                    "Location" to "https://cdn.example/live.m3u8",
                                    "Content-Type" to "application/vnd.apple.mpegurl",
                                ),
                            ),
                        ),
                    )
                } else {
                    secondSentLatch.countDown()
                }
            }
            true
        }

        Ntda3VideoInCar.attach(context, controller) { true }
        Ntda3VideoInCar.handleForTest(
            15L,
            mapOf(
                "type" to "insertPlayQueueItem",
                "item" to mapOf("Content-Location" to "mainm3u8://host/index.m3u8", "uuid" to "item-1"),
            ),
        )

        val pool = Executors.newSingleThreadExecutor()
        try {
            val loaded = pool.submit<Ntda3VideoInCar.LoadedUrl?> {
                Ntda3VideoInCar.resolveOnIphone("mainm3u8://host/index.m3u8")
            }.get(3, TimeUnit.SECONDS)
            assertNotNull(loaded)
            assertEquals(0, loaded!!.status)
            assertArrayEquals(expectedBytes, loaded.data)
            assertEquals("https://cdn.example/live.m3u8", loaded.location)
            assertEquals("application/vnd.apple.mpegurl", loaded.contentType)

            // A pending unhandledURL request must unblock immediately when stop arrives.
            val pendingFuture = pool.submit<Ntda3VideoInCar.LoadedUrl?> {
                Ntda3VideoInCar.resolveOnIphone("mainm3u8://host/unanswered.m3u8")
            }
            assertTrue(secondSentLatch.await(2, TimeUnit.SECONDS))
            Ntda3VideoInCar.handleForTest(15L, mapOf("type" to "stop"))
            assertNull(pendingFuture.get(2, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun videoNegotiationDiagnosticsAndVehiclePageStatusDisplay() {
        val context = RuntimeEnvironment.getApplication()
        val diagnostics = Collections.synchronizedList(mutableListOf<String>())
        val controller = mock(CarPlayController::class.java)
        var capturedListener: AirPlaySessionListener? = null
        val session = Ntda3CarPlaySession(
            context = context,
            onStatus = {},
            onFirstFrame = {},
            onTransportDiagnostic = diagnostics::add,
            installIdentity = { identityDirectory },
            sinkFactory = { _, _ -> mock(com.shilapi.xcertplay.media.AndroidMediaSink::class.java) },
            controllerFactory = { _, _, _, _, listener, _, _ ->
                capturedListener = listener
                controller
            },
            settingsProvider = { Ntda3Settings(videoInCarEnabled = true) },
            vehicleSignalsProvider = { VehicleSignals(speedKmh = null, handbrakeState = 1) },
        )

        session.start(800, 480, CarPlayTransport.WIRED)
        capturedListener!!.onDebugLog("airplay /info videoInCar=true")
        capturedListener!!.onDebugLog("airplay video playback negotiated=true availability=QUEUED")
        capturedListener!!.onDebugLog("video in car session allowed=true delivery=SENT")
        Ntda3VideoInCar.onVideoNegotiated(true)

        assertTrue(diagnostics.any { it.startsWith("airplay /info videoInCar=true") })
        assertTrue(diagnostics.any { it.startsWith("airplay video playback negotiated=true") })
        assertTrue(diagnostics.any { it.startsWith("video in car session allowed=true") })
        assertTrue(diagnostics.any { it.contains("VideoInCar SETUP negotiated=true") })
        assertEquals(true, Ntda3VideoInCar.currentStatus().negotiated)
        session.close()

        // Verify Vehicle page live status text across all driver states.
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().start().get()
            val mockedSession = construction.constructed().last()
            val statusView = NiPlayActivity::class.java.getDeclaredField("videoInCarStatusView")
                .apply { isAccessible = true }.get(activity) as TextView
            val settings = NiPlayActivity::class.java.getDeclaredField("settings")
                .apply { isAccessible = true }.get(activity) as Ntda3SettingsStore
            val refresh = NiPlayActivity::class.java.getDeclaredMethod("refreshVideoInCarStatus")
                .apply { isAccessible = true }

            // 1. Switch off
            settings.videoInCarEnabled = false
            refresh.invoke(activity)
            assertEquals(activity.getString(R.string.niplay_video_status_off), statusView.text.toString())

            // 2. Switch turned on mid-session (not attached yet) -> prompt reconnect
            settings.videoInCarEnabled = true
            `when`(mockedSession.isCarPlayActive).thenReturn(true)
            refresh.invoke(activity)
            assertEquals(activity.getString(R.string.niplay_video_status_pending_reconnect), statusView.text.toString())

            // 3. Attached, waiting for SETUP negotiation while handbrake is released
            `when`(mockedSession.isCarPlayActive).thenReturn(false)
            Ntda3VideoInCar.attach(context, controller, null) {
                evaluateParkedState(VehicleSignals(speedKmh = 0, handbrakeState = 0))
            }
            Ntda3VideoInCar.readParked()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(
                "expected waiting status with brake released reason: ${statusView.text}",
                statusView.text.toString().contains(activity.getString(R.string.niplay_video_status_reason_brake_released)),
            )

            // 4. iPhone declined videoPlayback
            Ntda3VideoInCar.onVideoNegotiated(false)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(activity.getString(R.string.niplay_video_status_not_negotiated), statusView.text.toString())

            // 5. Negotiated, but blocked because moving
            Ntda3VideoInCar.attach(context, controller, null) {
                evaluateParkedState(VehicleSignals(speedKmh = 30, handbrakeState = 0))
            }
            Ntda3VideoInCar.onVideoNegotiated(true)
            VideoInCar.allowed = false
            Ntda3VideoInCar.readParked()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                activity.getString(
                    R.string.niplay_video_status_blocked_format,
                    activity.getString(R.string.niplay_video_status_reason_moving),
                ),
                statusView.text.toString(),
            )

            // 6. Negotiated and parked -> ready
            VideoInCar.allowed = true
            Ntda3VideoInCar.onVideoAllowedChanged(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(activity.getString(R.string.niplay_video_status_ready), statusView.text.toString())

            // 7. FairPlay failure appends actionable error reason
            Ntda3VideoInCar.handleForTest(
                99L,
                mapOf("type" to "insertPlayQueueItem", "item" to mapOf("Content-Location" to "skd://drm", "uuid" to "u")),
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(
                "expected FairPlay notice appended: ${statusView.text}",
                statusView.text.toString().contains(activity.getString(R.string.niplay_video_fairplay_unsupported)),
            )
            activity.finish()
        }
    }

    @Test
    fun activityKeepsVehicleSignalsAliveWhileSessionActiveAndStopsWhenIdle() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().start().get()
            val session = construction.constructed().last()
            val seamField = NiPlayActivity::class.java.getDeclaredField("vehicleSignals")
                .apply { isAccessible = true }
            val activeSeam = mock(HsaeVehicleSignals::class.java)
            `when`(activeSeam.start()).thenReturn(true)
            seamField.set(activity, activeSeam)

            // Switching pages (e.g. from VEHICLE back to HOME) must NOT kill HsaeVehicleSignals.
            NiPlayActivity::class.java.getDeclaredMethod("showHome").apply { isAccessible = true }.invoke(activity)
            verify(activeSeam, never()).close()

            // onStop() while CarPlay session is active keeps polling alive (for parked video guard).
            `when`(session.isSessionActiveOrConnecting).thenReturn(true)
            val onStop = NiPlayActivity::class.java.getDeclaredMethod("onStop").apply { isAccessible = true }
            onStop.invoke(activity)
            verify(activeSeam, never()).close()

            // onStop() when CarPlay session is NOT active/connecting stops vehicle signals cleanly.
            `when`(session.isSessionActiveOrConnecting).thenReturn(false)
            onStop.invoke(activity)
            verify(activeSeam).close()
            assertNull(seamField.get(activity))

            // Wheel / CarPlay media key when player is visible routes without crashing.
            val player = mock(Ntda3VideoPlayerActivity::class.java)
            `when`(player.isFinishing).thenReturn(false)
            `when`(player.isDestroyed).thenReturn(false)
            Ntda3VideoInCar.activity = player
            assertTrue(Ntda3VideoInCar.isPlayerVisible())
            assertTrue(Ntda3VideoInCar.onMediaKey(com.shilapi.xcertplay.airplay.CarPlayMediaButton.NEXT))
            verify(player).skip(Ntda3VideoInCar.SKIP_MILLIS)

            // Test KEYCODE_MEDIA_PLAY_PAUSE mapping works with session.
            val realSession = Ntda3CarPlaySession(RuntimeEnvironment.getApplication(), {}, {})
            assertFalse(realSession.handlesMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT))

            activity.finish()
        }
    }

    @Test
    fun playerPauseStopsPlaybackAndStaleDestroyDoesNotClobberNewPlayer() {
        VideoInCar.allowed = true
        Ntda3VideoInCar.handleForTest(
            12L,
            mapOf(
                "type" to "insertPlayQueueItem",
                "item" to mapOf("Content-Location" to "https://cdn.example/clip.mp4", "uuid" to "u1"),
            ),
        )
        val controller = Robolectric.buildActivity(Ntda3VideoPlayerActivity::class.java).create().start().resume()
        val oldPlayer = controller.get()
        assertTrue(Ntda3VideoInCar.activity === oldPlayer)

        Ntda3VideoInCar.setPlaying(true)
        assertTrue(Ntda3VideoInCar.playing)

        // Pausing the player pauses playback state synchronously so background audio never leaks.
        controller.pause()
        assertFalse(Ntda3VideoInCar.playing)

        // If a newer player instance took over before oldPlayer.onDestroy() runs, oldPlayer must not
        // invoke onPlayerClosed() or clear the newer player reference.
        val newerPlayer = mock(Ntda3VideoPlayerActivity::class.java)
        Ntda3VideoInCar.activity = newerPlayer
        Ntda3VideoInCar.setPlaying(true)

        controller.stop().destroy()
        assertTrue(Ntda3VideoInCar.activity === newerPlayer)
        assertTrue(Ntda3VideoInCar.playing)
    }

    @Test
    fun launchWithoutAllowedOrUrlFinishesImmediatelyAndLaunchPendingDeduplicatesShow() {
        // Not parked / null URL: onCreate finishes immediately before registering Ntda3VideoInCar.activity.
        VideoInCar.allowed = false
        val deniedController = Robolectric.buildActivity(Ntda3VideoPlayerActivity::class.java).create()
        val deniedActivity = deniedController.get()
        assertTrue(deniedActivity.isFinishing)
        assertNull(Ntda3VideoInCar.activity)
        deniedController.destroy()

        // Duplicate show() calls while launchPending == true launch only one activity.
        val app = mock(Context::class.java)
        `when`(app.applicationContext).thenReturn(app)
        val controller = mock(CarPlayController::class.java)
        Ntda3VideoInCar.attach(app, controller) { true }
        VideoInCar.allowed = true
        Ntda3VideoInCar.handleForTest(
            20L,
            mapOf(
                "type" to "insertPlayQueueItem",
                "item" to mapOf("Content-Location" to "https://cdn.example/clip.mp4", "uuid" to "u2"),
            ),
        )
        Ntda3VideoInCar.onVideoUiRequested()
        Ntda3VideoInCar.onVideoUiRequested()
        shadowOf(Looper.getMainLooper()).idle()
        verify(app, times(1)).startActivity(org.mockito.ArgumentMatchers.any(android.content.Intent::class.java))
        assertTrue(Ntda3VideoInCar.launchPending)
    }

    @Test
    fun resolveOnIphoneOmitsNullItemUuidEncodesValidBplistAndFailsFastOnSendError() {
        val context = RuntimeEnvironment.getApplication()
        val controller = mock(CarPlayController::class.java)
        val allowSend = AtomicBoolean(true)
        `when`(
            controller.sendVideoMessage(
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyMap(),
            ),
        ).thenAnswer { inv ->
            val streamId = inv.arguments[0] as Long
            @Suppress("UNCHECKED_CAST")
            val msg = inv.arguments[1] as Map<String, Any?>
            // Every outgoing unhandledURL payload must encode cleanly as a binary plist (no null values).
            val encoded = BplistCodec.encode(msg)
            val decoded = BplistCodec.decode(encoded) as Map<*, *>
            assertFalse("null itemUuid must omit item dict", decoded.containsKey("item"))
            if (!allowSend.get()) return@thenAnswer false
            val reqId = ((decoded["request"] as Map<*, *>)["FCUP_Response_RequestID"] as Number).toLong()
            Ntda3VideoInCar.handleForTest(
                streamId,
                mapOf(
                    "type" to "unhandledURL",
                    "response" to mapOf(
                        "FCUP_Response_RequestID" to reqId,
                        "FCUP_Response_StatusCode" to 200,
                        "FCUP_Response_Data" to "OK".toByteArray(Charsets.US_ASCII),
                    ),
                ),
            )
            true
        }

        Ntda3VideoInCar.attach(context, controller) { true }
        // Queue item without uuid (allowed by VideoInCar.parseItem).
        Ntda3VideoInCar.handleForTest(
            21L,
            mapOf("type" to "insertPlayQueueItem", "item" to mapOf("Content-Location" to "mainm3u8://host/no-uuid.m3u8")),
        )

        val pool = Executors.newSingleThreadExecutor()
        try {
            val loaded = pool.submit<Ntda3VideoInCar.LoadedUrl?> {
                Ntda3VideoInCar.resolveOnIphone("mainm3u8://host/no-uuid.m3u8")
            }.get(2, TimeUnit.SECONDS)
            assertNotNull(loaded)
            assertEquals("OK", String(loaded!!.data!!, Charsets.US_ASCII))

            // When sendVideoMessage returns false, resolveOnIphone must fail fast (not wait 10s).
            allowSend.set(false)
            val startMs = System.currentTimeMillis()
            val failed = pool.submit<Ntda3VideoInCar.LoadedUrl?> {
                Ntda3VideoInCar.resolveOnIphone("mainm3u8://host/send-fails.m3u8")
            }.get(2, TimeUnit.SECONDS)
            val elapsedMs = System.currentTimeMillis() - startMs
            assertNull(failed)
            assertTrue("send failure must cancel immediately instead of waiting 10s (took ${elapsedMs}ms)", elapsedMs < 2_000L)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun playbackUrlForPlayerFailsClosedWhenProxyCannotStart() {
        val context = RuntimeEnvironment.getApplication()
        val controller = mock(CarPlayController::class.java)
        Ntda3VideoInCar.attach(context, controller) { true }
        Ntda3VideoInCar.proxyFactoryForTest = { null }
        Ntda3VideoInCar.handleForTest(
            22L,
            mapOf("type" to "insertPlayQueueItem", "item" to mapOf("Content-Location" to "https://cdn.example/clip.mp4", "uuid" to "u3")),
        )

        assertNull("must fail closed instead of falling back to unproxied https URL", Ntda3VideoInCar.playbackUrlForPlayer())
        assertEquals(Ntda3VideoFailureReason.UNKNOWN, Ntda3VideoInCar.lastFailureReason)
    }

    @Test
    fun activityStatusListenerUnregistersOnStopAndSurvivesOverlappingRecreation() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val firstController = Robolectric.buildActivity(NiPlayActivity::class.java).setup().start()
            val secondController = Robolectric.buildActivity(NiPlayActivity::class.java).setup().start()
            val secondActivity = secondController.get()
            val secondStatusView = NiPlayActivity::class.java.getDeclaredField("videoInCarStatusView")
                .apply { isAccessible = true }.get(secondActivity) as TextView
            val secondSettings = NiPlayActivity::class.java.getDeclaredField("settings")
                .apply { isAccessible = true }.get(secondActivity) as Ntda3SettingsStore
            secondSettings.videoInCarEnabled = true

            // Destroying the older Activity after the replacement started must NOT clear replacement's listener.
            firstController.stop().destroy()

            val mockCtrl = mock(CarPlayController::class.java)
            Ntda3VideoInCar.attach(RuntimeEnvironment.getApplication(), mockCtrl) { true }
            Ntda3VideoInCar.onVideoNegotiated(true)
            VideoInCar.allowed = true
            Ntda3VideoInCar.onVideoAllowedChanged(true)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(
                secondActivity.getString(R.string.niplay_video_status_ready),
                secondStatusView.text.toString(),
            )

            // Stopping the active Activity immediately clears its listener reference from the singleton.
            secondController.stop()
            val listenerField = Ntda3VideoInCar::class.java.getDeclaredField("statusListener")
                .apply { isAccessible = true }
            assertNull("stopped activity must not remain retained in singleton", listenerField.get(Ntda3VideoInCar))
            secondController.destroy()
        }
    }
}
