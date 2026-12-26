package com.shilapi.niplay.ntda3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnwConnectedHfAddressTest {

    /** Mirrors IAnwPhoneLink BT power, HFP status, paired list, connect and disconnect calls. */
    class FakeAnw(
        private val status: Int,
        var connectedAddress: String,
        private val pairedDevices: List<Pair<String, String>> = emptyList(),
        var powerStatus: Int = 1,
        var connectReturnCode: Int = 1,
        var connectedName: String = if (connectedAddress.isBlank()) "" else "iPhone",
        private val onConnect: ((String, FakeAnw) -> Unit)? = null,
        private val onDisconnect: ((FakeAnw) -> Unit)? = null,
        var a2dpAddress: String = "",
        var a2dpName: String = if (a2dpAddress.isBlank()) "" else "iPhoneA2DP",
        var a2dpStatus: Int = status,
    ) {
        var connectCalls = 0
        var connectMobileCalledWith: String? = null
        var disconnectCalls = 0

        @Suppress("unused")
        fun ANWBT_GetBTPowerStatus(): Int = powerStatus

        @Suppress("unused")
        fun ANWBT_GetConnectedDeviceInfo(
            profile: Int,
            address: Array<String>,
            name: Array<String>,
            index: Int,
        ): Int {
            if (profile == 0 && status >= 0) {
                name[0] = if (connectedAddress.isBlank()) "" else connectedName
                address[0] = connectedAddress
                return status
            }
            if (profile == 2 && a2dpStatus >= 0) {
                name[0] = if (a2dpAddress.isBlank()) "" else a2dpName
                address[0] = a2dpAddress
                return a2dpStatus
            }
            return if (profile == 2) a2dpStatus else status
        }

        @Suppress("unused")
        fun ANWBT_GetPairedList(
            count: IntArray,
            name: Array<String>,
            address: Array<String>,
            cod: IntArray,
        ): Int {
            if (status < 0) return status
            count[0] = pairedDevices.size
            pairedDevices.forEachIndexed { i, (addr, n) ->
                if (i < address.size) {
                    address[i] = addr
                    name[i] = n
                    cod[i] = 1234
                }
            }
            return 0
        }

        @Suppress("unused")
        fun ANWBT_ConnectMobile(target: String): Int {
            connectCalls++
            connectMobileCalledWith = target
            onConnect?.invoke(target, this)
            return connectReturnCode
        }

        @Suppress("unused")
        fun ANWBT_DisconnectMobile(): Int {
            disconnectCalls++
            onDisconnect?.invoke(this)
            return 1
        }
    }

    @Test
    fun connectedLinkReportsTheLiveAddress() {
        assertEquals("74:29:59:A5:23:48",
            readAnwConnectedHfAddress(FakeAnw(0, "74:29:59:A5:23:48")))
    }

    @Test
    fun disconnectedLinkYieldsNoAddress() {
        assertNull(readAnwConnectedHfAddress(FakeAnw(0, "")))
    }

    @Test
    fun radioOffYieldsNoAddress() {
        assertNull(readAnwConnectedHfAddress(FakeAnw(-1, "74:29:59:A5:23:48")))
    }

    @Test
    fun readAnwPairedDevicesParsesPairedList() {
        val fake = FakeAnw(
            0,
            "",
            listOf(
                "74:29:59:A5:23:48" to "iPhoneX",
                "90:B7:90:ED:99:8A" to "iPhone16",
            ),
        )
        val devices = readAnwPairedDevices(fake)
        assertEquals(2, devices.size)
        assertEquals("74:29:59:A5:23:48", devices[0].address)
        assertEquals("iPhoneX", devices[0].name)
        assertEquals("90:B7:90:ED:99:8A", devices[1].address)
        assertEquals("iPhone16", devices[1].name)
    }

    @Test
    fun readAnwPairedDevicesHandlesFailureGracefully() {
        val fake = FakeAnw(-1, "")
        assertTrue(readAnwPairedDevices(fake).isEmpty())
        assertTrue(readAnwPairedDevices(Any()).isEmpty())
    }

    @Test
    fun anwConnectMobileInvokesUnderlyingMethod() {
        val fake = FakeAnw(0, "")
        val rc = anwConnectMobile(fake, "90:B7:90:ED:99:8A")
        assertEquals(1, rc)
        assertEquals("90:B7:90:ED:99:8A", fake.connectMobileCalledWith)
    }

    @Test
    fun resolveAnwTargetAddressPrefersLiveConnectedAddress() {
        val paired = listOf(AnwPairedDevice("11:22:33:44:55:66", "PhoneA", 0))
        val target = resolveAnwTargetAddress(
            liveAddress = "90:B7:90:ED:99:8A",
            pairedDevices = paired,
            savedAddress = "11:22:33:44:55:66",
        )
        assertEquals("90:B7:90:ED:99:8A", target)
    }

    @Test
    fun resolveAnwTargetAddressPicksSavedIfInPairedList() {
        val paired = listOf(
            AnwPairedDevice("74:29:59:A5:23:48", "iPhoneX", 0),
            AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0),
        )
        val target = resolveAnwTargetAddress(
            liveAddress = null,
            pairedDevices = paired,
            savedAddress = "90:B7:90:ED:99:8A",
        )
        assertEquals("90:B7:90:ED:99:8A", target)
    }

    @Test
    fun resolveAnwTargetAddressFallsBackToLatestPairedWhenNoSaved() {
        val paired = listOf(
            AnwPairedDevice("74:29:59:A5:23:48", "iPhoneX", 0),
            AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0),
        )
        val target = resolveAnwTargetAddress(
            liveAddress = null,
            pairedDevices = paired,
            savedAddress = null,
        )
        assertEquals("90:B7:90:ED:99:8A", target)
    }

    @Test
    fun resolveAnwTargetAddressReturnsSavedWhenPairedListEmpty() {
        val target = resolveAnwTargetAddress(
            liveAddress = null,
            pairedDevices = emptyList(),
            savedAddress = "90:B7:90:ED:99:8A",
        )
        assertEquals("90:B7:90:ED:99:8A", target)
    }

    @Test
    fun resolveAnwTargetAddressReturnsNullWhenNoCandidates() {
        assertNull(resolveAnwTargetAddress(null, emptyList(), null))
    }

    @Test
    fun resolveAnwTargetAddressPrioritizesExplicitPreferredPhoneOverOtherLivePhone() {
        val paired = listOf(
            AnwPairedDevice("74:29:59:A5:23:48", "iPhoneX", 0),
            AnwPairedDevice("90:B7:90:ED:99:8A", "iPhone16", 0),
        )
        assertEquals(
            "74:29:59:A5:23:48",
            resolveAnwTargetAddress(
                liveAddress = "90:B7:90:ED:99:8A",
                pairedDevices = paired,
                savedAddress = "90:B7:90:ED:99:8A",
                preferredAddress = "74:29:59:a5:23:48",
            ),
        )
    }

    @Test
    fun acquireAnwRemoteAddressSkipsDialWhenAlreadyConnectedToMatchingOrAutoPhone() {
        val fake = FakeAnw(status = 0, connectedAddress = "90:B7:90:ED:99:8A")
        var saved: String? = null
        val address = acquireAnwRemoteAddress(
            anw = fake,
            preferredAddress = "",
            saveConnectedAddress = { saved = it },
        )
        assertEquals("90:B7:90:ED:99:8A", address)
        assertEquals(0, fake.connectCalls)
        assertEquals(0, fake.disconnectCalls)
        assertEquals("90:B7:90:ED:99:8A", saved)
    }

    @Test
    fun acquireAnwRemoteAddressDisconnectsAndSwitchesWhenExplicitPreferredDiffers() {
        var now = 0L
        val fake = FakeAnw(
            status = 0,
            connectedAddress = "90:B7:90:ED:99:8A",
            pairedDevices = listOf(
                "74:29:59:A5:23:48" to "iPhoneX",
                "90:B7:90:ED:99:8A" to "iPhone16",
            ),
            onDisconnect = { it.connectedAddress = "" },
            onConnect = { target, anw -> anw.connectedAddress = target },
        )
        val address = acquireAnwRemoteAddress(
            anw = fake,
            preferredAddress = "74:29:59:A5:23:48",
            sleeper = { now += it },
            nowMillis = { now },
        )
        assertEquals("74:29:59:A5:23:48", address)
        assertEquals(1, fake.disconnectCalls)
        assertEquals(1, fake.connectCalls)
        assertEquals("74:29:59:A5:23:48", fake.connectMobileCalledWith)
    }

    @Test
    fun acquireAnwRemoteAddressWaitsWithoutReDialingWhenAlreadyConnecting121() {
        var now = 0L
        var polls = 0
        val fake = FakeAnw(
            status = 0,
            connectedAddress = "",
            pairedDevices = listOf("74:29:59:A5:23:48" to "iPhoneX"),
            connectReturnCode = ANW_CONNECT_ALREADY_CONNECTING,
        )
        val address = acquireAnwRemoteAddress(
            anw = fake,
            preferredAddress = "74:29:59:A5:23:48",
            sleeper = {
                now += it
                polls++
                if (polls >= 2) fake.connectedAddress = "74:29:59:A5:23:48"
            },
            nowMillis = { now },
        )
        assertEquals("74:29:59:A5:23:48", address)
        assertEquals(1, fake.connectCalls)
    }

    @Test
    fun acquireAnwRemoteAddressFailsFastWhenBluetoothPowerIsOff() {
        var sleeps = 0
        val fake = FakeAnw(
            status = -1,
            connectedAddress = "",
            pairedDevices = listOf("74:29:59:A5:23:48" to "iPhoneX"),
            powerStatus = 0,
        )
        val failed = runCatching {
            acquireAnwRemoteAddress(
                anw = fake,
                sleeper = { sleeps++ },
            )
        }.exceptionOrNull()
        assertTrue(failed is java.io.IOException)
        assertEquals(0, fake.connectCalls)
        assertEquals(0, sleeps)
    }

    @Test
    fun readAnwBluetoothSnapshotReportsPowerAndLivePhone() {
        val poweredOff = readAnwBluetoothSnapshot(
            FakeAnw(status = 0, connectedAddress = "74:29:59:A5:23:48", powerStatus = 0),
        )
        assertEquals(false, poweredOff.powered)
        assertNull(poweredOff.connectedAddress)

        val live = readAnwBluetoothSnapshot(
            FakeAnw(
                status = 0,
                connectedAddress = "74:29:59:A5:23:48",
                connectedName = "iPhoneX",
                pairedDevices = listOf(
                    "74:29:59:A5:23:48" to "iPhoneX",
                    "90:B7:90:ED:99:8A" to "iPhone16",
                ),
            ),
        )
        assertEquals(true, live.powered)
        assertEquals("74:29:59:A5:23:48", live.connectedAddress)
        assertEquals("iPhoneX", live.connectedName)
        assertEquals(2, live.pairedDevices.size)
    }

    @Test
    fun readAnwPairedDevicesHandlesNullNameWithoutDroppingDevice() {
        val fakeWithNullName = object {
            @Suppress("unused")
            fun ANWBT_GetPairedList(
                count: IntArray,
                name: Array<String?>,
                address: Array<String?>,
                cod: IntArray,
            ): Int {
                count[0] = 1
                name[0] = null
                address[0] = "90:B7:90:ED:99:8A"
                cod[0] = 1234
                return 1
            }
        }
        val devices = readAnwPairedDevices(fakeWithNullName)
        assertEquals(1, devices.size)
        assertEquals("90:B7:90:ED:99:8A", devices[0].address)
        assertEquals("", devices[0].name)
    }

    @Test
    fun acquireAnwRemoteAddressWaitsWhileBluetoothPowerIsTurningOn() {
        var now = 0L
        var powerPolls = 0
        val fake = FakeAnw(
            status = 0,
            connectedAddress = "",
            pairedDevices = listOf("90:B7:90:ED:99:8A" to "iPhone16"),
            powerStatus = 2,
            onConnect = { target, anw -> anw.connectedAddress = target },
        )
        val address = acquireAnwRemoteAddress(
            anw = fake,
            sleeper = { delta ->
                now += delta
                powerPolls++
                if (powerPolls >= 2) fake.powerStatus = 1
            },
            nowMillis = { now },
        )
        assertEquals("90:B7:90:ED:99:8A", address)
        assertEquals(1, fake.connectCalls)
    }

    @Test
    fun acquireAnwRemoteAddressRedialsOnceWhenBusy121PersistsBeyondGraceWindow() {
        var now = 0L
        val fake = FakeAnw(
            status = 0,
            connectedAddress = "",
            pairedDevices = listOf("74:29:59:A5:23:48" to "iPhoneX"),
            connectReturnCode = ANW_CONNECT_ALREADY_CONNECTING,
            onConnect = { target, anw ->
                if (anw.connectCalls >= 2) {
                    anw.connectReturnCode = 1
                    anw.connectedAddress = target
                }
            },
        )
        val address = acquireAnwRemoteAddress(
            anw = fake,
            sleeper = { now += it },
            nowMillis = { now },
        )
        assertEquals("74:29:59:A5:23:48", address)
        assertEquals(2, fake.connectCalls)
    }

    @Test
    fun acquireAnwRemoteAddressFallsBackToSecondPairedDeviceWhenFirstTimesOut() {
        var now = 0L
        val dialed = mutableListOf<String>()
        val fake = FakeAnw(
            status = 0,
            connectedAddress = "",
            pairedDevices = listOf(
                "74:29:59:A5:23:48" to "iPhoneX",
                "90:B7:90:ED:99:8A" to "iPhone16",
            ),
            onConnect = { target, anw ->
                dialed += target
                if (target == "74:29:59:A5:23:48") {
                    anw.connectedAddress = target
                }
            },
        )
        val address = acquireAnwRemoteAddress(
            anw = fake,
            savedAddress = "90:B7:90:ED:99:8A",
            sleeper = { now += it },
            nowMillis = { now },
        )
        assertEquals("74:29:59:A5:23:48", address)
        assertEquals(listOf("90:B7:90:ED:99:8A", "74:29:59:A5:23:48"), dialed)
    }

    @Test
    fun acquireAnwRemoteAddressFailureMessageNamesBluetoothAndPairedCount() {
        val fake = FakeAnw(status = 0, connectedAddress = "", pairedDevices = emptyList())
        val logs = mutableListOf<String>()
        val error = runCatching {
            acquireAnwRemoteAddress(anw = fake, onStatus = logs::add)
        }.exceptionOrNull()
        assertTrue(error is java.io.IOException)
        val msg = error?.message.orEmpty()
        assertTrue(msg.contains("Bluetooth"))
        assertTrue(msg.contains("paired=0"))
        assertTrue(logs.any { it.contains("paired=0 candidates=0") })
    }

    @Test
    fun attemptAnwProactiveBluetoothConnectReturnsConnectedWhenMatchingHfpIsUp() {
        val fake = FakeAnw(
            status = 0,
            connectedAddress = "90:B7:90:ED:99:8A",
            connectedName = "iPhone16",
            pairedDevices = listOf("90:B7:90:ED:99:8A" to "iPhone16"),
        )
        var saved: String? = null
        val result = attemptAnwProactiveBluetoothConnect(
            anw = fake,
            saveConnectedAddress = { saved = it },
        )
        assertTrue(result is AnwProactiveBluetoothResult.Connected)
        val connected = result as AnwProactiveBluetoothResult.Connected
        assertEquals("90:B7:90:ED:99:8A", connected.address)
        assertEquals("iPhone16", connected.name)
        assertEquals("90:B7:90:ED:99:8A", saved)
        assertEquals(0, fake.connectCalls)
    }

    @Test
    fun attemptAnwProactiveBluetoothConnectDialsKnownCandidatesInRoundRobin() {
        val fake = FakeAnw(
            status = 0,
            connectedAddress = "",
            pairedDevices = listOf(
                "74:29:59:A5:23:48" to "iPhoneX",
                "90:B7:90:ED:99:8A" to "iPhone16",
            ),
        )
        val first = attemptAnwProactiveBluetoothConnect(
            anw = fake,
            savedAddress = "74:29:59:A5:23:48",
            candidateIndex = 0,
        )
        assertTrue(first is AnwProactiveBluetoothResult.Dialing)
        assertEquals("74:29:59:A5:23:48", (first as AnwProactiveBluetoothResult.Dialing).address)
        assertEquals("74:29:59:A5:23:48", fake.connectMobileCalledWith)

        val second = attemptAnwProactiveBluetoothConnect(
            anw = fake,
            savedAddress = "74:29:59:A5:23:48",
            candidateIndex = 1,
        )
        assertTrue(second is AnwProactiveBluetoothResult.Dialing)
        assertEquals("90:B7:90:ED:99:8A", (second as AnwProactiveBluetoothResult.Dialing).address)
        assertEquals("90:B7:90:ED:99:8A", fake.connectMobileCalledWith)
    }

    @Test
    fun attemptAnwProactiveBluetoothConnectHandlesBusy121TurningOnOffAndOtherPhone() {
        val busyFake = FakeAnw(
            status = 0,
            connectedAddress = "",
            pairedDevices = listOf("90:B7:90:ED:99:8A" to "iPhone16"),
            connectReturnCode = ANW_CONNECT_ALREADY_CONNECTING,
        )
        val busy = attemptAnwProactiveBluetoothConnect(anw = busyFake)
        assertTrue(busy is AnwProactiveBluetoothResult.Dialing)
        assertTrue((busy as AnwProactiveBluetoothResult.Dialing).alreadyConnecting)

        val turningOn = attemptAnwProactiveBluetoothConnect(
            anw = FakeAnw(status = 0, connectedAddress = "", powerStatus = 2),
        )
        assertTrue(turningOn is AnwProactiveBluetoothResult.BluetoothTurningOn)

        val off = attemptAnwProactiveBluetoothConnect(
            anw = FakeAnw(status = -1, connectedAddress = "", powerStatus = 0),
        )
        assertTrue(off is AnwProactiveBluetoothResult.BluetoothOff)

        val other = attemptAnwProactiveBluetoothConnect(
            anw = FakeAnw(status = 0, connectedAddress = "74:29:59:A5:23:48"),
            preferredAddress = "90:B7:90:ED:99:8A",
        )
        assertTrue(other is AnwProactiveBluetoothResult.OtherDeviceConnected)
        assertEquals(0, busyFake.disconnectCalls)
    }

    @Test
    fun readAnwConnectedDeviceRejectsZeroMacAndFallsBackToA2dpProfile2() {
        org.junit.Assert.assertFalse(isValidAnwBluetoothAddress(null))
        org.junit.Assert.assertFalse(isValidAnwBluetoothAddress("  "))
        org.junit.Assert.assertFalse(isValidAnwBluetoothAddress("00:00:00:00:00:00"))
        assertTrue(isValidAnwBluetoothAddress("90:B7:90:ED:99:8A"))

        val fakeZeroHfpWithA2dp = FakeAnw(
            status = 0,
            connectedAddress = "00:00:00:00:00:00",
            a2dpAddress = "90:B7:90:ED:99:8A",
            a2dpName = "iPhone16",
            pairedDevices = listOf("90:B7:90:ED:99:8A" to "iPhone16"),
        )
        assertNull(readAnwConnectedHfDevice(fakeZeroHfpWithA2dp))
        val fallback = readAnwConnectedDevice(fakeZeroHfpWithA2dp)
        assertEquals("90:B7:90:ED:99:8A", fallback?.address)
        assertEquals("iPhone16", fallback?.name)

        val snap = readAnwBluetoothSnapshot(fakeZeroHfpWithA2dp)
        assertEquals("90:B7:90:ED:99:8A", snap.connectedAddress)
        assertEquals("iPhone16", snap.connectedName)
    }

    @Test
    fun proactiveConnectHandles109AcrossMatchingOtherAndEmptyOutParamsWithoutRefused() {
        // 1) Matching target readable via A2DP on rc=109 -> Connected
        val matchingA2dp = FakeAnw(
            status = 0,
            connectedAddress = "",
            pairedDevices = listOf("90:B7:90:ED:99:8A" to "iPhone16"),
            connectReturnCode = ANW_CONNECT_ALREADY_CONNECTED,
            onConnect = { _, anw ->
                anw.a2dpAddress = "90:B7:90:ED:99:8A"
                anw.a2dpName = "iPhone16"
            },
        )
        val resMatching = attemptAnwProactiveBluetoothConnect(
            anw = matchingA2dp,
            preferredAddress = "90:B7:90:ED:99:8A",
        )
        assertTrue(resMatching is AnwProactiveBluetoothResult.Connected)
        assertEquals("90:B7:90:ED:99:8A", (resMatching as AnwProactiveBluetoothResult.Connected).address)

        // 2) Different phone readable on rc=109 -> OtherDeviceConnected (not Refused 109)
        val other109 = FakeAnw(
            status = 0,
            connectedAddress = "",
            pairedDevices = listOf("90:B7:90:ED:99:8A" to "iPhone16"),
            connectReturnCode = ANW_CONNECT_ALREADY_CONNECTED,
            onConnect = { _, anw ->
                anw.connectedAddress = "74:29:59:A5:23:48"
                anw.connectedName = "iPhoneX"
            },
        )
        val resOther = attemptAnwProactiveBluetoothConnect(
            anw = other109,
            preferredAddress = "90:B7:90:ED:99:8A",
        )
        assertTrue(resOther is AnwProactiveBluetoothResult.OtherDeviceConnected)
        assertEquals("74:29:59:A5:23:48", (resOther as AnwProactiveBluetoothResult.OtherDeviceConnected).connectedAddress)

        // 3) Out-params remain empty on rc=109 while target matches preferred -> Connected(target), never Refused(109)
        val emptyOutParam109 = FakeAnw(
            status = 0,
            connectedAddress = "",
            pairedDevices = listOf("90:B7:90:ED:99:8A" to "iPhone16"),
            connectReturnCode = ANW_CONNECT_ALREADY_CONNECTED,
        )
        var saved: String? = null
        val resEmpty = attemptAnwProactiveBluetoothConnect(
            anw = emptyOutParam109,
            preferredAddress = "90:B7:90:ED:99:8A",
            saveConnectedAddress = { saved = it },
        )
        assertTrue(resEmpty is AnwProactiveBluetoothResult.Connected)
        assertEquals("90:B7:90:ED:99:8A", (resEmpty as AnwProactiveBluetoothResult.Connected).address)
        assertEquals("90:B7:90:ED:99:8A", saved)
    }

    @Test
    fun proactiveConnectWithAllowDisconnectOtherDisconnectsOldPhoneAndDialsPreferred() {
        var now = 0L
        val fake = FakeAnw(
            status = 0,
            connectedAddress = "74:29:59:A5:23:48",
            connectedName = "iPhoneX",
            pairedDevices = listOf(
                "74:29:59:A5:23:48" to "iPhoneX",
                "90:B7:90:ED:99:8A" to "iPhone16",
            ),
            onDisconnect = { anw ->
                anw.connectedAddress = ""
                anw.a2dpAddress = ""
            },
        )
        val result = attemptAnwProactiveBluetoothConnect(
            anw = fake,
            preferredAddress = "90:B7:90:ED:99:8A",
            allowDisconnectOther = true,
            sleeper = { now += it },
            nowMillis = { now },
        )
        assertEquals(1, fake.disconnectCalls)
        assertEquals(1, fake.connectCalls)
        assertEquals("90:B7:90:ED:99:8A", fake.connectMobileCalledWith)
        assertTrue(result is AnwProactiveBluetoothResult.Dialing)
        assertEquals("90:B7:90:ED:99:8A", (result as AnwProactiveBluetoothResult.Dialing).address)
    }

    @Test
    fun acquireAnwRemoteAddressFallsBackToA2dpAndConvergesOn109WithSingleCandidate() {
        val a2dpFake = FakeAnw(
            status = 0,
            connectedAddress = "",
            a2dpAddress = "90:B7:90:ED:99:8A",
            pairedDevices = listOf("90:B7:90:ED:99:8A" to "iPhone16"),
        )
        assertEquals("90:B7:90:ED:99:8A", acquireAnwRemoteAddress(anw = a2dpFake))
        assertEquals(0, a2dpFake.connectCalls)

        val fake109 = FakeAnw(
            status = 0,
            connectedAddress = "",
            pairedDevices = listOf("90:B7:90:ED:99:8A" to "iPhone16"),
            connectReturnCode = ANW_CONNECT_ALREADY_CONNECTED,
        )
        var saved: String? = null
        val addr = acquireAnwRemoteAddress(
            anw = fake109,
            preferredAddress = "90:B7:90:ED:99:8A",
            saveConnectedAddress = { saved = it },
        )
        assertEquals("90:B7:90:ED:99:8A", addr)
        assertEquals("90:B7:90:ED:99:8A", saved)
    }

    @Test
    fun proactiveConnectDisconnectWaitPollsUntilA2dpAlsoClears() {
        var now = 0L
        var sleeps = 0
        val fake = FakeAnw(
            status = 0,
            connectedAddress = "",
            a2dpAddress = "74:29:59:A5:23:48",
            pairedDevices = listOf(
                "74:29:59:A5:23:48" to "iPhoneX",
                "90:B7:90:ED:99:8A" to "iPhone16",
            ),
        )
        val result = attemptAnwProactiveBluetoothConnect(
            anw = fake,
            preferredAddress = "90:B7:90:ED:99:8A",
            allowDisconnectOther = true,
            sleeper = { ms ->
                now += ms
                sleeps++
                if (sleeps >= 2) {
                    fake.a2dpAddress = ""
                }
            },
            nowMillis = { now },
        )
        assertEquals(1, fake.disconnectCalls)
        assertEquals(2, sleeps)
        assertEquals(1, fake.connectCalls)
        assertEquals("90:B7:90:ED:99:8A", fake.connectMobileCalledWith)
        assertTrue(result is AnwProactiveBluetoothResult.Dialing)
    }

    private class FakeAnwWithConnectStatus(
        private val baseStatus: Int = 0,
        var hfConnectStatus: Int = 0,
        var a2dpConnectStatus: Int = 0,
        var hfAddr: String = "",
        var a2dpAddr: String = "",
        private val pairedDevices: List<Pair<String, String>> = emptyList(),
        var disconnectClearsStatus: Boolean = true,
    ) {
        var connectCalls = 0
        var disconnectCalls = 0
        var lastConnectedTarget: String? = null

        @Suppress("unused")
        fun ANWBT_GetBTPowerStatus(): Int = 1

        @Suppress("unused")
        fun ANWBT_GetConnectStatus(profile: Int, index: Int): Int =
            if (profile == 0) hfConnectStatus else a2dpConnectStatus

        @Suppress("unused")
        fun ANWBT_GetConnectedDeviceInfo(
            profile: Int,
            address: Array<String>,
            name: Array<String>,
            index: Int,
        ): Int {
            address[0] = if (profile == 0) hfAddr else a2dpAddr
            name[0] = if (address[0].isBlank()) "" else "iPhone"
            return baseStatus
        }

        @Suppress("unused")
        fun ANWBT_GetPairedList(
            count: IntArray,
            name: Array<String>,
            address: Array<String>,
            cod: IntArray,
        ): Int {
            count[0] = pairedDevices.size
            pairedDevices.forEachIndexed { i, (addr, n) ->
                if (i < address.size) {
                    address[i] = addr
                    name[i] = n
                    cod[i] = 1234
                }
            }
            return 0
        }

        @Suppress("unused")
        fun ANWBT_ConnectMobile(target: String): Int {
            connectCalls++
            lastConnectedTarget = target
            return 1
        }

        @Suppress("unused")
        fun ANWBT_DisconnectMobile(): Int {
            disconnectCalls++
            if (disconnectClearsStatus) {
                hfConnectStatus = 0
                a2dpConnectStatus = 0
                hfAddr = ""
                a2dpAddr = ""
            }
            return 1
        }
    }

    @Test
    fun sameAnwBluetoothAddressNormalizesColonsDashesAndCase() {
        assertTrue(sameAnwBluetoothAddress("90:b7:90:ed:99:8a", "90:B7:90:ED:99:8A"))
        assertTrue(sameAnwBluetoothAddress("90-b7-90-ed-99-8a", " 90B790ED998A "))
        org.junit.Assert.assertFalse(sameAnwBluetoothAddress("", ""))
        org.junit.Assert.assertFalse(sameAnwBluetoothAddress(null, "90:B7:90:ED:99:8A"))
        org.junit.Assert.assertFalse(sameAnwBluetoothAddress("90:B7:90:ED:99:8A", "74:29:59:A5:23:48"))
    }

    @Test
    fun readAnwLiveConnectionStateReadsConnectStatusAndHandlesMissingMethod() {
        val noMethodFake = FakeAnw(status = 0, connectedAddress = "")
        assertNull(readAnwProfileConnectStatus(noMethodFake, 0))
        val noMethodState = readAnwLiveConnectionState(noMethodFake)
        org.junit.Assert.assertFalse(noMethodState.anyConnected)

        val statusOneFake = FakeAnw(status = 1, connectedAddress = "")
        val statusOneState = readAnwLiveConnectionState(statusOneFake)
        assertTrue(statusOneState.hfConnected)
        assertTrue(statusOneState.anyConnected)
        assertNull(statusOneState.device)

        val a2dpOnlyStatusFake = FakeAnwWithConnectStatus(hfConnectStatus = 0, a2dpConnectStatus = 1)
        assertEquals(1, readAnwProfileConnectStatus(a2dpOnlyStatusFake, 2))
        val state = readAnwLiveConnectionState(a2dpOnlyStatusFake)
        org.junit.Assert.assertFalse(state.hfConnected)
        assertTrue(state.a2dpConnected)
        assertTrue(state.anyConnected)
        assertNull(state.device)
    }

    @Test
    fun proactiveConnectWaitsWithoutDialingOrDisconnectingWhenLiveStatusUpButAddressEmpty() {
        var now = 0L
        var sleeps = 0
        val resolvesToOther = FakeAnwWithConnectStatus(
            hfConnectStatus = 1,
            pairedDevices = listOf(
                "74:29:59:A5:23:48" to "iPhoneX",
                "90:B7:90:ED:99:8A" to "iPhone16",
            ),
        )
        val resOther = attemptAnwProactiveBluetoothConnect(
            anw = resolvesToOther,
            preferredAddress = "90:B7:90:ED:99:8A",
            allowDisconnectOther = false,
            sleeper = { ms ->
                now += ms
                sleeps++
                if (sleeps == 1) resolvesToOther.hfAddr = "74:29:59:A5:23:48"
            },
            nowMillis = { now },
        )
        assertEquals(0, resolvesToOther.disconnectCalls)
        assertEquals(0, resolvesToOther.connectCalls)
        assertTrue(resOther is AnwProactiveBluetoothResult.OtherDeviceConnected)

        val multiUnreadable = FakeAnwWithConnectStatus(
            a2dpConnectStatus = 1,
            pairedDevices = listOf(
                "74:29:59:A5:23:48" to "iPhoneX",
                "90:B7:90:ED:99:8A" to "iPhone16",
            ),
        )
        val resDialing = attemptAnwProactiveBluetoothConnect(
            anw = multiUnreadable,
            preferredAddress = "",
            sleeper = { now += it },
            nowMillis = { now },
        )
        assertEquals(0, multiUnreadable.disconnectCalls)
        assertEquals(0, multiUnreadable.connectCalls)
        assertTrue(resDialing is AnwProactiveBluetoothResult.Dialing)
        assertTrue((resDialing as AnwProactiveBluetoothResult.Dialing).alreadyConnecting)
    }

    @Test
    fun proactiveConnectDoesNotRedialWhenDisconnectLeavesA2dpOrHfpConnected() {
        var now = 0L
        val stickyFake = FakeAnwWithConnectStatus(
            hfConnectStatus = 1,
            a2dpConnectStatus = 1,
            hfAddr = "74:29:59:A5:23:48",
            a2dpAddr = "74:29:59:A5:23:48",
            pairedDevices = listOf(
                "74:29:59:A5:23:48" to "iPhoneX",
                "90:B7:90:ED:99:8A" to "iPhone16",
            ),
            disconnectClearsStatus = false,
        )
        val result = attemptAnwProactiveBluetoothConnect(
            anw = stickyFake,
            preferredAddress = "90:B7:90:ED:99:8A",
            allowDisconnectOther = true,
            sleeper = { ms ->
                now += ms
                // Address clears, but A2DP connect status remains 1.
                stickyFake.hfAddr = ""
                stickyFake.a2dpAddr = ""
                stickyFake.hfConnectStatus = 0
                stickyFake.a2dpConnectStatus = 1
            },
            nowMillis = { now },
        )
        assertEquals(1, stickyFake.disconnectCalls)
        assertEquals(0, stickyFake.connectCalls)
        assertTrue(result is AnwProactiveBluetoothResult.OtherDeviceConnected)
    }

    @Test
    fun acquireAnwRemoteAddressEnforcesNoDisconnectStopsOn121AndWaitsOnEmptyLiveAddress() {
        var now = 0L
        val connectedOther = FakeAnw(
            status = 0,
            connectedAddress = "74:29:59:A5:23:48",
            pairedDevices = listOf(
                "74:29:59:A5:23:48" to "iPhoneX",
                "90:B7:90:ED:99:8A" to "iPhone16",
            ),
        )
        val noDiscErr = runCatching {
            acquireAnwRemoteAddress(
                anw = connectedOther,
                preferredAddress = "90:B7:90:ED:99:8A",
                allowDisconnectOther = false,
            )
        }.exceptionOrNull()
        assertTrue(noDiscErr is java.io.IOException)
        assertEquals(0, connectedOther.disconnectCalls)
        assertEquals(0, connectedOther.connectCalls)

        val dialed121 = mutableListOf<String>()
        val busy121Fake = FakeAnw(
            status = 0,
            connectedAddress = "",
            pairedDevices = listOf(
                "74:29:59:A5:23:48" to "iPhoneX",
                "90:B7:90:ED:99:8A" to "iPhone16",
            ),
            connectReturnCode = ANW_CONNECT_ALREADY_CONNECTING,
            onConnect = { target, _ -> dialed121 += target },
        )
        val busyErr = runCatching {
            acquireAnwRemoteAddress(
                anw = busy121Fake,
                savedAddress = "90:B7:90:ED:99:8A",
                sleeper = { now += it },
                nowMillis = { now },
            )
        }.exceptionOrNull()
        assertTrue(busyErr is java.io.IOException)
        assertEquals(listOf("90:B7:90:ED:99:8A", "90:B7:90:ED:99:8A"), dialed121)

        val emptyLive = FakeAnwWithConnectStatus(
            hfConnectStatus = 1,
            pairedDevices = listOf(
                "74:29:59:A5:23:48" to "iPhoneX",
                "90:B7:90:ED:99:8A" to "iPhone16",
            ),
        )
        val emptyLiveErr = runCatching {
            acquireAnwRemoteAddress(
                anw = emptyLive,
                sleeper = { now += it },
                nowMillis = { now },
            )
        }.exceptionOrNull()
        assertTrue(emptyLiveErr is java.io.IOException)
        assertTrue(emptyLiveErr?.message.orEmpty().contains("ANW Bluetooth"))
        assertEquals(0, emptyLive.disconnectCalls)
        assertEquals(0, emptyLive.connectCalls)
    }

    @Test
    fun acquireAnwRemoteAddressAbortsImmediatelyOnInterruptAndRestoresInterruptFlag() {
        val dialed = mutableListOf<String>()
        val fake = FakeAnw(
            status = 0,
            connectedAddress = "",
            pairedDevices = listOf(
                "74:29:59:A5:23:48" to "iPhoneX",
                "90:B7:90:ED:99:8A" to "iPhone16",
            ),
            onConnect = { target, _ -> dialed += target },
        )
        var threwInterrupted: Throwable? = null
        var flagRestored = false
        try {
            acquireAnwRemoteAddress(
                anw = fake,
                savedAddress = "90:B7:90:ED:99:8A",
                sleeper = { throw InterruptedException("stop wait") },
            )
        } catch (t: Throwable) {
            threwInterrupted = t
            flagRestored = Thread.interrupted()
        }
        assertTrue(threwInterrupted is java.io.InterruptedIOException)
        assertTrue(flagRestored)
        assertEquals(listOf("90:B7:90:ED:99:8A"), dialed)
    }
}
