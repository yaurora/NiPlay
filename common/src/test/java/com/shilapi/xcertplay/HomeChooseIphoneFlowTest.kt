// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.Manifest
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.ParcelUuid
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.setup.SetupGuide
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowBluetoothAdapter
import org.robolectric.shadows.ShadowBluetoothDevice
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

/** End-to-end Robolectric checks for Home and Settings "Choose iPhone" discovery, bonding, and CarPlay handoff. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 33], qualifiers = "en-w1000dp-h700dp-land")
@LooperMode(LooperMode.Mode.PAUSED)
class HomeChooseIphoneFlowTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<ActivityController<DiPlayActivity>>()
    private var bootstrapReady = false

    @Before fun setUp() {
        bootstrapReady = ReflectionHelpers.getField(DiPlayBootstrap, "ready")
        ReflectionHelpers.setField(DiPlayBootstrap, "ready", true)
        context.getSharedPreferences("diplay", 0).edit()
            .clear()
            .putBoolean("notification_asked", true)
            .commit()
        context.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
        SetupGuide.markSeen(context)
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.WIFI_P2P)
        CarPlayBackgroundSession.clear()
        ShadowBluetoothAdapter.setIsBluetoothSupported(true)
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setBondedDevices(emptySet())
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
        )
    }

    @After fun tearDown() {
        controllers.forEach { it.pause().stop().destroy() }
        ReflectionHelpers.setField(DiPlayBootstrap, "ready", bootstrapReady)
        CarPlayBackgroundSession.clear()
        ShadowBluetoothAdapter.reset()
        ShadowBluetoothDevice.reset()
    }

    private fun openPage(page: String = "home"): ActivityController<DiPlayActivity> {
        val intent = Intent(context, DiPlayActivity::class.java).putExtra("page", page)
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java, intent).create()
        ReflectionHelpers.setField(controller.get(), "setupError", null)
        controller.start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        controllers += controller
        return controller
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun texts(view: View): List<TextView> = descendants(view).filterIsInstance<TextView>().toList()

    private fun clickRowContaining(dialog: AlertDialog, label: String) {
        val decor = dialog.window!!.decorView
        val match = texts(decor).first { it.text.toString() == label }
        var current: View? = match
        while (current != null && !current.isClickable) {
            current = current.parent as? View
        }
        assertNotNull("Clickable row not found for $label", current)
        current!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun homeChooseIphoneDiscoversPairsAndStartsCarPlay() {
        val controller = openPage("home")
        val screen = controller.get()
        val adapter = BluetoothAdapter.getDefaultAdapter()

        texts(screen.window.decorView).filterIsInstance<Button>()
            .single { it.text.toString() == screen.getString(R.string.choose_iphone) }
            .performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(dialog)
        assertTrue(dialog.isShowing)
        assertTrue(adapter.isDiscovering)

        val nearby = adapter.getRemoteDevice("11:22:33:44:55:66")
        shadowOf(nearby).apply {
            setName("Test iPhone")
            setType(BluetoothDevice.DEVICE_TYPE_DUAL)
            setBondState(BluetoothDevice.BOND_NONE)
            setCreatedBond(true)
        }
        RuntimeEnvironment.getApplication().sendBroadcast(
            Intent(BluetoothDevice.ACTION_FOUND).apply {
                putExtra(BluetoothDevice.EXTRA_DEVICE, nearby)
                putExtra(BluetoothDevice.EXTRA_NAME, "Test iPhone")
                putExtra(BluetoothDevice.EXTRA_RSSI, (-48).toShort())
            },
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(texts(dialog.window!!.decorView).any { it.text.toString() == "Test iPhone" })

        clickRowContaining(dialog, "Test iPhone")

        assertEquals(BluetoothDevice.BOND_BONDED, nearby.bondState)
        assertEquals(1, shadowOf(nearby).fetchUuidsWithSdpCount)

        // Complete post-bond SDP settle via ACTION_UUID.
        RuntimeEnvironment.getApplication().sendBroadcast(
            Intent(BluetoothDevice.ACTION_UUID).apply {
                putExtra(BluetoothDevice.EXTRA_DEVICE, nearby)
                putExtra(BluetoothDevice.EXTRA_UUID, arrayOf(ParcelUuid(IphoneBluetoothFlowController.IAP2_IPHONE_UUID)))
            },
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("11:22:33:44:55:66", DiPlayPreferences.phoneAddress(context))
        assertEquals("Test iPhone", DiPlayPreferences.phoneName(context))
        assertTrue(AirPlayPersistence.loadWirelessEnabled(context))
        assertEquals(
            CarPlayHostActivity::class.java.name,
            shadowOf(screen).nextStartedActivity?.component?.className,
        )
    }

    @Test fun homeChooseIphoneConnectsPairedDeviceViaSettleFreePath() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val paired = adapter.getRemoteDevice("AA:BB:CC:DD:EE:01")
        shadowOf(paired).apply {
            setName("Paired iPhone")
            setType(BluetoothDevice.DEVICE_TYPE_CLASSIC)
            setBondState(BluetoothDevice.BOND_BONDED)
        }
        shadowOf(adapter).setBondedDevices(setOf(paired))

        val controller = openPage("home")
        val screen = controller.get()

        texts(screen.window.decorView).filterIsInstance<Button>()
            .single { it.text.toString() == screen.getString(R.string.choose_iphone) }
            .performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        clickRowContaining(dialog, "Paired iPhone")

        assertEquals(0, shadowOf(paired).fetchUuidsWithSdpCount)
        assertEquals("AA:BB:CC:DD:EE:01", DiPlayPreferences.phoneAddress(context))
        assertEquals("Paired iPhone", DiPlayPreferences.phoneName(context))
        assertEquals(
            CarPlayHostActivity::class.java.name,
            shadowOf(screen).nextStartedActivity?.component?.className,
        )
    }

    @Test fun settingsChooseIphonePairsAndSavesWithoutStartingCarPlay() {
        val controller = openPage("settings")
        val screen = controller.get()
        ReflectionHelpers.setField(screen, "settingsCategory", SettingsCategory.CONNECTION)
        ReflectionHelpers.callInstanceMethod<Unit>(screen, "render")

        texts(screen.window.decorView).filterIsInstance<Button>()
            .single { it.text.toString() == screen.getString(R.string.choose_iphone) }
            .performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val nearby = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("22:33:44:55:66:77")
        shadowOf(nearby).apply {
            setName("Settings iPhone")
            setType(BluetoothDevice.DEVICE_TYPE_CLASSIC)
            setBondState(BluetoothDevice.BOND_NONE)
            setCreatedBond(true)
        }
        RuntimeEnvironment.getApplication().sendBroadcast(
            Intent(BluetoothDevice.ACTION_FOUND).apply {
                putExtra(BluetoothDevice.EXTRA_DEVICE, nearby)
                putExtra(BluetoothDevice.EXTRA_NAME, "Settings iPhone")
            },
        )
        shadowOf(Looper.getMainLooper()).idle()

        clickRowContaining(dialog, "Settings iPhone")

        assertEquals("22:33:44:55:66:77", DiPlayPreferences.phoneAddress(context))
        assertEquals("Settings iPhone", DiPlayPreferences.phoneName(context))
        assertNull(shadowOf(screen).nextStartedActivity)
        assertEquals(0, shadowOf(nearby).fetchUuidsWithSdpCount)
    }

    @Test fun returningFromBluetoothSettingsAutoOpensPickerOnceEnabled() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        shadowOf(adapter).setEnabled(false)

        val controller = openPage("home")
        val screen = controller.get()

        texts(screen.window.decorView).filterIsInstance<Button>()
            .single { it.text.toString() == screen.getString(R.string.choose_iphone) }
            .performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val turnOnDialog = ShadowAlertDialog.getLatestAlertDialog()
        turnOnDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        // User enabled Bluetooth in settings and resumed DiPlay.
        controller.pause().stop()
        shadowOf(adapter).setEnabled(true)
        controller.start().resume()
        shadowOf(Looper.getMainLooper()).idle()

        val pickerDialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(pickerDialog)
        assertTrue(pickerDialog.isShowing)
        assertTrue(
            texts(pickerDialog.window!!.decorView).any {
                it.text.toString() == screen.getString(R.string.choose_your_iphone)
            },
        )
        assertTrue(adapter.isDiscovering)

        // Idle past settle period to verify no leftover background crash.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
}
