package com.shilapi.niplay.ntda3

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.ConnectionFailureCause
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w1280dp-h720dp")
class Ntda3OverviewUiTest {
    @Before
    fun clearPreferences() {
        RuntimeEnvironment.getApplication().getSharedPreferences("niplay_carplay", 0).edit().clear().commit()
    }

    @Test
    fun overviewShowsIdleUntilTheSessionReportsRealState() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            assertEquals(activity.getString(R.string.niplay_status_not_connected), statusTitle(activity))
            assertEquals(activity.getString(R.string.niplay_engine_not_initialized), statusDetail(activity))
            assertEquals(activity.getString(R.string.niplay_start_carplay), primary(activity).text.toString())
            assertTrue(primary(activity).isEnabled)
            activity.finish()
        }
    }

    @Test
    fun theLogStartsEmptySoNothingLooksLikeADeviceReport() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            assertEquals("", (view(activity, "statusView") as TextView).text.toString())
            assertEquals(View.GONE, view(activity, "diagnosticStatusLine").visibility)
            activity.finish()
        }
    }

    @Test
    fun aReportedFailureDrivesTheCardAndKeepsTheGuidance() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            statusObserver(reportingSession(construction.constructed().single()))
                .invoke(CarPlayStatus.Failed("hotspot off", knownCause = ConnectionFailureCause.CAR_HOTSPOT_OFF))
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(activity.getString(R.string.niplay_status_failed), statusTitle(activity))
            assertTrue(statusDetail(activity)
                .contains(activity.getString(R.string.niplay_guidance_car_hotspot_off)))
            assertEquals(activity.getString(R.string.niplay_start_carplay), primary(activity).text.toString())
            assertTrue(primary(activity).isEnabled)
            activity.finish()
        }
    }

    @Test
    fun failureGuidanceUsesTheTransportTheSessionActuallyReports() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            // Saved settings say Wi-Fi Direct; the session reports the car hotspot it really used.
            val session = reportingSession(construction.constructed().single())
            `when`(session.reportedTransport).thenReturn(CarPlayTransport.WIRELESS)
            `when`(session.reportedHotspotMode).thenReturn(WirelessHotspotMode.MANUAL)

            statusObserver(session).invoke(CarPlayStatus.Failed("hotspot is off"))
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(statusDetail(activity)
                .contains(activity.getString(R.string.niplay_guidance_hotspot)))
            assertFalse(statusDetail(activity)
                .contains(activity.getString(R.string.niplay_guidance_wifi_direct)))
            activity.finish()
        }
    }

    @Test
    fun anActiveWiredSessionOffersReturnToCarPlay() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = reportingSession(construction.constructed().single())
            `when`(session.isCarPlayActive).thenReturn(true)

            // The wired path only ever reports milestones, never WirelessActive.
            statusObserver(session).invoke(CarPlayStatus.RunningControl)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(activity.getString(R.string.niplay_carplay_session_active), statusTitle(activity))
            assertEquals(activity.getString(R.string.niplay_return_carplay), primary(activity).text.toString())
            assertTrue(primary(activity).isEnabled)
            activity.finish()
        }
    }

    @Test
    fun aConnectingSessionDisablesThePrimaryAction() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            statusObserver(reportingSession(construction.constructed().single()))
                .invoke(CarPlayStatus.RunningControl)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(activity.getString(R.string.niplay_status_connecting), statusTitle(activity))
            assertEquals(activity.getString(R.string.niplay_start_carplay), primary(activity).text.toString())
            assertFalse(primary(activity).isEnabled)
            activity.finish()
        }
    }

    @Test
    fun anEndedSessionClearsTheActiveCard() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = reportingSession(construction.constructed().single())
            `when`(session.isCarPlayActive).thenReturn(true)
            statusObserver(session).invoke(CarPlayStatus.WirelessActive)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(activity.getString(R.string.niplay_carplay_session_active), statusTitle(activity))

            `when`(session.isCarPlayActive).thenReturn(false)
            statusObserver(session).invoke(CarPlayStatus.ControlEnded)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(activity.getString(R.string.niplay_status_not_connected), statusTitle(activity))
            assertEquals(activity.getString(R.string.niplay_status_control_ended), statusDetail(activity))
            assertEquals(activity.getString(R.string.niplay_start_carplay), primary(activity).text.toString())
            assertTrue(primary(activity).isEnabled)
            activity.finish()
        }
    }

    @Test
    fun aNewStartDoesNotKeepThePreviousFailure() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            statusObserver(reportingSession(construction.constructed().single()))
                .invoke(CarPlayStatus.Failed("hotspot off", knownCause = ConnectionFailureCause.CAR_HOTSPOT_OFF))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(activity.getString(R.string.niplay_status_failed), statusTitle(activity))

            NiPlayActivity::class.java.getDeclaredMethod("startWiredCarPlay")
                .apply { isAccessible = true }.invoke(activity)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(activity.getString(R.string.niplay_status_not_connected), statusTitle(activity))
            activity.finish()
        }
    }

    @Test
    fun overviewOffersThePrimaryActionAndTheDriverEntries() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)

            listOf(R.string.niplay_start_carplay, R.string.niplay_connection_settings,
                R.string.niplay_display_settings, R.string.niplay_vehicle_data, R.string.niplay_siri)
                .forEach { findButton(root, activity.getString(it)) }

            findButton(root, activity.getString(R.string.niplay_display_settings)).performClick()

            assertEquals(View.GONE, view(activity, "homePage").visibility)
            assertEquals(View.VISIBLE, view(activity, "displayPage").visibility)
            activity.finish()
        }
    }

    @Test
    fun aFullWindowPutsTheStatusBesideTheShortcuts() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            val columns = layoutOverview(activity)
            val status = columns.getChildAt(0)
            val shortcuts = columns.getChildAt(1)

            assertTrue(status.right <= shortcuts.left)
            assertTrue(shortcuts.left > 0)
            activity.finish()
        }
    }

    @Test
    @Config(qualifiers = "w480dp-h800dp")
    fun aNarrowWindowStacksTheStatusAboveTheShortcuts() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()

            val columns = layoutOverview(activity)
            val status = columns.getChildAt(0)
            val shortcuts = columns.getChildAt(1)

            assertTrue(status.bottom <= shortcuts.top)
            assertEquals(columns.width, status.width)
            activity.finish()
        }
    }

    @Test
    fun overviewSecondaryButtonsShareAlignmentAndCardOmitsVersionFooter() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val siri = findButton(root, activity.getString(R.string.niplay_siri))
            val preview = findButton(root, activity.getString(R.string.settings_preview_title))

            assertEquals(android.view.Gravity.CENTER, siri.gravity and android.view.Gravity.CENTER)
            assertEquals(siri.gravity, preview.gravity)
            assertTrue(siri.background is android.graphics.drawable.GradientDrawable)
            assertTrue(preview.background is android.graphics.drawable.GradientDrawable)

            val heroCard = siri.parent.parent as ViewGroup
            assertFalse(anyTextViewContains(heroCard, activity.getString(R.string.niplay_version_format, BuildConfig.VERSION_NAME)))
            activity.finish()
        }
    }

    @Test
    fun overviewOmitsWastedBrandHeaderAndAlignsSymmetricalTwoByThreeBentoGrid() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)

            val homePage = view(activity, "homePage")
            assertEquals(View.VISIBLE, homePage.visibility)
            assertFalse(anyVisibleTextViewEquals(root, activity.getString(R.string.app_name)))
            assertFalse(anyTextViewContains(homePage, activity.getString(R.string.app_name)))
            assertFalse(anyTextViewContains(root, activity.getString(R.string.niplay_subtitle)))
            assertTrue((view(activity, "controls") as ScrollView).isFillViewport)

            val columns = view(activity, "overviewColumns") as ViewGroup
            val width = activity.resources.displayMetrics.widthPixels
            val height = activity.resources.displayMetrics.heightPixels
            columns.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
            )
            columns.layout(0, 0, width, height)

            val heroCard = columns.getChildAt(0)
            val bentoGrid = columns.getChildAt(1) as ViewGroup
            assertEquals(heroCard.top, bentoGrid.top)
            assertEquals(heroCard.bottom, bentoGrid.bottom)
            assertEquals(heroCard.height, bentoGrid.height)
            assertEquals(3, bentoGrid.childCount)
            val expectedRowHeight = bentoGrid.getChildAt(0).height
            assertTrue(expectedRowHeight > 0)
            for (rowIndex in 0 until bentoGrid.childCount) {
                val row = bentoGrid.getChildAt(rowIndex) as ViewGroup
                assertEquals(2, row.childCount)
                assertTrue(kotlin.math.abs(row.height - expectedRowHeight) <= 1)
                for (colIndex in 0 until row.childCount) {
                    assertTrue(hasDescendantOfClass(row.getChildAt(colIndex), Ntda3NavIconBadge::class.java))
                }
            }
            assertEquals(Ntda3UiTokens.ON_ACCENT, primary(activity).currentTextColor)
            assertTrue((view(activity, "overviewGlanceLine1") as TextView).text.isNotBlank())
            assertTrue((view(activity, "overviewGlanceLine2") as TextView).text.isNotBlank())
            activity.finish()
        }
    }

    @Test
    fun liveActivityStatusFoldsInsideHeroCardAndDoesNotFloodSubpages() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = reportingSession(construction.constructed().single())
            val columns = layoutOverview(activity)
            val heroCard = columns.getChildAt(0)
            val bentoGrid = columns.getChildAt(1)
            val diagnosticLine = view(activity, "diagnosticStatusLine") as TextView
            val heroActivity = view(activity, "heroActivityContainer")
            val subpageBanner = view(activity, "subpageStatusBanner") as TextView

            assertTrue("diagnosticStatusLine must live inside heroCard", isDescendantView(heroCard, diagnosticLine))

            // Failure shows clean driver guidance without technical detail in Hero card, and zero top banners across subpages.
            statusObserver(session).invoke(CarPlayStatus.Failed("ANW remote device is unavailable"))
            shadowOf(Looper.getMainLooper()).idle()
            val detail = statusDetail(activity)
            assertFalse("Hero detail must stay free of technical detail noise", detail.contains("Technical detail"))
            assertFalse("Hero detail must stay free of technical detail noise", detail.contains("技术详情"))

            val fullFailureWithTech = activity.getString(
                R.string.niplay_failure_with_guidance,
                detail,
                "ANW remote device is unavailable",
            )
            NiPlayActivity::class.java.getDeclaredMethod("showSessionStatus", String::class.java)
                .apply { isAccessible = true }.invoke(activity, fullFailureWithTech)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.GONE, subpageBanner.visibility)
            assertEquals(View.GONE, heroActivity.visibility)
            assertEquals(heroCard.top, bentoGrid.top)

            for (method in listOf("showAbout", "showDisplay", "showAudio", "showVehicle", "showConnection")) {
                NiPlayActivity::class.java.getDeclaredMethod(method).apply { isAccessible = true }.invoke(activity)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals("Subpage $method must not show session failure banner", View.GONE, subpageBanner.visibility)
            }

            // Distinct non-technical session activity shows inside Hero card on Overview, but never floods subpages like About.
            NiPlayActivity::class.java.getDeclaredMethod("showHome").apply { isAccessible = true }.invoke(activity)
            shadowOf(Looper.getMainLooper()).idle()
            val activityText = "Wi-Fi Direct: waiting for iPhone"
            NiPlayActivity::class.java.getDeclaredMethod("showSessionStatus", String::class.java)
                .apply { isAccessible = true }.invoke(activity, activityText)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.GONE, subpageBanner.visibility)
            assertEquals(View.VISIBLE, heroActivity.visibility)
            assertEquals(activityText, diagnosticLine.text.toString())

            NiPlayActivity::class.java.getDeclaredMethod("showAbout").apply { isAccessible = true }.invoke(activity)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.GONE, subpageBanner.visibility)

            // Page-local feedback (e.g. Same LAN validation on Connection) appears on that subpage only and clears when leaving it.
            NiPlayActivity::class.java.getDeclaredMethod("showConnection").apply { isAccessible = true }.invoke(activity)
            shadowOf(Looper.getMainLooper()).idle()
            val validationText = "Same LAN: Enter the router name"
            NiPlayActivity::class.java.getDeclaredMethod("showDiagnostic", String::class.java)
                .apply { isAccessible = true }.invoke(activity, validationText)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, subpageBanner.visibility)
            assertEquals(validationText, subpageBanner.text.toString())

            NiPlayActivity::class.java.getDeclaredMethod("showAbout").apply { isAccessible = true }.invoke(activity)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.GONE, subpageBanner.visibility)

            NiPlayActivity::class.java.getDeclaredMethod("showHome").apply { isAccessible = true }.invoke(activity)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.GONE, subpageBanner.visibility)
            assertEquals(View.VISIBLE, heroActivity.visibility)
            activity.finish()
        }
    }

    @Test
    fun overviewPhoneReconnectButtonLivesInHeroUpdatesWithSnapshotStaysClickableAndRecoversFromBtWaitStop() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val columns = layoutOverview(activity)
            val heroCard = columns.getChildAt(0)
            val phoneCard = view(activity, "overviewPhoneCard")
            val phoneBadge = view(activity, "overviewPhoneBadge") as Ntda3PhoneIconBadge
            val phoneTitle = view(activity, "overviewPhoneTitle") as TextView
            val phoneSubtitle = view(activity, "overviewPhoneSubtitle") as TextView
            val phoneButton = view(activity, "overviewPhoneReconnectButton") as Button
            assertTrue("overviewPhoneCard must live inside heroCard", isDescendantView(heroCard, phoneCard))
            assertTrue("overviewPhoneReconnectButton must live inside overviewPhoneCard", isDescendantView(phoneCard, phoneButton))
            assertTrue(phoneCard.isClickable)
            assertTrue(phoneButton.isEnabled)
            assertEquals(activity.getString(R.string.settings_overview_phone_auto_title), phoneTitle.text.toString())
            assertEquals(activity.getString(R.string.settings_overview_phone_sub_empty_ready), phoneSubtitle.text.toString())
            assertEquals(Ntda3PhoneBadgeTone.AUTO, phoneBadge.tone)

            // Snapshot update refreshes the overview hero phone card title, subtitle, and badge tone.
            val snap = AnwBluetoothSnapshot(
                powered = true,
                connectedAddress = "90:B7:90:ED:99:8A",
                connectedName = "iPhone16",
                pairedDevices = listOf(AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0)),
            )
            NiPlayActivity::class.java.getDeclaredField("latestBluetoothSnapshot")
                .apply { isAccessible = true }.set(activity, snap)
            NiPlayActivity::class.java.getDeclaredMethod("refreshHomeTiles")
                .apply { isAccessible = true }.invoke(activity)
            assertEquals("iPhone16", phoneTitle.text.toString())
            assertEquals(
                activity.getString(R.string.settings_overview_phone_sub_bt_connected_auto),
                phoneSubtitle.text.toString(),
            )
            assertEquals(Ntda3PhoneBadgeTone.CONNECTED, phoneBadge.tone)

            // During CONNECTING (waiting for BT), primaryButton is disabled, while overviewPhoneCard & button stay clickable!
            NiPlayActivity::class.java.getDeclaredField("awaitingBluetoothForWirelessStart")
                .apply { isAccessible = true }.setBoolean(activity, true)
            NiPlayActivity::class.java.getDeclaredField("awaitingBluetoothDeviceName")
                .apply { isAccessible = true }.set(activity, "iPhone16")
            NiPlayActivity::class.java.getDeclaredMethod("refreshOverviewStatus")
                .apply { isAccessible = true }.invoke(activity)
            assertFalse(primary(activity).isEnabled)
            assertTrue(phoneButton.isEnabled)
            assertTrue(phoneCard.isClickable)

            // When bluetoothAutoConnector ends waiting (e.g. EXHAUSTED), onWaitEnded clears awaiting state and re-enables primaryButton.
            val connectorField = NiPlayActivity::class.java.getDeclaredField("bluetoothAutoConnector")
                .apply { isAccessible = true }.get(activity)
            val onWaitEndedField = Ntda3BluetoothAutoConnector::class.java.getDeclaredField("onWaitEnded")
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val onWaitEnded = onWaitEndedField.get(connectorField) as (BluetoothWaitStopReason) -> Unit
            onWaitEnded(BluetoothWaitStopReason.EXHAUSTED)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(activity.getString(R.string.niplay_status_failed), statusTitle(activity))
            assertTrue(primary(activity).isEnabled)
            assertFalse(
                NiPlayActivity::class.java.getDeclaredField("awaitingBluetoothForWirelessStart")
                    .apply { isAccessible = true }.getBoolean(activity),
            )
            assertTrue(mockingDetails(construction.constructed().single()).invocations.isNotEmpty())
            activity.finish()
        }
    }

    @Test
    fun failedOrEndedSessionDoesNotNudgeOrAutoRestartOnConnectedCallback() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = reportingSession(construction.constructed().single())

            val connectorField = NiPlayActivity::class.java.getDeclaredField("bluetoothAutoConnector")
                .apply { isAccessible = true }
            val connector = connectorField.get(activity) as Ntda3BluetoothAutoConnector
            val genField = Ntda3BluetoothAutoConnector::class.java.getDeclaredField("generation")
                .apply { isAccessible = true }
            val genBeforeFailure = genField.getLong(connector)

            statusObserver(session).invoke(CarPlayStatus.Failed("bt busy"))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(genBeforeFailure, genField.getLong(connector))

            statusObserver(session).invoke(CarPlayStatus.ControlEnded)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(genBeforeFailure, genField.getLong(connector))

            // Even if Bluetooth reports Connected while lastCarPlayStatus is Failed/ControlEnded
            // and we are not explicitly awaiting a start, onConnected must not relaunch CarPlay.
            val startGenField = NiPlayActivity::class.java.getDeclaredField("startGeneration")
                .apply { isAccessible = true }
            val startGenBefore = startGenField.getLong(activity)
            val onConnectedField = Ntda3BluetoothAutoConnector::class.java.getDeclaredField("onConnected")
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val onConnected = onConnectedField.get(connector) as () -> Unit
            onConnected()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(startGenBefore, startGenField.getLong(activity))
            activity.finish()
        }
    }

    @Test
    fun wirelessLaunchInFlightKeepsAutoConnectorConnectingAndHandlesOtherDeviceDecision() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val connectorField = NiPlayActivity::class.java.getDeclaredField("bluetoothAutoConnector")
                .apply { isAccessible = true }
            val connector = connectorField.get(activity) as Ntda3BluetoothAutoConnector
            val isConnectingField = Ntda3BluetoothAutoConnector::class.java.getDeclaredField("isSessionConnecting")
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val isSessionConnecting = isConnectingField.get(connector) as () -> Boolean

            assertFalse(isSessionConnecting())
            NiPlayActivity::class.java.getDeclaredField("wirelessLaunchInFlightGeneration")
                .apply { isAccessible = true }.setLong(activity, 7L)
            assertTrue(isSessionConnecting())
            NiPlayActivity::class.java.getDeclaredField("wirelessLaunchInFlightGeneration")
                .apply { isAccessible = true }.setLong(activity, 0L)
            assertFalse(isSessionConnecting())

            val decision = decideWirelessBluetoothGate(
                AnwProactiveBluetoothResult.OtherDeviceConnected(
                    connectedAddress = "74:29:59:A5:23:48",
                    preferredAddress = "90:B7:90:ED:99:8A",
                    snapshot = AnwBluetoothSnapshot(true, "74:29:59:A5:23:48", "iPhoneX", emptyList()),
                ),
            )
            assertTrue(decision is WirelessBluetoothGateDecision.FailOtherDeviceConnected)
            NiPlayActivity::class.java.getDeclaredField("awaitingBluetoothForWirelessStart")
                .apply { isAccessible = true }.setBoolean(activity, true)
            val failDecision = decision as WirelessBluetoothGateDecision.FailOtherDeviceConnected
            NiPlayActivity::class.java.getDeclaredMethod("renderOverviewStatus", CarPlayStatus::class.java)
                .apply { isAccessible = true }.invoke(
                    activity,
                    CarPlayStatus.Failed(
                        "Another Bluetooth phone (${failDecision.connectedAddress}) is connected " +
                            "instead of ${failDecision.preferredAddress}",
                    ),
                )
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(activity.getString(R.string.niplay_status_failed), statusTitle(activity))
            assertFalse(
                NiPlayActivity::class.java.getDeclaredField("awaitingBluetoothForWirelessStart")
                    .apply { isAccessible = true }.getBoolean(activity),
            )
            assertTrue(mockingDetails(construction.constructed().single()).invocations.isNotEmpty())
            activity.finish()
        }
    }

    @Test
    fun duplicateUsbAttachIgnoredWhileWiredActiveOrInFlightAndPermittedAfterFailure() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = reportingSession(construction.constructed().single())
            val appleDevice = org.mockito.Mockito.mock(android.hardware.usb.UsbDevice::class.java)
            `when`(appleDevice.vendorId).thenReturn(com.shilapi.xcertplay.transport.IphoneUsbMatcher.APPLE_VENDOR_ID)
            val usbIntent = android.content.Intent(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED)
                .putExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE, appleDevice)
            val startGenField = NiPlayActivity::class.java.getDeclaredField("startGeneration")
                .apply { isAccessible = true }

            `when`(session.isWiredSessionActiveOrConnecting).thenReturn(true)
            val beforeActive = startGenField.getLong(activity)
            NiPlayActivity::class.java.getDeclaredMethod("handleLaunchIntent", android.content.Intent::class.java)
                .apply { isAccessible = true }.invoke(activity, usbIntent)
            assertEquals(beforeActive, startGenField.getLong(activity))

            // In-flight wired launch also deduplicates a second USB attach.
            `when`(session.isWiredSessionActiveOrConnecting).thenReturn(false)
            NiPlayActivity::class.java.getDeclaredField("wiredLaunchInFlightGeneration")
                .apply { isAccessible = true }.setLong(activity, 5L)
            NiPlayActivity::class.java.getDeclaredMethod("handleLaunchIntent", android.content.Intent::class.java)
                .apply { isAccessible = true }.invoke(activity, usbIntent)
            assertEquals(beforeActive, startGenField.getLong(activity))

            // Once idle/failed, replugging Apple USB starts wired CarPlay cleanly.
            NiPlayActivity::class.java.getDeclaredField("wiredLaunchInFlightGeneration")
                .apply { isAccessible = true }.setLong(activity, 0L)
            NiPlayActivity::class.java.getDeclaredMethod("handleLaunchIntent", android.content.Intent::class.java)
                .apply { isAccessible = true }.invoke(activity, usbIntent)
            assertEquals(beforeActive + 1, startGenField.getLong(activity))
            activity.finish()
        }
    }

    @Test
    fun configurationChangeWhileControlsHiddenDoesNotRevealOverlayOrStartOtaOrVehiclePolling() {
        mockConstruction(Ntda3CarPlaySession::class.java).use {
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().start().get()
            NiPlayActivity::class.java.getDeclaredMethod("openPage", Class.forName("com.shilapi.niplay.ntda3.NiPlayActivity\$Page"), Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(
                    activity,
                    Class.forName("com.shilapi.niplay.ntda3.NiPlayActivity\$Page").enumConstants!!.first { it.toString() == "ABOUT" },
                    false,
                )
            val controls = view(activity, "controls")
            assertEquals(View.GONE, controls.visibility)

            val lanOta = NiPlayActivity::class.java.getDeclaredField("lanOtaServer")
                .apply { isAccessible = true }.get(activity) as Ntda3LanOtaServer
            assertFalse(lanOta.isRunning)

            val newConfig = android.content.res.Configuration(activity.resources.configuration).apply {
                orientation = if (orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
                    android.content.res.Configuration.ORIENTATION_PORTRAIT
                } else {
                    android.content.res.Configuration.ORIENTATION_LANDSCAPE
                }
            }
            activity.onConfigurationChanged(newConfig)
            assertEquals(View.GONE, view(activity, "controls").visibility)
            assertFalse(lanOta.isRunning)
            activity.finish()
        }
    }

    @Test
    fun renderOverviewStatusStopsVehicleSignalsWhenBackgroundedAndIdle() {
        mockConstruction(Ntda3CarPlaySession::class.java).use { construction ->
            val activity = Robolectric.buildActivity(NiPlayActivity::class.java).setup().get()
            val session = reportingSession(construction.constructed().single())
            val seam = org.mockito.Mockito.mock(HsaeVehicleSignals::class.java)
            NiPlayActivity::class.java.getDeclaredField("vehicleSignals")
                .apply { isAccessible = true }.set(activity, seam)
            NiPlayActivity::class.java.getDeclaredField("activityStarted")
                .apply { isAccessible = true }.setBoolean(activity, false)
            `when`(session.isSessionActiveOrConnecting).thenReturn(false)

            statusObserver(session).invoke(CarPlayStatus.ControlEnded)
            shadowOf(Looper.getMainLooper()).idle()

            org.mockito.Mockito.verify(seam).close()
            activity.finish()
        }
    }

    private fun isDescendantView(root: View, target: View): Boolean {
        if (root === target) return true
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                if (isDescendantView(root.getChildAt(index), target)) return true
            }
        }
        return false
    }

    private fun hasDescendantOfClass(root: View, target: Class<out View>): Boolean {
        if (target.isInstance(root)) return true
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                if (hasDescendantOfClass(root.getChildAt(index), target)) return true
            }
        }
        return false
    }

    private fun anyTextViewContains(root: View, text: String): Boolean {
        if (root is TextView && root.text.toString().contains(text)) return true
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                if (anyTextViewContains(root.getChildAt(index), text)) return true
            }
        }
        return false
    }

    private fun anyVisibleTextViewEquals(root: View, text: String): Boolean {
        if (root.visibility != View.VISIBLE) return false
        if (root is TextView && root.text.toString() == text) return true
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                if (anyVisibleTextViewEquals(root.getChildAt(index), text)) return true
            }
        }
        return false
    }

    private fun layoutOverview(activity: NiPlayActivity): ViewGroup {
        val columns = view(activity, "overviewColumns") as ViewGroup
        val width = activity.resources.displayMetrics.widthPixels
        columns.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        columns.layout(0, 0, width, columns.measuredHeight)
        return columns
    }

    private fun statusTitle(activity: NiPlayActivity) =
        (view(activity, "overviewStatusTitle") as TextView).text.toString()

    private fun statusDetail(activity: NiPlayActivity) =
        (view(activity, "overviewStatusDetail") as TextView).text.toString()

    private fun primary(activity: NiPlayActivity) = view(activity, "primaryButton") as Button

    private fun view(activity: NiPlayActivity, field: String): View =
        NiPlayActivity::class.java.getDeclaredField(field).apply { isAccessible = true }.get(activity) as View

    /** The real session always reports both; a mock needs them stubbed before the card can render. */
    private fun reportingSession(session: Ntda3CarPlaySession) = session.apply {
        `when`(reportedTransport).thenReturn(CarPlayTransport.WIRED)
        `when`(reportedHotspotMode).thenReturn(WirelessHotspotMode.WIFI_P2P)
    }

    private fun statusObserver(session: Ntda3CarPlaySession): (CarPlayStatus) -> Unit =
        mockingDetails(session).invocations.first { it.method.name == "observeStatus" }
            .arguments.first() as (CarPlayStatus) -> Unit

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
