package com.shilapi.niplay.ntda3

import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.transport.IphoneUsbMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class Ntda3TransportSettingsTest {
    @Before
    fun clearPreferences() {
        RuntimeEnvironment.getApplication().getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
    }

    @Test
    fun launcherOpensStatusWithoutStartingCarPlay() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            assertEquals(0, mockingDetails(construction.constructed().last()).invocations.count {
                it.method.name == "reconnect"
            })
            activity.finish()
        }
    }

    @Test
    fun actionMainAutoStartsSavedSessionAndLauncherReopenRetriesAfterFailure() {
        mockConstruction(Ntda3CarPlaySession::class.java) { mock, _ ->
            `when`(mock.isSessionActiveOrConnecting).thenReturn(false)
            `when`(mock.isCarPlayActive).thenReturn(false)
        }.use { construction ->
            val store = Ntda3SettingsStore(RuntimeEnvironment.getApplication())
            store.transport = CarPlayTransport.WIRELESS
            store.wirelessMode = WirelessHotspotMode.WIFI_P2P

            val launchIntent = Intent(Intent.ACTION_MAIN)
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java, launchIntent).setup().get()
            val session = construction.constructed().last()
            assertEquals(CarPlayTransport.WIRELESS, reconnectArguments(session)[2])

            // Simulate terminal failure status, then re-opening via launcher icon.
            val observer = mockingDetails(session).invocations
                .last { it.method.name == "observeStatus" }
                .arguments[0] as (com.shilapi.xcertplay.orchestration.CarPlayStatus) -> Unit
            observer(com.shilapi.xcertplay.orchestration.CarPlayStatus.Failed("ANW Bluetooth remote device is unavailable"))
            shadowOf(Looper.getMainLooper()).idle()

            val startsBefore = reconnectCount(session)
            val launcherReopen = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            NiPlayActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java)
                .apply { isAccessible = true }.invoke(activity, launcherReopen)
            val retriedArgs = awaitReconnectAfter(session, startsBefore)
            assertEquals(CarPlayTransport.WIRELESS, retriedArgs[2])
            activity.finish()
        }
    }

    @Test fun wifiDirectChoiceIsUsedAfterRecreation() = assertWirelessChoice("Wi-Fi Direct (experimental)", WirelessHotspotMode.WIFI_P2P)
    @Test fun carHotspotChoiceIsUsedAfterRecreation() = assertWirelessChoice("Car hotspot", WirelessHotspotMode.MANUAL)
    @Test fun sameLanChoiceIsUsedAfterRecreation() = assertWirelessChoice("Same LAN", WirelessHotspotMode.EXISTING_WIFI)

    @Test
    fun wiredChoiceUpdatesOverviewTileAndStartPassesTwoThirdsMainWidth() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            activity.resources.displayMetrics.widthPixels = 1280
            val content: View = activity.findViewById(android.R.id.content)

            requireVisibleButton(content, "Connection").performClick()
            findButton(content, "Wired USB").performClick()
            requireVisibleButton(content, "Start CarPlay").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val session = construction.constructed().last()
            if (reconnectCount(session) == 0) {
                NiPlayActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.java,
                    Int::class.java, Intent::class.java).apply { isAccessible = true }
                    .invoke(activity, 41, android.app.Activity.RESULT_OK, null)
            }
            assertEquals(CarPlayTransport.WIRED, Ntda3SettingsStore(activity).transport)

            val args = reconnectArguments(session)
            assertEquals(852, args[0])
            assertEquals(CarPlayTransport.WIRED, args[2])
            assertEquals(426, args[7])

            val connectionTile = findButton(content, "Connection")
            assertEquals("Wired USB · Auto-start off",
                ((connectionTile.parent as ViewGroup).getChildAt(1) as android.widget.TextView).text.toString())
            shadowOf(Looper.getMainLooper()).idle()
            activity.finish()
        }
    }

    private fun assertWirelessChoice(label: String, mode: WirelessHotspotMode) {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val content: View = activity.findViewById(android.R.id.content)
            requireVisibleButton(content, "Connection").performClick()
            findButton(content, label).performClick()
            val session = construction.constructed().last()
            assertEquals(0, reconnectCount(session))
            if (mode == WirelessHotspotMode.EXISTING_WIFI) {
                findEditText(content, activity.getString(R.string.niplay_router_ssid)).setText("Router")
                findEditText(content, activity.getString(R.string.niplay_router_password_optional)).setText("password")
            }
            requireVisibleButton(content, "Start CarPlay").performClick()
            assertEquals(mode, reconnectArguments(session)[3])
            activity.finish()

            val intent = Intent(activity, NiPlayActivity::class.java).putExtra(Ntda3BootReceiver.START_WITH_CAR, true)
            val recreated = Robolectric.buildActivity(NiPlayActivity::class.java, intent).setup().get()
            val restored = reconnectArguments(construction.constructed().last())
            assertEquals(CarPlayTransport.WIRELESS, restored[2])
            assertEquals(mode, restored[3])
            recreated.finish()
        }
    }

    @Test
    fun overviewStartButtonUsesTheSavedWirelessChoice() =
        assertSavedChoiceUsedByEntry("Connection", fromConnectionPage = false)

    @Test
    fun connectionPageStartButtonUsesTheSavedWirelessChoice() =
        assertSavedChoiceUsedByEntry("Connection", fromConnectionPage = true)

    /**
     * A driver who saved a wireless mode must get that mode from the generic "Start CarPlay"
     * button, and the saved choice must survive the click. Both entry points are exercised
     * through the real activity buttons; only the page navigation differs.
     */
    private fun assertSavedChoiceUsedByEntry(navigationLabel: String, fromConnectionPage: Boolean) {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val content: View = activity.findViewById(android.R.id.content)
            val homeStart = requireVisibleButton(content, "Start CarPlay")
            requireVisibleButton(content, navigationLabel).performClick()
            findButton(content, "Car hotspot").performClick()
            val connectionStart = requireVisibleButton(content, "Start CarPlay").also {
                assertNotSame("the connection page must show its own Start button", homeStart, it)
            }
            connectionStart.performClick()
            val session = construction.constructed().last()
            assertEquals(WirelessHotspotMode.MANUAL, reconnectArguments(session)[3])

            val startButton = if (fromConnectionPage) {
                requireVisibleButton(content, navigationLabel).performClick()
                requireVisibleButton(content, "Start CarPlay")
            } else {
                homeStart
            }

            val startsBefore = reconnectCount(session)
            startButton.performClick()

            // A button that swallows the click (or starts something else) must fail here, not pass
            // on the earlier mode-button start.
            val args = awaitReconnectAfter(session, startsBefore)
            assertEquals(CarPlayTransport.WIRELESS, args[2])
            assertEquals(WirelessHotspotMode.MANUAL, args[3])
            assertEquals(CarPlayTransport.WIRELESS, Ntda3SettingsStore(activity).transport)
            assertEquals(WirelessHotspotMode.MANUAL, Ntda3SettingsStore(activity).wirelessMode)
            activity.finish()
        }
    }

    @Test
    fun usbAttachmentOverridesSavedWirelessMode() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val content: View = activity.findViewById(android.R.id.content)
            requireVisibleButton(content, "Connection").performClick()
            findButton(content, activity.getString(R.string.niplay_wifi_direct)).performClick()
            requireVisibleButton(content, "Start CarPlay").performClick()
            val device = mock(UsbDevice::class.java)
            `when`(device.vendorId).thenReturn(IphoneUsbMatcher.APPLE_VENDOR_ID)
            val attach = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device)

            NiPlayActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java)
                .apply { isAccessible = true }.invoke(activity, attach)
            shadowOf(Looper.getMainLooper()).idle()
            NiPlayActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.java,
                Int::class.java, Intent::class.java).apply { isAccessible = true }
                .invoke(activity, 41, android.app.Activity.RESULT_OK, null)

            assertEquals(CarPlayTransport.WIRED, awaitTransport(construction.constructed().last(), CarPlayTransport.WIRED)[2])
            assertEquals(CarPlayTransport.WIRED, Ntda3SettingsStore(activity).transport)
            activity.finish()
        }
    }

    @Test
    fun coldUsbAttachmentStartsWiredFromTheLaunchIntent() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val device = mock(UsbDevice::class.java)
            `when`(device.vendorId).thenReturn(IphoneUsbMatcher.APPLE_VENDOR_ID)
            val attach = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device)

            val activity = Robolectric.buildActivity(NiPlayActivity::class.java, attach).setup().get()
            NiPlayActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.java,
                Int::class.java, Intent::class.java).apply { isAccessible = true }
                .invoke(activity, 41, android.app.Activity.RESULT_OK, null)

            assertEquals(CarPlayTransport.WIRED,
                awaitTransport(construction.constructed().last(), CarPlayTransport.WIRED)[2])
            activity.finish()
        }
    }

    @Test
    fun nonAppleUsbAttachmentDoesNotStartCarPlay() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val device = mock(UsbDevice::class.java)
            `when`(device.vendorId).thenReturn(0x1234)
            val attach = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device)

            val activity = Robolectric.buildActivity(NiPlayActivity::class.java, attach).setup().get()

            assertEquals(0, mockingDetails(construction.constructed().last()).invocations.count {
                it.method.name == "reconnect"
            })
            activity.finish()
        }
    }

    @Test
    fun destroyClosesAfterAnyQueuedSessionStart() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val content: View = activity.findViewById(android.R.id.content)
            requireVisibleButton(content, "Connection").performClick()
            findButton(content, activity.getString(R.string.niplay_wifi_direct)).performClick()
            requireVisibleButton(content, "Start CarPlay").performClick()

            NiPlayActivity::class.java.getDeclaredMethod("onDestroy").apply { isAccessible = true }.invoke(activity)
            val session = construction.constructed().last()
            val deadline = System.nanoTime() + 2_000_000_000L
            while (mockingDetails(session).invocations.none { it.method.name == "close" } &&
                System.nanoTime() < deadline) Thread.sleep(10)
            val methods = mockingDetails(session).invocations.map { it.method.name }
            val closeIndex = methods.indexOfLast { it == "close" }

            assertTrue(closeIndex >= 0)
            assertTrue(methods.drop(closeIndex + 1).none { it == "reconnect" })
        }
    }

    private fun awaitTransport(session: Ntda3CarPlaySession, expected: CarPlayTransport): Array<Any?> {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline) {
            val latest = mockingDetails(session).invocations.lastOrNull { it.method.name == "reconnect" }
            if (latest?.arguments?.get(2) == expected) return latest.arguments
            Thread.sleep(10)
        }
        return reconnectArguments(session)
    }

    private fun reconnectCount(session: Ntda3CarPlaySession): Int =
        mockingDetails(session).invocations.count { it.method.name == "reconnect" }

    private fun awaitReconnectAfter(session: Ntda3CarPlaySession, previousCount: Int): Array<Any?> {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline) {
            val calls = mockingDetails(session).invocations.filter { it.method.name == "reconnect" }
            if (calls.size > previousCount) return calls.last().arguments
            Thread.sleep(10)
        }
        throw AssertionError("Start CarPlay did not start a session after the click")
    }

    private fun reconnectArguments(session: Ntda3CarPlaySession): Array<Any?> {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (mockingDetails(session).invocations.none { it.method.name == "reconnect" } &&
            System.nanoTime() < deadline) Thread.sleep(10)
        return mockingDetails(session).invocations.last { it.method.name == "reconnect" }.arguments
    }

    /**
     * Only the button on the page the driver is looking at: both pages share the same label.
     * openPage hides the page container, so a GONE ancestor must prune the whole subtree —
     * checking the Button's own visibility would still reach the hidden page's button.
     */
    private fun findVisibleButton(root: View, text: String): Button? {
        if (root.visibility != View.VISIBLE) return null
        if (root is Button && root.text.toString() == text) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findVisibleButton(root.getChildAt(index), text)?.let { return it }
            }
        }
        return null
    }

    private fun requireVisibleButton(root: View, text: String): Button =
        findVisibleButton(root, text) ?: throw AssertionError("Visible button not found: $text")

    private fun findButton(root: View, text: String): Button {
        if (root is Button && root.text.toString() == text) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                runCatching { return findButton(root.getChildAt(index), text) }
            }
        }
        throw AssertionError("Button not found: $text")
    }

    private fun findEditText(root: View, hint: String): EditText {
        if (root is EditText && root.hint.toString() == hint) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                runCatching { return findEditText(root.getChildAt(index), hint) }
            }
        }
        throw AssertionError("EditText not found: $hint")
    }
}
