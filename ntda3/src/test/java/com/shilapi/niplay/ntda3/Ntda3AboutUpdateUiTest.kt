package com.shilapi.niplay.ntda3

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w1280dp-h720dp")
class Ntda3AboutUpdateUiTest {
    private val servers = mutableListOf<HttpServer>()

    @Before
    fun clearPrefs() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
        Ntda3OtaStore(app).clearAllForTest()
    }

    @After
    fun tearDown() {
        servers.forEach { it.stop(0) }
        Ntda3OtaStore(RuntimeEnvironment.getApplication()).clearAllForTest()
    }

    @Test
    fun unconfiguredBuildDisablesOtaCheckAndShowsClearMessage() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val lanServer = field<Ntda3LanOtaServer>(activity, "lanOtaServer")
            assertFalse("LAN OTA server must remain stopped on Home", lanServer.isRunning)

            openAbout(activity)
            assertTrue("LAN OTA server should start on About page", lanServer.isRunning)
            val lanHint = field<TextView>(activity, "otaLanUrlText")
            awaitMainUi { lanHint.text.toString().contains(lanServer.sessionPin) }

            val status = field<TextView>(activity, "otaStatusText")
            val action = field<Button>(activity, "otaActionButton")
            assertEquals(activity.getString(R.string.settings_update_not_configured), status.text.toString())
            assertFalse(action.isEnabled)

            invoke(activity, "hideSettings")
            assertFalse("LAN OTA server must stop when settings overlay closes", lanServer.isRunning)
            activity.finish()
        }
    }

    @Test
    fun checkDownloadAndAutoCheckToggleDriveAboutAndOverviewBadge() {
        val apkBytes = "niplay-ota-test-apk-bytes".toByteArray()
        val sha256 = MessageDigest.getInstance("SHA-256").digest(apkBytes).joinToString("") { "%02x".format(it) }
        val newCode = BuildConfig.VERSION_CODE + 5
        val manifest = """
            {
              "channel": "ntda3",
              "versionCode": $newCode,
              "versionName": "0.1",
              "gitStamp": "deadbee",
              "sha": "${"1".repeat(40)}",
              "builtAtUtc": "2026-12-05T12:00:00Z",
              "commitSubject": "ota test",
              "apkFilename": "ntda3-deadbee.apk",
              "apkPath": "/ntda3/releases/ntda3-deadbee.apk",
              "apkSize": ${apkBytes.size},
              "sha256": "$sha256"
            }
        """.trimIndent().toByteArray()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                if (exchange.requestHeaders.getFirst("X-NiPlay-Token") != "ui-test-token") {
                    exchange.sendResponseHeaders(401, 0)
                    exchange.responseBody.close()
                    return@createContext
                }
                when (exchange.requestURI.path) {
                    "/ntda3/latest.json" -> {
                        exchange.sendResponseHeaders(200, manifest.size.toLong())
                        exchange.responseBody.use { it.write(manifest) }
                    }
                    "/ntda3/releases/ntda3-deadbee.apk" -> {
                        exchange.sendResponseHeaders(200, apkBytes.size.toLong())
                        exchange.responseBody.use { it.write(apkBytes) }
                    }
                    else -> {
                        exchange.sendResponseHeaders(404, 0)
                        exchange.responseBody.close()
                    }
                }
            }
            start()
        }
        servers += server

        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            `when`(construction.constructed().single().reportedTransport).thenReturn(com.shilapi.xcertplay.orchestration.CarPlayTransport.WIRED)
            `when`(construction.constructed().single().reportedHotspotMode).thenReturn(com.shilapi.xcertplay.orchestration.WirelessHotspotMode.WIFI_P2P)

            setField(activity, "otaClient", Ntda3OtaClient(allowCleartextForTest = true))
            setField(activity, "otaConfig", Ntda3OtaConfig("http://127.0.0.1:${server.address.port}", "ui-test-token"))
            openAbout(activity)
            invoke(activity, "refreshOtaUi")

            val action = field<Button>(activity, "otaActionButton")
            val status = field<TextView>(activity, "otaStatusText")
            val aboutPill = field<TextView>(activity, "aboutTilePill")
            assertTrue(action.isEnabled)
            assertEquals(activity.getString(R.string.settings_update_check), action.text.toString())

            // Trigger check
            action.performClick()
            awaitMainUi { action.text.toString() == activity.getString(R.string.settings_update_download) }
            assertTrue(status.text.toString().contains("deadbee"))
            assertEquals(activity.getString(R.string.settings_update_badge), aboutPill.text.toString())

            // Trigger download
            action.performClick()
            awaitMainUi { action.text.toString() == activity.getString(R.string.settings_update_install) }
            assertTrue(status.text.toString().contains("deadbee"))

            // Toggle auto-check off
            val autoSwitch = field<Ntda3SwitchCheckBox>(activity, "otaAutoCheckSwitch")
            assertTrue(autoSwitch.isChecked)
            (autoSwitch.parent as ViewGroup).performClick()
            assertFalse(autoSwitch.isChecked)
            assertFalse(Ntda3OtaStore(activity).autoCheckEnabled)

            activity.finish()
        }
    }

    private fun openAbout(activity: NiPlayActivity) {
        val root = field<ViewGroup>(activity, "rootContainer")
        findButton(root, activity.getString(R.string.settings_about_title)).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitMainUi(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Timed out waiting for OTA UI state", condition())
    }

    private fun invoke(target: Any, name: String) {
        NiPlayActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(target)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(target: Any, name: String): T =
        NiPlayActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(target) as T

    private fun setField(target: Any, name: String, value: Any) {
        NiPlayActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun findButton(root: View, text: String): Button {
        if (root is Button && root.text.toString() == text) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                runCatching { return findButton(root.getChildAt(index), text) }
            }
        }
        throw AssertionError("Button not found: $text")
    }
}
