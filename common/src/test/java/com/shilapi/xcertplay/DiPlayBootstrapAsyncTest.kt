package com.shilapi.xcertplay

import android.content.Intent
import android.os.Looper
import android.widget.Button
import com.shilapi.xcertplay.concurrent.DiPlayExecutors
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
@LooperMode(LooperMode.Mode.PAUSED)
class DiPlayBootstrapAsyncTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<ActivityController<DiPlayActivity>>()
    private var bootstrapReady = false

    @Before fun setUp() {
        bootstrapReady = ReflectionHelpers.getField(DiPlayBootstrap, "ready")
        ReflectionHelpers.setField(DiPlayBootstrap, "ready", false)
        for (name in listOf("diplay", "xcertplay_airplay")) {
            app.getSharedPreferences(name, 0).edit().clear().commit()
        }
        CarPlayBackgroundSession.clear()
    }

    @After fun tearDown() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        ReflectionHelpers.setField(DiPlayBootstrap, "ready", bootstrapReady)
        CarPlayBackgroundSession.clear()
    }

    @Test fun onCreateDispatchesBootstrapOffMainThreadAndDisablesConnectWhilePending() {
        app.getSharedPreferences("diplay", 0).edit().putBoolean("setup_guide_seen", true).commit()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val workerThread = AtomicReference<Thread?>()

        val controller = Robolectric.buildActivity(DiPlayActivity::class.java)
        controllers += controller
        val activity = controller.get()
        activity.bootstrapWorker = { task ->
            DiPlayExecutors.io.execute {
                workerThread.set(Thread.currentThread())
                entered.countDown()
                try {
                    release.await(5, TimeUnit.SECONDS)
                    ReflectionHelpers.setField(DiPlayBootstrap, "ready", true)
                    task.run()
                } finally {
                    finished.countDown()
                }
            }
        }

        controller.setup()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val thread = workerThread.get()
        assertNotNull(thread)
        assertNotSame(Looper.getMainLooper().thread, thread)
        assertTrue(thread!!.name.startsWith("diplay-io-"))

        val connectButton = ReflectionHelpers.getField<Button?>(activity, "connectButton")
        assertNotNull(connectButton)
        assertFalse(connectButton!!.isEnabled)
        assertTrue(ReflectionHelpers.getField<Boolean>(activity, "bootstrapInFlight"))

        release.countDown()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (ReflectionHelpers.getField<Boolean>(activity, "bootstrapInFlight") && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(ReflectionHelpers.getField<Boolean>(activity, "bootstrapInFlight"))
        assertNull(ReflectionHelpers.getField<String?>(activity, "setupError"))
        assertTrue(ReflectionHelpers.getField<Button>(activity, "connectButton").isEnabled)
    }

    @Test fun connectWhileBootstrapInFlightQueuesAndStartsCarPlayOnceReady() {
        app.getSharedPreferences("diplay", 0).edit()
            .putBoolean("setup_guide_seen", true)
            .putBoolean("notification_asked", true)
            .commit()
        DiPlayPreferences.savePhone(app, "00:11:22:33:44:55", "Test iPhone")
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.WIFI_P2P)

        val queue = ArrayDeque<Runnable>()
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java)
        controllers += controller
        val activity = controller.get()
        activity.bootstrapWorker = { queue.addLast(it) }
        controller.setup()

        assertEquals(1, queue.size)
        ReflectionHelpers.callInstanceMethod<Unit>(
            activity,
            "connect",
            ReflectionHelpers.ClassParameter(Boolean::class.javaPrimitiveType, false),
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(activity).nextStartedActivity)

        ReflectionHelpers.setField(DiPlayBootstrap, "ready", true)
        queue.removeFirst().run()
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(AirPlayPersistence.loadWirelessEnabled(activity))
        assertEquals(
            CarPlayHostActivity::class.java.name,
            shadowOf(activity).nextStartedActivity?.component?.className,
        )
    }

    @Test fun bootstrapFailureSetsSetupErrorAndDropsQueuedConnect() {
        app.getSharedPreferences("diplay", 0).edit()
            .putBoolean("setup_guide_seen", true)
            .putBoolean("notification_asked", true)
            .commit()
        val queue = ArrayDeque<Runnable>()
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java)
        controllers += controller
        val activity = controller.get()
        activity.bootstrapWorker = { queue.addLast(it) }
        controller.setup()

        ReflectionHelpers.callInstanceMethod<Unit>(
            activity,
            "connect",
            ReflectionHelpers.ClassParameter(Boolean::class.javaPrimitiveType, false),
        )
        // ready remains false so DiPlayBootstrap.ensure throws without offline-mfi assets.
        queue.removeFirst().run()
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(ReflectionHelpers.getField<Boolean>(activity, "bootstrapInFlight"))
        assertNotNull(ReflectionHelpers.getField<String?>(activity, "setupError"))
        assertFalse(ReflectionHelpers.getField<Button>(activity, "connectButton").isEnabled)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun unseenSetupGuideOpensAfterAsyncBootstrapSucceedsOnHome() {
        val queue = ArrayDeque<Runnable>()
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent(Intent.ACTION_MAIN))
        controllers += controller
        val activity = controller.get()
        activity.bootstrapWorker = { queue.addLast(it) }
        controller.setup()

        assertEquals("home", ReflectionHelpers.getField<String>(activity, "page"))
        assertTrue(ReflectionHelpers.getField<Boolean>(activity, "autoOpenSetupPending"))

        ReflectionHelpers.setField(DiPlayBootstrap, "ready", true)
        queue.removeFirst().run()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("setup", ReflectionHelpers.getField<String>(activity, "page"))
    }

    @Test fun switchingMfiTargetAndDestroyingActivityIgnoreStaleBootstrapCompletions() {
        app.getSharedPreferences("diplay", 0).edit().putBoolean("setup_guide_seen", true).commit()

        val firstQueue = ArrayDeque<Runnable>()
        val firstController = Robolectric.buildActivity(DiPlayActivity::class.java)
        controllers += firstController
        val firstActivity = firstController.get()
        firstActivity.bootstrapWorker = { firstQueue.addLast(it) }
        firstController.setup()

        AirPlayPersistence.saveMfiTarget(firstActivity, MfiTarget.USB_CH341)
        ReflectionHelpers.callInstanceMethod<Unit>(
            firstActivity,
            "startBootstrap",
            ReflectionHelpers.ClassParameter(MfiTarget::class.java, MfiTarget.USB_CH341),
        )
        assertFalse(ReflectionHelpers.getField<Boolean>(firstActivity, "bootstrapInFlight"))

        // Old LOCAL task fails after switching to USB_CH341; stale generation must be ignored.
        firstQueue.removeFirst().run()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(ReflectionHelpers.getField<String?>(firstActivity, "setupError"))

        AirPlayPersistence.saveMfiTarget(app, MfiTarget.LOCAL)
        val secondQueue = ArrayDeque<Runnable>()
        val secondController = Robolectric.buildActivity(DiPlayActivity::class.java)
        controllers += secondController
        val secondActivity = secondController.get()
        secondActivity.bootstrapWorker = { secondQueue.addLast(it) }
        secondController.setup()

        secondController.pause().stop().destroy()
        secondQueue.removeFirst().run()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(ReflectionHelpers.getField<String?>(secondActivity, "setupError"))
    }
}
