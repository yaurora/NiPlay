package com.shilapi.niplay.ntda3

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockingDetails
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class Ntda3ConnectionRedesignUiTest {
    @Before
    fun clearPreferences() {
        RuntimeEnvironment.getApplication().getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-mdpi")
    fun wideHeadUnitUsesBalancedBentoHomeAnd3ColumnPeerCards() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val overviewColumns = field<LinearLayout>(activity, "overviewColumns")
            assertEquals(LinearLayout.HORIZONTAL, overviewColumns.orientation)
            val leftParams = overviewColumns.getChildAt(0).layoutParams as LinearLayout.LayoutParams
            val rightParams = overviewColumns.getChildAt(1).layoutParams as LinearLayout.LayoutParams
            assertEquals(5f, leftParams.weight, 0.01f)
            assertEquals(6.2f, rightParams.weight, 0.01f)

            openConnection(activity)
            val cardsContainer = peerCardsRow(activity)
            assertEquals(LinearLayout.HORIZONTAL, cardsContainer.orientation)
            assertEquals(3, cardsContainer.childCount)
            activity.finish()
        }
    }

    @Test
    @Config(qualifiers = "w800dp-h480dp-mdpi")
    fun narrowHeadUnitStacksHomeAndPeerCardsVertically() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val overviewColumns = field<LinearLayout>(activity, "overviewColumns")
            assertEquals(LinearLayout.VERTICAL, overviewColumns.orientation)

            openConnection(activity)
            val cardsContainer = peerCardsRow(activity)
            assertEquals(LinearLayout.VERTICAL, cardsContainer.orientation)
            assertEquals(3, cardsContainer.childCount)
            activity.finish()
        }
    }

    @Test
    fun selectingPeerCardUpdatesImpactAndInputsWithoutSwitchingNetworks() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = construction.constructed().last()
            openConnection(activity)

            val connectionPage = field<LinearLayout>(activity, "connectionPage")
            val sameLanPanel = field<LinearLayout>(activity, "sameLanCredentialsPanel")
            val impactTitle = field<TextView>(activity, "connectionImpactTitle")

            findButton(connectionPage, activity.getString(R.string.niplay_wifi_direct)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.GONE, sameLanPanel.visibility)
            assertEquals(activity.getString(R.string.settings_conn_wifi_direct_impact), impactTitle.text.toString())
            assertTrue(mockingDetails(session).invocations.none { it.method.name == "reconnect" })

            findButton(connectionPage, activity.getString(R.string.niplay_same_lan)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, sameLanPanel.visibility)
            assertEquals(activity.getString(R.string.settings_conn_same_lan_impact), impactTitle.text.toString())
            assertTrue(mockingDetails(session).invocations.none { it.method.name == "reconnect" })

            findButton(connectionPage, activity.getString(R.string.niplay_car_hotspot)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.GONE, sameLanPanel.visibility)
            assertEquals(activity.getString(R.string.settings_conn_hotspot_impact), impactTitle.text.toString())
            assertTrue(mockingDetails(session).invocations.none { it.method.name == "reconnect" })

            findButton(connectionPage, activity.getString(R.string.niplay_wifi_direct)).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            // Nothing was persisted until the driver clicked Start.
            assertEquals(WirelessHotspotMode.MANUAL, Ntda3SettingsStore(activity).wirelessMode)

            findButton(connectionPage, activity.getString(R.string.niplay_start_carplay)).performClick()
            val args = awaitReconnect(session)
            assertEquals(CarPlayTransport.WIRELESS, args[2])
            assertEquals(WirelessHotspotMode.WIFI_P2P, args[3])
            assertFalse(Ntda3SettingsStore(activity).wirelessMode != WirelessHotspotMode.WIFI_P2P)
            activity.finish()
        }
    }

    @Test
    fun targetPhoneButtonVisibilityFollowsTransportAndChoicesIncludeAutoAndConnectedBadge() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            openConnection(activity)

            val connectionPage = field<LinearLayout>(activity, "connectionPage")
            val phoneButton = field<Button>(activity, "preferredPhoneButton")
            assertEquals(View.GONE, phoneButton.visibility)

            findButton(connectionPage, activity.getString(R.string.settings_transport_wireless)).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, phoneButton.visibility)
            activity.finish()
        }

        val snapshot = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = "90:B7:90:ED:99:8A",
            connectedName = "iPhone16",
            pairedDevices = listOf(
                AnwPairedDevice("74:29:59:A5:23:48", "iPhoneX", 0),
                AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0),
            ),
        )
        val options = Ntda3PhoneChoices.buildOptions(
            autoLabel = "Auto",
            connectedSuffix = "Connected",
            preferredAddress = "",
            snapshot = snapshot,
        )
        assertEquals(3, options.size)
        assertEquals("", options[0].address)
        assertEquals("Auto", options[0].label)
        assertEquals("iPhoneX (74:29:59:A5:23:48)", options[1].label)
        assertEquals("iPhone16 (90:B7:90:ED:99:8A) · Connected", options[2].label)
        assertEquals(
            "Target iPhone · Auto (iPhone16)",
            Ntda3PhoneChoices.formatButtonLabel("Target iPhone", "Auto", "Connected", "", snapshot),
        )
        assertEquals(
            "Target iPhone · iPhoneX",
            Ntda3PhoneChoices.formatButtonLabel(
                "Target iPhone", "Auto", "Connected", "74:29:59:A5:23:48", snapshot,
            ),
        )
    }

    @Test
    fun summarizeForHeroAndBuildPickerItemsFollowRealBluetoothPriority() {
        val snapshot = AnwBluetoothSnapshot(
            powered = true,
            connectedAddress = "90:B7:90:ED:99:8A",
            connectedName = "iPhone 16 Pro",
            pairedDevices = listOf(
                AnwPairedDevice("74:29:59:A5:23:48", "iPhone 13", 0),
                AnwPairedDevice("90:b7:90:ed:99:8a", "iPhone 16 Pro", 0),
            ),
        )

        // Connected item is promoted first, deduplicated case-insensitively, paired items follow, Auto last.
        val autoItems = Ntda3PhoneChoices.buildPickerItems(
            autoTitle = "Auto select iPhone",
            autoSubtitle = "Prefer connected",
            unpairedSubtitle = "Unpaired target",
            preferredAddress = "",
            snapshot = snapshot,
        )
        assertEquals(3, autoItems.size)
        assertEquals("iPhone 16 Pro", autoItems[0].title)
        assertEquals("90:B7:90:ED:99:8A", autoItems[0].subtitle)
        assertTrue(autoItems[0].isConnected)
        assertFalse(autoItems[0].isSelected)
        assertEquals("iPhone 13", autoItems[1].title)
        assertEquals("74:29:59:A5:23:48", autoItems[1].subtitle)
        assertFalse(autoItems[1].isConnected)
        assertTrue(autoItems[2].isAuto)
        assertTrue(autoItems[2].isSelected)

        // Unpaired saved address is preserved as an explicit warning row.
        val unpairedItems = Ntda3PhoneChoices.buildPickerItems(
            autoTitle = "Auto select iPhone",
            autoSubtitle = "Prefer connected",
            unpairedSubtitle = "Unpaired target",
            preferredAddress = "AA:BB:CC:11:22:33",
            snapshot = snapshot,
        )
        assertEquals(4, unpairedItems.size)
        assertTrue(unpairedItems[2].isUnpairedSaved)
        assertTrue(unpairedItems[2].isSelected)
        assertEquals("AA:BB:CC:11:22:33", unpairedItems[2].title)
        assertEquals("Unpaired target", unpairedItems[2].subtitle)
        assertFalse(unpairedItems[3].isSelected)

        fun summarize(preferred: String, snap: AnwBluetoothSnapshot?, loading: Boolean = false) =
            Ntda3PhoneChoices.summarizeForHero(
                autoTitle = "Auto iPhone",
                btConnectedPinnedSubtitle = "Pinned · BT connected",
                btConnectedAutoSubtitle = "Auto · BT connected",
                pinnedWaitingSubtitle = "Pinned · Waiting",
                pairedSwitchSubtitleFormat = "%1\$d paired · Switch",
                emptyReadySubtitle = "Tap to pick",
                btOffSubtitle = "BT off",
                loadingSubtitle = "Loading...",
                preferredAddress = preferred,
                snapshot = snap,
                loading = loading,
            )

        val autoConnected = summarize("", snapshot)
        assertEquals("iPhone 16 Pro", autoConnected.title)
        assertEquals("Auto · BT connected", autoConnected.subtitle)
        assertEquals(Ntda3PhoneBadgeTone.CONNECTED, autoConnected.badgeTone)
        assertEquals(Ntda3UiTokens.STATUS_ACTIVE, autoConnected.dotColor)
        assertTrue(autoConnected.connected)

        val pinnedConnected = summarize("90:B7:90:ED:99:8A", snapshot)
        assertEquals("iPhone 16 Pro", pinnedConnected.title)
        assertEquals("Pinned · BT connected", pinnedConnected.subtitle)
        assertTrue(pinnedConnected.connected)

        val pinnedWaiting = summarize("74:29:59:A5:23:48", snapshot)
        assertEquals("iPhone 13", pinnedWaiting.title)
        assertEquals("Pinned · Waiting", pinnedWaiting.subtitle)
        assertEquals(Ntda3PhoneBadgeTone.READY, pinnedWaiting.badgeTone)
        assertFalse(pinnedWaiting.connected)

        val btOffSnapshot = AnwBluetoothSnapshot(powered = false, null, null, emptyList())
        val pinnedBtOff = summarize("74:29:59:A5:23:48", btOffSnapshot)
        assertEquals("BT off", pinnedBtOff.subtitle)
        assertEquals(Ntda3PhoneBadgeTone.WARN, pinnedBtOff.badgeTone)

        val autoPaired = summarize("", AnwBluetoothSnapshot(powered = true, null, null, snapshot.pairedDevices))
        assertEquals("Auto iPhone", autoPaired.title)
        assertEquals("2 paired · Switch", autoPaired.subtitle)
        assertEquals(Ntda3PhoneBadgeTone.AUTO, autoPaired.badgeTone)
        assertEquals(Ntda3UiTokens.ACCENT_LIGHT, autoPaired.dotColor)

        val autoEmpty = summarize("", null, loading = false)
        assertEquals("Tap to pick", autoEmpty.subtitle)
        assertEquals(Ntda3UiTokens.STATUS_IDLE, autoEmpty.dotColor)

        val autoLoading = summarize("", null, loading = true)
        assertEquals("Loading...", autoLoading.subtitle)
        assertEquals(Ntda3UiTokens.STATUS_CONNECTING, autoLoading.dotColor)
    }

    @Test
    fun startWithCarAndConnectionStartIgnoreDuplicateStartWhileSessionConnecting() {
        mockConstruction(Ntda3CarPlaySession::class.java) { mock, _ ->
            org.mockito.Mockito.`when`(mock.isSessionActiveOrConnecting).thenReturn(true)
            org.mockito.Mockito.`when`(mock.isCarPlayActive).thenReturn(false)
            org.mockito.Mockito.`when`(mock.reportedTransport).thenReturn(CarPlayTransport.WIRELESS)
            org.mockito.Mockito.`when`(mock.reportedHotspotMode).thenReturn(WirelessHotspotMode.WIFI_P2P)
        }.use { construction ->
            val store = Ntda3SettingsStore(RuntimeEnvironment.getApplication())
            store.transport = CarPlayTransport.WIRELESS
            store.wirelessMode = WirelessHotspotMode.WIFI_P2P

            val launchIntent = android.content.Intent().putExtra(Ntda3BootReceiver.START_WITH_CAR, true)
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java, launchIntent).setup().get()
            shadowOf(Looper.getMainLooper()).idle()
            val session = construction.constructed().last()

            openConnection(activity)
            val startButton = field<Button>(activity, "connectionStartButton")
            assertEquals(activity.getString(R.string.niplay_connecting), startButton.text.toString())
            assertFalse(startButton.isEnabled)
            startButton.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(mockingDetails(session).invocations.none {
                it.method.name == "reconnect" || it.method.name == "forceReconnect"
            })
            activity.finish()
        }
    }

    @Test
    fun overviewPhonePickerSavesTargetAndTriggersStopForReconnectAndForceReconnect() {
        mockConstruction(Ntda3CarPlaySession::class.java) { mock, _ ->
            org.mockito.Mockito.`when`(mock.isControllerRunning).thenReturn(true)
            org.mockito.Mockito.`when`(mock.isCarPlayActive).thenReturn(false)
            org.mockito.Mockito.`when`(mock.reportedTransport).thenReturn(CarPlayTransport.WIRELESS)
            org.mockito.Mockito.`when`(mock.reportedHotspotMode).thenReturn(WirelessHotspotMode.WIFI_P2P)
        }.use { construction ->
            val store = Ntda3SettingsStore(RuntimeEnvironment.getApplication())
            store.transport = CarPlayTransport.WIRELESS
            store.wirelessMode = WirelessHotspotMode.WIFI_P2P

            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = construction.constructed().last()
            val snapshot = AnwBluetoothSnapshot(
                powered = true,
                connectedAddress = "74:29:59:A5:23:48",
                connectedName = "iPhoneX",
                pairedDevices = listOf(
                    AnwPairedDevice("74:29:59:A5:23:48", "iPhoneX", 0),
                    AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0),
                ),
            )

            NiPlayActivity::class.java.getDeclaredMethod(
                "showPreferredPhoneDialog",
                AnwBluetoothSnapshot::class.java,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }.invoke(activity, snapshot, true)
            shadowOf(Looper.getMainLooper()).idle()

            val picker = field<Ntda3PhonePickerDialog?>(activity, "activePhonePickerDialog")!!
            assertTrue(picker.isShowing)
            assertTrue(
                anyTextViewEquals(
                    picker.rootView,
                    activity.getString(R.string.settings_overview_switch_phone_dialog_title),
                ),
            )
            val phone16Card = findCardWithTitle(picker.rootView, "iPhone16")
            phone16Card.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(picker.isShowing)
            assertEquals("90:B7:90:ED:99:8A", Ntda3SettingsStore(activity).preferredBluetoothAddress)

            val deadline = System.nanoTime() + 2_000_000_000L
            while (mockingDetails(session).invocations.none { it.method.name == "forceReconnect" } &&
                System.nanoTime() < deadline
            ) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertTrue(mockingDetails(session).invocations.any {
                it.method.name == "stopForReconnect" && it.arguments.firstOrNull() == false
            })
            val args = mockingDetails(session).invocations.last { it.method.name == "forceReconnect" }.arguments
            assertEquals(CarPlayTransport.WIRELESS, args[2])
            assertEquals(WirelessHotspotMode.WIFI_P2P, args[3])
            activity.finish()
        }
    }

    @Test
    fun phonePickerUpdatesInPlaceFromLoadingAndBtOffBannerToLiveDevices() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            var refreshedCount = 0
            val picker = Ntda3PhonePickerDialog(
                context = activity,
                titleText = activity.getString(R.string.settings_overview_switch_phone_dialog_title),
                subtitleText = activity.getString(R.string.settings_phone_picker_subtitle_save),
                preferredAddress = "",
                onSelect = {},
                onRefresh = { refreshedCount++ },
            )
            picker.show(snapshot = null, loading = true)
            assertTrue(picker.isShowing)
            assertTrue(
                anyTextViewEquals(
                    picker.rootView,
                    activity.getString(R.string.settings_phone_picker_status_refreshing),
                ),
            )
            val refreshButton = findButton(picker.rootView, activity.getString(R.string.settings_phone_picker_status_refreshing))
            assertFalse(refreshButton.isEnabled)

            // Transition to BT off shows warning banner cleanly without closing dialog.
            picker.update(
                snapshot = AnwBluetoothSnapshot(powered = false, null, null, emptyList()),
                loading = false,
            )
            assertTrue(picker.isShowing)
            assertTrue(
                anyVisibleTextViewEquals(
                    picker.rootView,
                    activity.getString(R.string.settings_phone_picker_banner_bt_off),
                ),
            )

            // Subsequent update populates live devices and clears warning banner.
            picker.update(
                snapshot = AnwBluetoothSnapshot(
                    powered = true,
                    connectedAddress = "90:B7:90:ED:99:8A",
                    connectedName = "iPhone 16 Pro",
                    pairedDevices = listOf(AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone 16 Pro", 0)),
                ),
                loading = false,
            )
            assertTrue(picker.isShowing)
            assertFalse(
                anyVisibleTextViewEquals(
                    picker.rootView,
                    activity.getString(R.string.settings_phone_picker_banner_bt_off),
                ),
            )
            assertTrue(anyTextViewEquals(picker.rootView, "iPhone 16 Pro"))
            findButton(picker.rootView, activity.getString(R.string.settings_phone_picker_refresh)).performClick()
            assertEquals(1, refreshedCount)

            picker.dismiss()
            assertFalse(picker.isShowing)
            activity.finish()
        }
    }

    private fun anyTextViewEquals(root: View, text: String): Boolean {
        if (root is android.widget.TextView && root.text.toString() == text) return true
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                if (anyTextViewEquals(root.getChildAt(index), text)) return true
            }
        }
        return false
    }

    private fun anyVisibleTextViewEquals(root: View, text: String): Boolean {
        if (root.visibility != View.VISIBLE) return false
        if (root is android.widget.TextView && root.text.toString() == text) return true
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                if (anyVisibleTextViewEquals(root.getChildAt(index), text)) return true
            }
        }
        return false
    }

    private fun findCardWithTitle(root: View, title: String): LinearLayout {
        if (root is LinearLayout && root.isClickable && anyTextViewEquals(root, title)) {
            return root
        }
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                runCatching { return findCardWithTitle(root.getChildAt(index), title) }
            }
        }
        throw AssertionError("Clickable card not found for title: $title")
    }

    private fun openConnection(activity: NiPlayActivity) {
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        findButton(root, activity.getString(R.string.niplay_connection_settings)).performClick()
    }

    private fun peerCardsRow(activity: NiPlayActivity): LinearLayout {
        val wifiDirectButton = findButton(
            field<LinearLayout>(activity, "connectionPage"),
            activity.getString(R.string.niplay_wifi_direct),
        )
        val card = wifiDirectButton.parent as ViewGroup
        return card.parent as LinearLayout
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: NiPlayActivity, name: String): T =
        NiPlayActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private fun findButton(root: View, text: String): Button {
        if (root is Button && root.text.toString() == text) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                runCatching { return findButton(root.getChildAt(index), text) }
            }
        }
        throw AssertionError("Button not found: $text")
    }

    private fun awaitReconnect(session: Ntda3CarPlaySession): Array<Any?> {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (mockingDetails(session).invocations.none { it.method.name == "reconnect" } &&
            System.nanoTime() < deadline
        ) {
            Thread.sleep(10)
        }
        return mockingDetails(session).invocations.last { it.method.name == "reconnect" }.arguments
    }
}
