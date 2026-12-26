// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.UUID
import javax.xml.parsers.DocumentBuilderFactory

class IphoneBluetoothFlowTest {
    @Test fun permissionsMatchAndroidVersions() {
        assertEquals(emptyList<String>(), IphoneBluetoothPermissions.requiredForConnect(Build.VERSION_CODES.N))
        assertEquals(emptyList<String>(), IphoneBluetoothPermissions.requiredForConnect(Build.VERSION_CODES.R))
        assertEquals(
            listOf(Manifest.permission.BLUETOOTH_CONNECT),
            IphoneBluetoothPermissions.requiredForConnect(Build.VERSION_CODES.S),
        )

        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            IphoneBluetoothPermissions.requiredForDiscoveryRequest(Build.VERSION_CODES.N),
        )
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            IphoneBluetoothPermissions.requiredForDiscoveryRequest(Build.VERSION_CODES.R),
        )
        assertEquals(
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN),
            IphoneBluetoothPermissions.requiredForDiscoveryRequest(Build.VERSION_CODES.S),
        )
        assertEquals(
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN),
            IphoneBluetoothPermissions.requiredForDiscoveryRequest(37),
        )

        assertTrue(IphoneBluetoothPermissions.hasConnectPermission(Build.VERSION_CODES.R) { false })
        assertFalse(IphoneBluetoothPermissions.hasConnectPermission(Build.VERSION_CODES.S) { false })
        assertTrue(
            IphoneBluetoothPermissions.hasConnectPermission(Build.VERSION_CODES.S) {
                it == Manifest.permission.BLUETOOTH_CONNECT
            },
        )

        // API 24-28 allow either coarse or fine location; API 29-30 require fine; API 31+ require CONNECT+SCAN.
        assertTrue(
            IphoneBluetoothPermissions.hasDiscoveryPermission(Build.VERSION_CODES.N) {
                it == Manifest.permission.ACCESS_COARSE_LOCATION
            },
        )
        assertTrue(
            IphoneBluetoothPermissions.hasDiscoveryPermission(Build.VERSION_CODES.P) {
                it == Manifest.permission.ACCESS_COARSE_LOCATION
            },
        )
        assertFalse(
            IphoneBluetoothPermissions.hasDiscoveryPermission(Build.VERSION_CODES.Q) {
                it == Manifest.permission.ACCESS_COARSE_LOCATION
            },
        )
        assertTrue(
            IphoneBluetoothPermissions.hasDiscoveryPermission(Build.VERSION_CODES.Q) {
                it == Manifest.permission.ACCESS_FINE_LOCATION
            },
        )
        assertTrue(
            IphoneBluetoothPermissions.hasDiscoveryPermission(Build.VERSION_CODES.R) {
                it == Manifest.permission.ACCESS_FINE_LOCATION
            },
        )
        assertFalse(
            IphoneBluetoothPermissions.hasDiscoveryPermission(Build.VERSION_CODES.S) {
                it == Manifest.permission.BLUETOOTH_CONNECT
            },
        )
        assertFalse(
            IphoneBluetoothPermissions.hasDiscoveryPermission(Build.VERSION_CODES.S) {
                it == Manifest.permission.BLUETOOTH_SCAN
            },
        )
        assertTrue(
            IphoneBluetoothPermissions.hasDiscoveryPermission(Build.VERSION_CODES.TIRAMISU) {
                it == Manifest.permission.BLUETOOTH_CONNECT || it == Manifest.permission.BLUETOOTH_SCAN
            },
        )
        assertTrue(
            IphoneBluetoothPermissions.hasDiscoveryPermission(37) {
                it == Manifest.permission.BLUETOOTH_CONNECT || it == Manifest.permission.BLUETOOTH_SCAN
            },
        )
    }

    @Test fun catalogFiltersDeduplicatesDisambiguatesAndRanks() {
        val catalog = IphoneDiscoveryCatalog()
        catalog.replacePaired(
            listOf(
                ObservedBluetoothDevice(
                    address = "aa:bb:cc:dd:ee:01",
                    name = "Car Headset",
                    majorDeviceClass = BluetoothClass.Device.Major.AUDIO_VIDEO,
                    deviceType = BluetoothDevice.DEVICE_TYPE_CLASSIC,
                ),
                ObservedBluetoothDevice(
                    address = "aa:bb:cc:dd:ee:02",
                    name = "Alice iPhone",
                    majorDeviceClass = BluetoothClass.Device.Major.PHONE,
                    deviceType = BluetoothDevice.DEVICE_TYPE_DUAL,
                ),
                ObservedBluetoothDevice(
                    address = "aa:bb:cc:dd:ee:03",
                    name = "Work Phone",
                    majorDeviceClass = BluetoothClass.Device.Major.PHONE,
                    deviceType = BluetoothDevice.DEVICE_TYPE_CLASSIC,
                ),
            ),
        )
        // Already paired (different case) -> deduplicated out of nearby.
        catalog.onDiscovered(
            ObservedBluetoothDevice(
                address = "AA:BB:CC:DD:EE:02",
                name = "Alice iPhone",
                majorDeviceClass = BluetoothClass.Device.Major.PHONE,
                deviceType = BluetoothDevice.DEVICE_TYPE_DUAL,
                rssi = -40,
            ),
        )
        // BLE-only -> excluded.
        catalog.onDiscovered(
            ObservedBluetoothDevice(
                address = "11:22:33:44:55:01",
                name = "BLE Beacon iPhone",
                majorDeviceClass = BluetoothClass.Device.Major.PHONE,
                deviceType = BluetoothDevice.DEVICE_TYPE_LE,
                rssi = -30,
            ),
        )
        // Unnamed at first -> cached silently, not visible yet.
        catalog.onDiscovered(
            ObservedBluetoothDevice(
                address = "11:22:33:44:55:02",
                name = null,
                majorDeviceClass = BluetoothClass.Device.Major.PHONE,
                deviceType = BluetoothDevice.DEVICE_TYPE_CLASSIC,
                rssi = -52,
            ),
        )
        // Same name as paired "Alice iPhone" -> case-insensitive duplicate gets MAC suffix.
        catalog.onDiscovered(
            ObservedBluetoothDevice(
                address = "11:22:33:44:55:03",
                name = "alice iphone",
                majorDeviceClass = BluetoothClass.Device.Major.PHONE,
                deviceType = BluetoothDevice.DEVICE_TYPE_UNKNOWN,
                rssi = -65,
            ),
        )
        // Non-iPhone classic speaker.
        catalog.onDiscovered(
            ObservedBluetoothDevice(
                address = "11:22:33:44:55:04",
                name = "JBL Speaker",
                majorDeviceClass = BluetoothClass.Device.Major.AUDIO_VIDEO,
                deviceType = BluetoothDevice.DEVICE_TYPE_CLASSIC,
                rssi = -25,
            ),
        )

        val beforeName = catalog.snapshot(selectedAddress = "AA:BB:CC:DD:EE:03", fallbackPairedName = "Paired device")
        assertEquals(listOf("AA:BB:CC:DD:EE:03", "AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:01"), beforeName.paired.map { it.address })
        assertEquals("Alice iPhone · EE:02", beforeName.paired[1].displayName)
        assertEquals(listOf("11:22:33:44:55:03", "11:22:33:44:55:04"), beforeName.nearby.map { it.address })
        assertEquals("alice iphone · 55:03", beforeName.nearby[0].displayName)

        // ACTION_NAME_CHANGED reveals the cached unnamed iPhone with stronger RSSI than 55:03.
        catalog.onDiscovered(
            ObservedBluetoothDevice(
                address = "11:22:33:44:55:02",
                name = "Bob iPhone",
                majorDeviceClass = BluetoothClass.Device.Major.MISC,
                deviceType = BluetoothDevice.DEVICE_TYPE_UNKNOWN,
            ),
        )
        // Nearby iPhone with null RSSI must sort after numeric RSSIs in the same class.
        catalog.onDiscovered(
            ObservedBluetoothDevice(
                address = "11:22:33:44:55:05",
                name = "Charlie iPhone",
                majorDeviceClass = BluetoothClass.Device.Major.PHONE,
                deviceType = BluetoothDevice.DEVICE_TYPE_CLASSIC,
                rssi = null,
            ),
        )
        val afterName = catalog.snapshot(selectedAddress = "AA:BB:CC:DD:EE:03", fallbackPairedName = "Paired device")
        assertEquals(
            listOf("11:22:33:44:55:02", "11:22:33:44:55:03", "11:22:33:44:55:05", "11:22:33:44:55:04"),
            afterName.nearby.map { it.address },
        )
        assertEquals(-52, afterName.nearby[0].rssi)
        assertEquals("Bob iPhone", afterName.nearby[0].displayName)
    }

    @Test fun startWithPermissionScansAndReadyEmitsImmediatelyForPairedDevice() {
        val backend = FakeBackend(
            bonded = listOf(ObservedBluetoothDevice("AA:BB:CC:DD:EE:10", "My iPhone")),
            bondStates = mutableMapOf("AA:BB:CC:DD:EE:10" to BluetoothDevice.BOND_BONDED),
        )
        val timer = FakeTimer()
        val states = mutableListOf<IphonePickerState>()
        val controller = IphoneBluetoothFlowController(
            backend = backend,
            selectedAddressProvider = { null },
            fallbackPairedName = "Paired device",
            hasDiscoveryPermission = { true },
            requestDiscoveryPermission = { error("Should not request permission") },
            connectAfterSelection = true,
            timer = timer,
            onStateChanged = { states += it },
            onBluetoothTurnedOff = {},
        )

        controller.start()
        assertEquals(1, backend.startDiscoveryCalls)
        val browsing = states.last() as IphonePickerState.Browsing
        assertTrue(browsing.scanning)
        assertFalse(browsing.scanBlockedByPermission)
        assertEquals(1, browsing.paired.size)

        controller.selectDevice("AA:BB:CC:DD:EE:10")
        assertEquals(1, backend.cancelDiscoveryCalls)
        assertEquals(0, backend.createBondCalls)
        assertEquals(
            IphonePickerState.ReadyToConnect("AA:BB:CC:DD:EE:10", "My iPhone", freshlyPaired = false),
            states.last(),
        )
        assertTrue(backend.unregistered)
    }

    @Test fun duplicateNamedDeviceSavesCleanBaseNameWithoutDisambiguationSuffix() {
        val backend = FakeBackend(
            bonded = listOf(
                ObservedBluetoothDevice("AA:BB:CC:DD:EE:10", "iPhone"),
                ObservedBluetoothDevice("AA:BB:CC:DD:EE:20", "iPhone"),
            ),
            bondStates = mutableMapOf("AA:BB:CC:DD:EE:10" to BluetoothDevice.BOND_BONDED),
        )
        val states = mutableListOf<IphonePickerState>()
        val controller = IphoneBluetoothFlowController(
            backend = backend,
            selectedAddressProvider = { null },
            fallbackPairedName = "Paired device",
            hasDiscoveryPermission = { true },
            requestDiscoveryPermission = {},
            connectAfterSelection = false,
            timer = FakeTimer(),
            onStateChanged = { states += it },
            onBluetoothTurnedOff = {},
        )

        controller.start()
        val browsing = states.last() as IphonePickerState.Browsing
        assertEquals("iPhone · EE:10", browsing.paired[0].displayName)

        controller.selectDevice("AA:BB:CC:DD:EE:10")
        assertEquals(
            IphonePickerState.ReadyToConnect("AA:BB:CC:DD:EE:10", "iPhone", freshlyPaired = false),
            states.last(),
        )
    }

    @Test fun permissionBlockedBrowsingStartsScanOnceGranted() {
        var granted = false
        var permissionRequests = 0
        val backend = FakeBackend(
            bonded = listOf(ObservedBluetoothDevice("AA:BB:CC:DD:EE:10", "Paired iPhone")),
        )
        val states = mutableListOf<IphonePickerState>()
        val controller = IphoneBluetoothFlowController(
            backend = backend,
            selectedAddressProvider = { null },
            fallbackPairedName = "Paired device",
            hasDiscoveryPermission = { granted },
            requestDiscoveryPermission = { permissionRequests++ },
            connectAfterSelection = true,
            timer = FakeTimer(),
            onStateChanged = { states += it },
            onBluetoothTurnedOff = {},
        )

        controller.start()
        assertEquals(1, permissionRequests)
        assertEquals(0, backend.startDiscoveryCalls)
        val blocked = states.last() as IphonePickerState.Browsing
        assertFalse(blocked.scanning)
        assertTrue(blocked.scanBlockedByPermission)
        assertEquals(1, blocked.paired.size)

        granted = true
        controller.onScanPermissionResult(true)
        assertEquals(1, backend.startDiscoveryCalls)
        val scanning = states.last() as IphonePickerState.Browsing
        assertTrue(scanning.scanning)
        assertFalse(scanning.scanBlockedByPermission)
    }

    @Test fun unpairedDeviceFlowWithUuidCompletesImmediatelyWithoutWaitingForSettleTimer() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val states = mutableListOf<IphonePickerState>()
        val controller = IphoneBluetoothFlowController(
            backend = backend,
            selectedAddressProvider = { null },
            fallbackPairedName = "Paired device",
            hasDiscoveryPermission = { true },
            requestDiscoveryPermission = {},
            connectAfterSelection = true,
            timer = timer,
            onStateChanged = { states += it },
            onBluetoothTurnedOff = {},
        )

        controller.start()
        val phone = ObservedBluetoothDevice("11:22:33:44:55:66", "Driver iPhone", BluetoothClass.Device.Major.PHONE)
        backend.listener!!.onDeviceDiscovered(phone)

        controller.selectDevice(phone.address)
        assertEquals(1, backend.cancelDiscoveryCalls)
        assertEquals(1, backend.createBondCalls)
        assertTrue(states.last() is IphonePickerState.Pairing)
        assertEquals(1, timer.pendingCount)

        backend.bondStates[phone.address] = BluetoothDevice.BOND_BONDED
        backend.bonded = listOf(phone)
        backend.listener!!.onBondStateChanged(phone.address, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING)

        assertTrue(states.last() is IphonePickerState.PreparingConnection)
        assertEquals(1, backend.fetchUuidsCalls)
        assertEquals(1, timer.pendingCount)

        backend.listener!!.onUuidsDiscovered(phone.address, listOf(IphoneBluetoothFlowController.IAP2_IPHONE_UUID))
        assertEquals(
            IphonePickerState.ReadyToConnect("11:22:33:44:55:66", "Driver iPhone", freshlyPaired = true),
            states.last(),
        )
        assertEquals(0, timer.pendingCount)
    }

    @Test fun unpairedDeviceFallsBackToSettleTimerWhenUuidsDoNotArrive() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val states = mutableListOf<IphonePickerState>()
        val controller = IphoneBluetoothFlowController(
            backend = backend,
            selectedAddressProvider = { null },
            fallbackPairedName = "Paired device",
            hasDiscoveryPermission = { true },
            requestDiscoveryPermission = {},
            connectAfterSelection = true,
            timer = timer,
            onStateChanged = { states += it },
            onBluetoothTurnedOff = {},
        )

        controller.start()
        val phone = ObservedBluetoothDevice("11:22:33:44:55:66", "Driver iPhone")
        backend.listener!!.onDeviceDiscovered(phone)
        controller.selectDevice(phone.address)

        backend.bondStates[phone.address] = BluetoothDevice.BOND_BONDED
        backend.bonded = listOf(phone)
        backend.listener!!.onBondStateChanged(phone.address, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING)
        assertTrue(states.last() is IphonePickerState.PreparingConnection)

        // Empty UUID broadcast does not jump early; settle timer completes it.
        backend.listener!!.onUuidsDiscovered(phone.address, emptyList())
        assertTrue(states.last() is IphonePickerState.PreparingConnection)

        timer.advance(IphoneBluetoothFlowController.POST_BOND_SETTLE_MILLIS)
        assertEquals(
            IphonePickerState.ReadyToConnect("11:22:33:44:55:66", "Driver iPhone", freshlyPaired = true),
            states.last(),
        )
    }

    @Test fun settingsOnlyModeEmitsReadyImmediatelyAfterBondWithoutSdp() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val states = mutableListOf<IphonePickerState>()
        val controller = IphoneBluetoothFlowController(
            backend = backend,
            selectedAddressProvider = { null },
            fallbackPairedName = "Paired device",
            hasDiscoveryPermission = { true },
            requestDiscoveryPermission = {},
            connectAfterSelection = false,
            timer = timer,
            onStateChanged = { states += it },
            onBluetoothTurnedOff = {},
        )

        controller.start()
        val phone = ObservedBluetoothDevice("11:22:33:44:55:66", "Driver iPhone")
        backend.listener!!.onDeviceDiscovered(phone)
        controller.selectDevice(phone.address)
        backend.bondStates[phone.address] = BluetoothDevice.BOND_BONDED
        backend.bonded = listOf(phone)
        backend.listener!!.onBondStateChanged(phone.address, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING)

        assertEquals(0, backend.fetchUuidsCalls)
        assertEquals(
            IphonePickerState.ReadyToConnect("11:22:33:44:55:66", "Driver iPhone", freshlyPaired = true),
            states.last(),
        )
    }

    @Test fun pairingFailureTimeoutAndBtOffStates() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val states = mutableListOf<IphonePickerState>()
        val controller = IphoneBluetoothFlowController(
            backend = backend,
            selectedAddressProvider = { null },
            fallbackPairedName = "Paired device",
            hasDiscoveryPermission = { true },
            requestDiscoveryPermission = {},
            connectAfterSelection = true,
            timer = timer,
            onStateChanged = { states += it },
            onBluetoothTurnedOff = {},
        )

        controller.start()
        val phone = ObservedBluetoothDevice("11:22:33:44:55:66", "Driver iPhone")
        backend.listener!!.onDeviceDiscovered(phone)

        // 1. createBond returns false.
        backend.createBondResult = false
        controller.selectDevice(phone.address)
        assertEquals(
            PairingFailureReason.CREATE_BOND_REJECTED,
            (states.last() as IphonePickerState.PairingFailed).reason,
        )

        // 2. Retry and get BOND_NONE from peer/user cancellation.
        backend.createBondResult = true
        controller.selectDevice(phone.address)
        assertTrue(states.last() is IphonePickerState.Pairing)
        backend.listener!!.onBondStateChanged(phone.address, BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING)
        assertEquals(
            PairingFailureReason.BOND_CANCELLED_OR_FAILED,
            (states.last() as IphonePickerState.PairingFailed).reason,
        )

        // 3. Retry and hit 45s timeout.
        controller.selectDevice(phone.address)
        timer.advance(IphoneBluetoothFlowController.PAIRING_TIMEOUT_MILLIS)
        assertEquals(
            PairingFailureReason.TIMEOUT,
            (states.last() as IphonePickerState.PairingFailed).reason,
        )

        // 4. Retry and turn Bluetooth off while pairing.
        controller.selectDevice(phone.address)
        backend.listener!!.onAdapterStateChanged(BluetoothAdapter.STATE_OFF)
        assertEquals(
            PairingFailureReason.BLUETOOTH_TURNED_OFF,
            (states.last() as IphonePickerState.PairingFailed).reason,
        )
    }

    @Test fun hostStopPreservesPairingAndHostResumeCatchesCompletedBond() {
        val backend = FakeBackend()
        val timer = FakeTimer()
        val states = mutableListOf<IphonePickerState>()
        val controller = IphoneBluetoothFlowController(
            backend = backend,
            selectedAddressProvider = { null },
            fallbackPairedName = "Paired device",
            hasDiscoveryPermission = { true },
            requestDiscoveryPermission = {},
            connectAfterSelection = true,
            timer = timer,
            onStateChanged = { states += it },
            onBluetoothTurnedOff = {},
        )

        controller.start()
        val phone = ObservedBluetoothDevice("11:22:33:44:55:66", "Driver iPhone")
        backend.listener!!.onDeviceDiscovered(phone)

        // Stop while browsing cancels discovery.
        controller.onHostStop()
        assertEquals(1, backend.cancelDiscoveryCalls)

        // Resume, select device to start pairing, then stop (simulating system pairing activity).
        controller.rescan()
        controller.selectDevice(phone.address)
        assertTrue(states.last() is IphonePickerState.Pairing)
        val cancelsBeforeStop = backend.cancelDiscoveryCalls
        controller.onHostStop()
        assertEquals(cancelsBeforeStop, backend.cancelDiscoveryCalls)
        assertTrue(states.last() is IphonePickerState.Pairing)

        // Bond completed while activity was stopped without broadcast reaching receiver.
        backend.bondStates[phone.address] = BluetoothDevice.BOND_BONDED
        backend.bonded = listOf(phone)
        controller.onHostResume()
        assertTrue(states.last() is IphonePickerState.PreparingConnection)
        backend.listener!!.onUuidsDiscovered(phone.address, listOf(UUID.randomUUID()))
        assertTrue(states.last() is IphonePickerState.ReadyToConnect)
    }

    @Test fun browsingBtOffTriggersCallbackAndCloseIsIdempotent() {
        val backend = FakeBackend()
        var btOffCallbacks = 0
        val controller = IphoneBluetoothFlowController(
            backend = backend,
            selectedAddressProvider = { null },
            fallbackPairedName = "Paired device",
            hasDiscoveryPermission = { true },
            requestDiscoveryPermission = {},
            connectAfterSelection = true,
            timer = FakeTimer(),
            onStateChanged = {},
            onBluetoothTurnedOff = { btOffCallbacks++ },
        )

        controller.start()
        backend.listener!!.onAdapterStateChanged(BluetoothAdapter.STATE_OFF)
        assertEquals(1, btOffCallbacks)

        controller.close()
        controller.close()
        assertTrue(backend.unregistered)
    }

    @Test fun commonManifestDeclaresBluetoothScanNeverForLocation() {
        val document = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val permissions = document.getElementsByTagName("uses-permission")
        val declared = (0 until permissions.length)
            .map { permissions.item(it) as Element }
            .associateBy { it.getAttributeNS(ANDROID_NS, "name") }
        val scan = declared.getValue(Manifest.permission.BLUETOOTH_SCAN)
        assertEquals("neverForLocation", scan.getAttributeNS(ANDROID_NS, "usesPermissionFlags"))
    }

    private class FakeBackend(
        var bonded: List<ObservedBluetoothDevice> = emptyList(),
        val bondStates: MutableMap<String, Int> = mutableMapOf(),
    ) : BluetoothDiscoveryBackend {
        override var isEnabled: Boolean = true
        override var isDiscovering: Boolean = false
        var startDiscoveryCalls = 0
        var cancelDiscoveryCalls = 0
        var createBondCalls = 0
        var fetchUuidsCalls = 0
        var createBondResult = true
        var unregistered = false
        var listener: BluetoothDiscoveryListener? = null

        override fun bondedDevices(): List<ObservedBluetoothDevice> = bonded

        override fun startDiscovery(): Boolean {
            startDiscoveryCalls++
            isDiscovering = true
            return true
        }

        override fun cancelDiscovery() {
            cancelDiscoveryCalls++
            isDiscovering = false
        }

        override fun bondState(address: String): Int =
            bondStates[IphoneDiscoveryCatalog.normalizeAddress(address)] ?: BluetoothDevice.BOND_NONE

        override fun createBond(address: String): Boolean {
            createBondCalls++
            return createBondResult
        }

        override fun fetchUuidsWithSdp(address: String): Boolean {
            fetchUuidsCalls++
            return true
        }

        override fun registerEvents(listener: BluetoothDiscoveryListener) {
            this.listener = listener
            unregistered = false
        }

        override fun unregisterEvents() {
            listener = null
            unregistered = true
        }
    }

    private class FakeTimer : FlowTimer {
        private data class Scheduled(val runAt: Long, val action: () -> Unit, var cancelled: Boolean = false)
        private var now = 0L
        private val items = mutableListOf<Scheduled>()

        val pendingCount: Int get() = items.count { !it.cancelled }

        override fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit {
            val item = Scheduled(now + delayMillis, action)
            items += item
            return { item.cancelled = true }
        }

        fun advance(millis: Long) {
            now += millis
            while (true) {
                val next = items.filter { !it.cancelled && it.runAt <= now }.minByOrNull { it.runAt } ?: break
                next.cancelled = true
                next.action()
            }
        }
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }
}
