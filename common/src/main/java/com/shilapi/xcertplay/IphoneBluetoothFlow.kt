// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import java.util.Locale
import java.util.UUID

/** Runtime permission rules for discovering, bonding, and connecting to an iPhone over Bluetooth. */
@SuppressLint("InlinedApi")
internal object IphoneBluetoothPermissions {
    fun requiredForConnect(sdkInt: Int): List<String> =
        if (sdkInt >= Build.VERSION_CODES.S) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()

    fun requiredForDiscoveryRequest(sdkInt: Int): List<String> =
        if (sdkInt >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun hasConnectPermission(sdkInt: Int, isGranted: (String) -> Boolean): Boolean =
        sdkInt < Build.VERSION_CODES.S || isGranted(Manifest.permission.BLUETOOTH_CONNECT)

    fun hasDiscoveryPermission(sdkInt: Int, isGranted: (String) -> Boolean): Boolean = when {
        sdkInt >= Build.VERSION_CODES.S ->
            isGranted(Manifest.permission.BLUETOOTH_CONNECT) && isGranted(Manifest.permission.BLUETOOTH_SCAN)
        sdkInt >= Build.VERSION_CODES.Q -> isGranted(Manifest.permission.ACCESS_FINE_LOCATION)
        else -> isGranted(Manifest.permission.ACCESS_FINE_LOCATION) ||
            isGranted(Manifest.permission.ACCESS_COARSE_LOCATION)
    }

    fun permissionChecker(context: Context): (String) -> Boolean = { permission ->
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }
}

/** Raw Bluetooth device metadata collected from the adapter's bonded list or discovery broadcasts. */
internal data class ObservedBluetoothDevice(
    val address: String,
    val name: String?,
    val majorDeviceClass: Int = BluetoothClass.Device.Major.MISC,
    val deviceType: Int = BluetoothDevice.DEVICE_TYPE_UNKNOWN,
    val rssi: Int? = null,
)

/** A normalized, ranked device item ready for display in the iPhone picker dialog. */
internal data class BluetoothDeviceCandidate(
    val address: String,
    val rawName: String?,
    val paired: Boolean,
    val majorDeviceClass: Int,
    val deviceType: Int,
    val rssi: Int?,
    val isSelected: Boolean,
    val displayName: String,
) {
    val isLikelyIphone: Boolean
        get() = rawName?.contains("iPhone", ignoreCase = true) == true

    val isPhoneClass: Boolean
        get() = majorDeviceClass == BluetoothClass.Device.Major.PHONE
}

internal data class IphoneCatalogSnapshot(
    val paired: List<BluetoothDeviceCandidate>,
    val nearby: List<BluetoothDeviceCandidate>,
)

/** Deduplicates, filters, disambiguates, and ranks paired and discovered Bluetooth devices. */
internal class IphoneDiscoveryCatalog {
    private val pairedByAddress = LinkedHashMap<String, ObservedBluetoothDevice>()
    private val discoveredByAddress = LinkedHashMap<String, ObservedBluetoothDevice>()

    fun replacePaired(devices: Collection<ObservedBluetoothDevice>) {
        pairedByAddress.clear()
        for (device in devices) {
            val address = normalizeAddress(device.address)
            if (address.isEmpty()) continue
            pairedByAddress[address] = device.copy(address = address)
        }
    }

    fun onDiscovered(device: ObservedBluetoothDevice) {
        val address = normalizeAddress(device.address)
        if (address.isEmpty()) return
        val previous = discoveredByAddress[address]
        val mergedName = device.name?.trim()?.takeIf { it.isNotEmpty() } ?: previous?.name
        val mergedClass = if (device.majorDeviceClass != BluetoothClass.Device.Major.MISC &&
            device.majorDeviceClass != BluetoothClass.Device.Major.UNCATEGORIZED
        ) {
            device.majorDeviceClass
        } else {
            previous?.majorDeviceClass ?: device.majorDeviceClass
        }
        val mergedType = if (device.deviceType != BluetoothDevice.DEVICE_TYPE_UNKNOWN) {
            device.deviceType
        } else {
            previous?.deviceType ?: device.deviceType
        }
        discoveredByAddress[address] = ObservedBluetoothDevice(
            address = address,
            name = mergedName,
            majorDeviceClass = mergedClass,
            deviceType = mergedType,
            rssi = device.rssi ?: previous?.rssi,
        )
    }

    fun find(address: String, selectedAddress: String?, fallbackPairedName: String): BluetoothDeviceCandidate? {
        val normalized = normalizeAddress(address)
        val normalizedSelected = selectedAddress?.let(::normalizeAddress)?.takeIf { it.isNotEmpty() }
        val snapshot = snapshot(selectedAddress, fallbackPairedName)
        return snapshot.paired.firstOrNull { it.address == normalized }
            ?: snapshot.nearby.firstOrNull { it.address == normalized }
            ?: pairedByAddress[normalized]?.let {
                candidate(it, paired = true, selectedAddress = normalizedSelected, displayName = baseName(it, fallbackPairedName))
            }
            ?: discoveredByAddress[normalized]?.let {
                candidate(it, paired = false, selectedAddress = normalizedSelected, displayName = baseName(it, fallbackPairedName))
            }
    }

    fun snapshot(selectedAddress: String?, fallbackPairedName: String): IphoneCatalogSnapshot {
        val normalizedSelected = selectedAddress?.let(::normalizeAddress)?.takeIf { it.isNotEmpty() }
        val pairedList = pairedByAddress.values.toList()
        val nearbyList = discoveredByAddress.values.filter { device ->
            device.address !in pairedByAddress &&
                device.deviceType != BluetoothDevice.DEVICE_TYPE_LE &&
                !device.name.isNullOrBlank()
        }

        val nameCounts = HashMap<String, Int>()
        for (device in pairedList) {
            val key = baseName(device, fallbackPairedName).lowercase(Locale.ROOT)
            nameCounts[key] = (nameCounts[key] ?: 0) + 1
        }
        for (device in nearbyList) {
            val key = baseName(device, fallbackPairedName).lowercase(Locale.ROOT)
            nameCounts[key] = (nameCounts[key] ?: 0) + 1
        }

        fun resolveDisplayName(device: ObservedBluetoothDevice): String {
            val base = baseName(device, fallbackPairedName)
            val duplicates = nameCounts[base.lowercase(Locale.ROOT)] ?: 0
            return if (duplicates > 1) "$base · ${device.address.takeLast(5)}" else base
        }

        val pairedCandidates = pairedList
            .map { candidate(it, paired = true, selectedAddress = normalizedSelected, displayName = resolveDisplayName(it)) }
            .sortedWith(PAIRED_ORDER)

        val nearbyCandidates = nearbyList
            .map { candidate(it, paired = false, selectedAddress = normalizedSelected, displayName = resolveDisplayName(it)) }
            .sortedWith(NEARBY_ORDER)

        return IphoneCatalogSnapshot(paired = pairedCandidates, nearby = nearbyCandidates)
    }

    private fun baseName(device: ObservedBluetoothDevice, fallbackPairedName: String): String =
        device.name?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackPairedName

    private fun candidate(
        device: ObservedBluetoothDevice,
        paired: Boolean,
        selectedAddress: String?,
        displayName: String,
    ) = BluetoothDeviceCandidate(
        address = device.address,
        rawName = device.name,
        paired = paired,
        majorDeviceClass = device.majorDeviceClass,
        deviceType = device.deviceType,
        rssi = device.rssi,
        isSelected = paired && selectedAddress != null && device.address == selectedAddress,
        displayName = displayName,
    )

    companion object {
        fun normalizeAddress(address: String): String = address.trim().uppercase(Locale.ROOT)

        private val PAIRED_ORDER = Comparator<BluetoothDeviceCandidate> { a, b ->
            compareValuesBy(
                a, b,
                { !it.isSelected },
                { !it.isLikelyIphone },
                { !it.isPhoneClass },
                { it.displayName.lowercase(Locale.ROOT) },
                { it.address },
            )
        }

        private val NEARBY_ORDER = Comparator<BluetoothDeviceCandidate> { a, b ->
            compareValuesBy(
                a, b,
                { !it.isLikelyIphone },
                { !it.isPhoneClass },
                { it.rssi == null },
                { -(it.rssi ?: 0) },
                { it.displayName.lowercase(Locale.ROOT) },
                { it.address },
            )
        }
    }
}

internal enum class PairingFailureReason {
    CREATE_BOND_REJECTED,
    BOND_CANCELLED_OR_FAILED,
    TIMEOUT,
    BLUETOOTH_TURNED_OFF,
}

internal sealed interface IphonePickerState {
    data class Browsing(
        val scanning: Boolean,
        val scanBlockedByPermission: Boolean,
        val scanStartFailed: Boolean,
        val paired: List<BluetoothDeviceCandidate>,
        val nearby: List<BluetoothDeviceCandidate>,
    ) : IphonePickerState

    data class Pairing(val device: BluetoothDeviceCandidate) : IphonePickerState

    data class PreparingConnection(val device: BluetoothDeviceCandidate) : IphonePickerState

    data class PairingFailed(
        val device: BluetoothDeviceCandidate,
        val reason: PairingFailureReason,
    ) : IphonePickerState

    data class ReadyToConnect(
        val address: String,
        val displayName: String,
        val freshlyPaired: Boolean,
    ) : IphonePickerState
}

internal interface BluetoothDiscoveryListener {
    fun onDeviceDiscovered(device: ObservedBluetoothDevice)
    fun onDeviceNameChanged(device: ObservedBluetoothDevice)
    fun onDiscoveryStarted()
    fun onDiscoveryFinished()
    fun onBondStateChanged(address: String, bondState: Int, previousBondState: Int)
    fun onUuidsDiscovered(address: String, uuids: List<UUID>)
    fun onAdapterStateChanged(state: Int)
}

/** Platform seam wrapping Bluetooth discovery, bonding, SDP, and broadcasts for testability. */
internal interface BluetoothDiscoveryBackend {
    val isEnabled: Boolean
    val isDiscovering: Boolean
    fun bondedDevices(): List<ObservedBluetoothDevice>
    fun startDiscovery(): Boolean
    fun cancelDiscovery()
    fun bondState(address: String): Int
    fun createBond(address: String): Boolean
    fun fetchUuidsWithSdp(address: String): Boolean
    fun registerEvents(listener: BluetoothDiscoveryListener)
    fun unregisterEvents()
}

internal interface FlowTimer {
    fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit
}

internal class HandlerFlowTimer(private val handler: Handler) : FlowTimer {
    override fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit {
        var cancelled = false
        val runnable = Runnable {
            if (!cancelled) action()
        }
        handler.postDelayed(runnable, delayMillis)
        return {
            cancelled = true
            handler.removeCallbacks(runnable)
        }
    }
}

/**
 * Coordinates the "Choose iPhone" picker lifecycle:
 * loads paired devices, runs classic Bluetooth discovery, pairs an unpaired iPhone in-app,
 * runs brief post-bond SDP settling when connecting immediately, and emits [IphonePickerState].
 */
internal class IphoneBluetoothFlowController(
    private val backend: BluetoothDiscoveryBackend,
    private val selectedAddressProvider: () -> String?,
    private val fallbackPairedName: String,
    private val hasDiscoveryPermission: () -> Boolean,
    private val requestDiscoveryPermission: () -> Unit,
    private val connectAfterSelection: Boolean,
    private val timer: FlowTimer,
    private val onStateChanged: (IphonePickerState) -> Unit,
    private val onBluetoothTurnedOff: () -> Unit,
    private val autoRequestDiscoveryPermission: Boolean = true,
) {
    private val catalog = IphoneDiscoveryCatalog()
    private var closed = false
    private var started = false
    private var permissionRequestedOnce = false
    private var scanning = false
    private var scanBlockedByPermission = false
    private var scanStartFailed = false
    private var pairingTarget: BluetoothDeviceCandidate? = null
    private var preparingTarget: BluetoothDeviceCandidate? = null
    private var failedTarget: Pair<BluetoothDeviceCandidate, PairingFailureReason>? = null
    private var readyEmitted = false
    private var cancelPairingTimer: (() -> Unit)? = null
    private var cancelSettleTimer: (() -> Unit)? = null

    private val listener = object : BluetoothDiscoveryListener {
        override fun onDeviceDiscovered(device: ObservedBluetoothDevice) {
            if (closed || readyEmitted) return
            catalog.onDiscovered(device)
            if (isBrowsing()) emitState()
        }

        override fun onDeviceNameChanged(device: ObservedBluetoothDevice) {
            if (closed || readyEmitted) return
            catalog.onDiscovered(device)
            if (isBrowsing()) emitState()
        }

        override fun onDiscoveryStarted() {
            if (closed || readyEmitted) return
            scanning = true
            scanStartFailed = false
            if (isBrowsing()) emitState()
        }

        override fun onDiscoveryFinished() {
            if (closed || readyEmitted) return
            scanning = false
            if (isBrowsing()) emitState()
        }

        override fun onBondStateChanged(address: String, bondState: Int, previousBondState: Int) {
            if (closed || readyEmitted) return
            val normalized = IphoneDiscoveryCatalog.normalizeAddress(address)
            reloadPairedDevices()
            val target = pairingTarget
            if (target == null) {
                if (isBrowsing()) emitState()
                return
            }
            if (!target.address.equals(normalized, ignoreCase = true)) return
            when (bondState) {
                BluetoothDevice.BOND_BONDED -> onBondCompleted(target)
                BluetoothDevice.BOND_NONE -> {
                    cancelPairingTimer?.invoke()
                    cancelPairingTimer = null
                    pairingTarget = null
                    failedTarget = target to PairingFailureReason.BOND_CANCELLED_OR_FAILED
                    emitState()
                }
            }
        }

        override fun onUuidsDiscovered(address: String, uuids: List<UUID>) {
            if (closed || readyEmitted) return
            val target = preparingTarget ?: return
            if (!target.address.equals(IphoneDiscoveryCatalog.normalizeAddress(address), ignoreCase = true)) return
            if (uuids.isNotEmpty()) {
                finishPreparing(target)
            }
        }

        override fun onAdapterStateChanged(state: Int) {
            if (closed || readyEmitted) return
            if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                backend.cancelDiscovery()
                scanning = false
                clearTimers()
                val activeTarget = pairingTarget ?: preparingTarget
                if (activeTarget != null) {
                    pairingTarget = null
                    preparingTarget = null
                    failedTarget = activeTarget to PairingFailureReason.BLUETOOTH_TURNED_OFF
                    emitState()
                } else {
                    onBluetoothTurnedOff()
                }
            }
        }
    }

    fun start() {
        if (closed || started) return
        started = true
        backend.registerEvents(listener)
        reloadPairedDevices()
        if (!backend.isEnabled) {
            onBluetoothTurnedOff()
            return
        }
        if (hasDiscoveryPermission()) {
            beginDiscovery()
        } else {
            scanning = false
            scanBlockedByPermission = true
            scanStartFailed = false
            emitState()
            if (autoRequestDiscoveryPermission && !permissionRequestedOnce) {
                permissionRequestedOnce = true
                requestDiscoveryPermission()
            }
        }
    }

    fun onScanPermissionResult(granted: Boolean) {
        if (closed || readyEmitted) return
        if (granted) {
            scanBlockedByPermission = false
            if (isBrowsing()) {
                beginDiscovery()
            }
        } else {
            scanning = false
            scanBlockedByPermission = true
            emitState()
        }
    }

    fun rescan() {
        if (closed || readyEmitted) return
        clearTimers()
        pairingTarget = null
        preparingTarget = null
        failedTarget = null
        reloadPairedDevices()
        if (!backend.isEnabled) {
            onBluetoothTurnedOff()
            return
        }
        if (!hasDiscoveryPermission()) {
            scanning = false
            scanBlockedByPermission = true
            scanStartFailed = false
            emitState()
            permissionRequestedOnce = true
            requestDiscoveryPermission()
            return
        }
        beginDiscovery()
    }

    fun requestPermissionFromBanner() {
        if (closed || readyEmitted) return
        permissionRequestedOnce = true
        requestDiscoveryPermission()
    }

    fun selectDevice(address: String) {
        if (closed || readyEmitted) return
        if (pairingTarget != null || preparingTarget != null) return
        val candidate = catalog.find(address, selectedAddressProvider(), fallbackPairedName) ?: return
        failedTarget = null
        backend.cancelDiscovery()
        scanning = false
        if (!backend.isEnabled) {
            failedTarget = candidate to PairingFailureReason.BLUETOOTH_TURNED_OFF
            emitState()
            return
        }

        when (backend.bondState(candidate.address)) {
            BluetoothDevice.BOND_BONDED -> {
                emitReady(candidate.address, savedName(candidate), freshlyPaired = false)
            }
            BluetoothDevice.BOND_BONDING -> {
                pairingTarget = candidate
                schedulePairingTimeout(candidate)
                emitState()
            }
            else -> {
                pairingTarget = candidate
                emitState()
                val bondStarted = backend.createBond(candidate.address)
                if (closed || readyEmitted || pairingTarget?.address != candidate.address) return
                val afterBond = backend.bondState(candidate.address)
                when {
                    afterBond == BluetoothDevice.BOND_BONDED -> onBondCompleted(candidate)
                    !bondStarted && afterBond == BluetoothDevice.BOND_NONE -> {
                        pairingTarget = null
                        failedTarget = candidate to PairingFailureReason.CREATE_BOND_REJECTED
                        emitState()
                    }
                    else -> schedulePairingTimeout(candidate)
                }
            }
        }
    }

    fun returnToBrowsing() {
        if (closed || readyEmitted) return
        clearTimers()
        pairingTarget = null
        preparingTarget = null
        failedTarget = null
        reloadPairedDevices()
        if (!backend.isEnabled) {
            onBluetoothTurnedOff()
            return
        }
        if (hasDiscoveryPermission()) {
            beginDiscovery()
        } else {
            scanning = false
            scanBlockedByPermission = true
            emitState()
        }
    }

    fun onHostStop() {
        if (closed || readyEmitted) return
        if (pairingTarget == null && preparingTarget == null) {
            backend.cancelDiscovery()
            if (scanning) {
                scanning = false
                emitState()
            }
        }
    }

    fun onHostResume() {
        if (closed || readyEmitted) return
        reloadPairedDevices()
        val target = pairingTarget
        if (target != null) {
            if (backend.bondState(target.address) == BluetoothDevice.BOND_BONDED) {
                onBondCompleted(target)
            }
            return
        }
        if (preparingTarget == null && failedTarget == null) {
            if (!backend.isEnabled) {
                onBluetoothTurnedOff()
                return
            }
            emitState()
        }
    }

    fun close() {
        if (closed) return
        closed = true
        clearTimers()
        if (scanning) {
            scanning = false
            backend.cancelDiscovery()
        }
        backend.unregisterEvents()
    }

    private fun isBrowsing(): Boolean =
        pairingTarget == null && preparingTarget == null && failedTarget == null

    private fun reloadPairedDevices() {
        catalog.replacePaired(backend.bondedDevices())
    }

    private fun beginDiscovery() {
        if (!backend.isEnabled) {
            onBluetoothTurnedOff()
            return
        }
        if (backend.isDiscovering) {
            backend.cancelDiscovery()
        }
        val startedOk = backend.startDiscovery()
        scanning = startedOk
        scanBlockedByPermission = false
        scanStartFailed = !startedOk
        emitState()
    }

    private fun schedulePairingTimeout(candidate: BluetoothDeviceCandidate) {
        cancelPairingTimer?.invoke()
        val targetAddress = candidate.address
        cancelPairingTimer = timer.schedule(PAIRING_TIMEOUT_MILLIS) {
            if (closed || readyEmitted || pairingTarget?.address != targetAddress) return@schedule
            if (backend.bondState(targetAddress) == BluetoothDevice.BOND_BONDED) {
                onBondCompleted(candidate)
                return@schedule
            }
            pairingTarget = null
            failedTarget = candidate to PairingFailureReason.TIMEOUT
            emitState()
        }
    }

    private fun onBondCompleted(candidate: BluetoothDeviceCandidate) {
        cancelPairingTimer?.invoke()
        cancelPairingTimer = null
        pairingTarget = null
        reloadPairedDevices()
        val refreshed = catalog.find(candidate.address, selectedAddressProvider(), fallbackPairedName)
            ?: candidate.copy(paired = true)
        if (!connectAfterSelection) {
            emitReady(refreshed.address, savedName(refreshed), freshlyPaired = true)
            return
        }
        preparingTarget = refreshed
        emitState()
        val targetAddress = refreshed.address
        cancelSettleTimer?.invoke()
        cancelSettleTimer = timer.schedule(POST_BOND_SETTLE_MILLIS) {
            if (closed || readyEmitted || preparingTarget?.address != targetAddress) return@schedule
            finishPreparing(refreshed)
        }
        backend.fetchUuidsWithSdp(targetAddress)
    }

    private fun finishPreparing(candidate: BluetoothDeviceCandidate) {
        cancelSettleTimer?.invoke()
        cancelSettleTimer = null
        preparingTarget = null
        emitReady(candidate.address, savedName(candidate), freshlyPaired = true)
    }

    private fun savedName(candidate: BluetoothDeviceCandidate): String =
        candidate.rawName?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackPairedName

    private fun emitReady(address: String, displayName: String, freshlyPaired: Boolean) {
        if (closed || readyEmitted) return
        readyEmitted = true
        clearTimers()
        if (scanning) {
            scanning = false
            backend.cancelDiscovery()
        }
        backend.unregisterEvents()
        onStateChanged(IphonePickerState.ReadyToConnect(address, displayName, freshlyPaired))
    }

    private fun emitState() {
        if (closed || readyEmitted) return
        val state = when {
            preparingTarget != null -> IphonePickerState.PreparingConnection(preparingTarget!!)
            pairingTarget != null -> IphonePickerState.Pairing(pairingTarget!!)
            failedTarget != null -> {
                val (device, reason) = failedTarget!!
                IphonePickerState.PairingFailed(device, reason)
            }
            else -> {
                val snapshot = catalog.snapshot(selectedAddressProvider(), fallbackPairedName)
                IphonePickerState.Browsing(
                    scanning = scanning,
                    scanBlockedByPermission = scanBlockedByPermission,
                    scanStartFailed = scanStartFailed,
                    paired = snapshot.paired,
                    nearby = snapshot.nearby,
                )
            }
        }
        onStateChanged(state)
    }

    private fun clearTimers() {
        cancelPairingTimer?.invoke()
        cancelPairingTimer = null
        cancelSettleTimer?.invoke()
        cancelSettleTimer = null
    }

    companion object {
        const val PAIRING_TIMEOUT_MILLIS = 45_000L
        const val POST_BOND_SETTLE_MILLIS = 1_500L
        val IAP2_IPHONE_UUID: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacafe")
    }
}

/** Android [BluetoothAdapter] and broadcast implementation of [BluetoothDiscoveryBackend]. */
internal class AndroidBluetoothDiscoveryBackend(
    context: Context,
    private val adapter: BluetoothAdapter,
) : BluetoothDiscoveryBackend {
    private val appContext = context.applicationContext
    private val permissionCheck = IphoneBluetoothPermissions.permissionChecker(appContext)
    private val knownDevices = HashMap<String, BluetoothDevice>()
    private var listener: BluetoothDiscoveryListener? = null
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val activeListener = listener ?: return
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device = bluetoothDeviceExtra(intent) ?: return
                    val observed = observe(device, intent) ?: return
                    activeListener.onDeviceDiscovered(observed)
                }
                BluetoothDevice.ACTION_NAME_CHANGED -> {
                    val device = bluetoothDeviceExtra(intent) ?: return
                    val observed = observe(device, intent) ?: return
                    activeListener.onDeviceNameChanged(observed)
                }
                BluetoothAdapter.ACTION_DISCOVERY_STARTED -> activeListener.onDiscoveryStarted()
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> activeListener.onDiscoveryFinished()
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val device = bluetoothDeviceExtra(intent) ?: return
                    val address = rememberDevice(device) ?: return
                    val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                    val previousBondState = intent.getIntExtra(
                        BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE,
                        BluetoothDevice.BOND_NONE,
                    )
                    activeListener.onBondStateChanged(address, bondState, previousBondState)
                }
                BluetoothDevice.ACTION_UUID -> {
                    val device = bluetoothDeviceExtra(intent) ?: return
                    val address = rememberDevice(device) ?: return
                    activeListener.onUuidsDiscovered(address, uuidExtras(intent))
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    activeListener.onAdapterStateChanged(state)
                }
            }
        }
    }

    override val isEnabled: Boolean
        get() = runCatching { adapter.isEnabled }.getOrDefault(false)

    override val isDiscovering: Boolean
        @SuppressLint("MissingPermission")
        get() {
            if (!IphoneBluetoothPermissions.hasDiscoveryPermission(Build.VERSION.SDK_INT, permissionCheck)) {
                return false
            }
            return runCatching { adapter.isDiscovering }.getOrDefault(false)
        }

    @SuppressLint("MissingPermission")
    override fun bondedDevices(): List<ObservedBluetoothDevice> {
        if (!IphoneBluetoothPermissions.hasConnectPermission(Build.VERSION.SDK_INT, permissionCheck)) {
            return emptyList()
        }
        val devices = runCatching { adapter.bondedDevices }.getOrNull().orEmpty()
        return devices.mapNotNull { device -> observe(device, intent = null) }
    }

    @SuppressLint("MissingPermission")
    override fun startDiscovery(): Boolean {
        if (!IphoneBluetoothPermissions.hasDiscoveryPermission(Build.VERSION.SDK_INT, permissionCheck)) {
            return false
        }
        return runCatching {
            if (adapter.isDiscovering) adapter.cancelDiscovery()
            adapter.startDiscovery()
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    override fun cancelDiscovery() {
        if (!IphoneBluetoothPermissions.hasDiscoveryPermission(Build.VERSION.SDK_INT, permissionCheck)) {
            return
        }
        runCatching {
            if (adapter.isDiscovering) adapter.cancelDiscovery()
        }
    }

    @SuppressLint("MissingPermission")
    override fun bondState(address: String): Int {
        if (!IphoneBluetoothPermissions.hasConnectPermission(Build.VERSION.SDK_INT, permissionCheck)) {
            return BluetoothDevice.BOND_NONE
        }
        val device = resolveDevice(address) ?: return BluetoothDevice.BOND_NONE
        return runCatching { device.bondState }.getOrDefault(BluetoothDevice.BOND_NONE)
    }

    @SuppressLint("MissingPermission")
    override fun createBond(address: String): Boolean {
        if (!IphoneBluetoothPermissions.hasConnectPermission(Build.VERSION.SDK_INT, permissionCheck)) {
            return false
        }
        val device = resolveDevice(address) ?: return false
        return runCatching { device.createBond() }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    override fun fetchUuidsWithSdp(address: String): Boolean {
        if (!IphoneBluetoothPermissions.hasConnectPermission(Build.VERSION.SDK_INT, permissionCheck)) {
            return false
        }
        val device = resolveDevice(address) ?: return false
        return runCatching { device.fetchUuidsWithSdp() }.getOrDefault(false)
    }

    override fun registerEvents(listener: BluetoothDiscoveryListener) {
        this.listener = listener
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothDevice.ACTION_NAME_CHANGED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_UUID)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            appContext.registerReceiver(receiver, filter)
        }
        registered = true
    }

    override fun unregisterEvents() {
        listener = null
        if (!registered) return
        registered = false
        runCatching { appContext.unregisterReceiver(receiver) }
    }

    private fun resolveDevice(address: String): BluetoothDevice? {
        val normalized = IphoneDiscoveryCatalog.normalizeAddress(address)
        knownDevices[normalized]?.let { return it }
        return runCatching { adapter.getRemoteDevice(normalized) }.getOrNull()?.also {
            knownDevices[normalized] = it
        }
    }

    private fun rememberDevice(device: BluetoothDevice): String? {
        val rawAddress = runCatching { device.address }.getOrNull() ?: return null
        val normalized = IphoneDiscoveryCatalog.normalizeAddress(rawAddress)
        if (normalized.isEmpty()) return null
        knownDevices[normalized] = device
        return normalized
    }

    @SuppressLint("MissingPermission")
    private fun observe(device: BluetoothDevice, intent: Intent?): ObservedBluetoothDevice? {
        val normalized = rememberDevice(device) ?: return null
        val extraName = intent?.let { runCatching { it.getStringExtra(BluetoothDevice.EXTRA_NAME) }.getOrNull() }
        val deviceName = if (IphoneBluetoothPermissions.hasConnectPermission(Build.VERSION.SDK_INT, permissionCheck)) {
            runCatching { device.name }.getOrNull()
        } else {
            null
        }
        val name = extraName?.takeIf { it.isNotBlank() } ?: deviceName
        val btClass = intent?.let(::bluetoothClassExtra)
            ?: if (IphoneBluetoothPermissions.hasConnectPermission(Build.VERSION.SDK_INT, permissionCheck)) {
                runCatching { device.bluetoothClass }.getOrNull()
            } else {
                null
            }
        val majorClass = btClass?.majorDeviceClass ?: BluetoothClass.Device.Major.MISC
        val deviceType = if (IphoneBluetoothPermissions.hasConnectPermission(Build.VERSION.SDK_INT, permissionCheck)) {
            runCatching { device.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_UNKNOWN)
        } else {
            BluetoothDevice.DEVICE_TYPE_UNKNOWN
        }
        val rawRssi = intent?.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE) ?: Short.MIN_VALUE
        val rssi = if (rawRssi == Short.MIN_VALUE) null else rawRssi.toInt()
        return ObservedBluetoothDevice(
            address = normalized,
            name = name,
            majorDeviceClass = majorClass,
            deviceType = deviceType,
            rssi = rssi,
        )
    }

    private fun bluetoothDeviceExtra(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    private fun bluetoothClassExtra(intent: Intent): BluetoothClass? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_CLASS, BluetoothClass::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_CLASS)
        }

    private fun uuidExtras(intent: Intent): List<UUID> {
        val raw: Array<*> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID, ParcelUuid::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)
        } ?: return emptyList()
        return raw.mapNotNull { (it as? ParcelUuid)?.uuid }
    }
}
