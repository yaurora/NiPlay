package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Rfc6762DnsCodecTest {
    private val ipv4 = InetAddress.getByName("192.168.49.1") as Inet4Address
    private val ipv6 = Inet6Address.getByAddress(
        null,
        InetAddress.getByName("fe80::1234:5678").address,
        7,
    )
    private val config = AirPlayConfig(
        deviceName = "DiPlay 2.0",
        deviceId = "02:00:00:00:00:02",
        btMac = "02:00:00:00:00:02",
        sourceVersion = "366.0",
        port = 7000,
        main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720),
        model = "LIVI",
    )
    private val identity = AirPlayIdentity(
        privateKey = ByteArray(32),
        publicKey = ByteArray(32) { index -> (index + 1).toByte() },
        pairingId = "pairing-1",
    )

    private fun sampleRequest(
        serviceType: String = "_airplay._tcp",
        serviceName: String = config.deviceName,
        addresses: List<InetAddress> = listOf(ipv6, ipv4),
    ): CarPlayMdnsRequest = CarPlayMdnsRequest(
        serviceType = serviceType,
        browseServiceType = "_carplay-ctrl._tcp",
        serviceName = serviceName,
        hostName = "carplay-${config.deviceId.replace(":", "")}",
        port = config.port,
        txtRecords = CarPlayBonjourProtocol.airPlayTxtRecords(config, identity),
        advertisedAddresses = addresses,
    )

    @Test
    fun announcementPacketRoundTripsAllCarPlayRecordsWithCompressionAndExactTxtFidelity() {
        val request = sampleRequest()
        val published = PublishedServiceRecords.fromRequest(request)
        val announcement = published.buildAnnouncementMessage()

        val wire = Rfc6762DnsCodec.encode(announcement)
        // Compression must keep a dual-stack CarPlay announcement well inside one MTU.
        assertTrue("compressed dual-stack announcement should be compact (${wire.size} B)", wire.size < 460)
        // Verify at least one RFC 1035 compression pointer (top two bits = 11) was emitted.
        assertTrue("encoded packet should use DNS name compression", hasCompressionPointer(wire))

        val decoded = Rfc6762DnsCodec.decode(wire)
        assertEquals(0, decoded.id)
        assertTrue(decoded.isResponse)
        assertTrue(decoded.isAuthoritative)
        assertEquals(0, decoded.opcode)
        assertEquals(0, decoded.rcode)
        assertTrue(decoded.questions.isEmpty())
        assertEquals(6, decoded.answers.size)

        val metaPtr = decoded.answers.single {
            it.type == Rfc6762DnsCodec.TYPE_PTR &&
                it.name.equalsIgnoreCase(Rfc6762DnsCodec.SERVICES_META_QUERY_NAME)
        }
        assertFalse("shared PTR must not set cache-flush", metaPtr.cacheFlush)
        assertEquals(Rfc6762DnsCodec.DEFAULT_PTR_TXT_TTL_SECONDS, metaPtr.ttl)
        assertEquals(
            DnsName(listOf("_airplay", "_tcp", "local")),
            (metaPtr.rdata as DnsRdata.Ptr).target,
        )

        val servicePtr = decoded.answers.single {
            it.type == Rfc6762DnsCodec.TYPE_PTR &&
                it.name.equalsIgnoreCase(DnsName(listOf("_airplay", "_tcp", "local")))
        }
        assertFalse("service PTR must not set cache-flush", servicePtr.cacheFlush)
        assertEquals(Rfc6762DnsCodec.DEFAULT_PTR_TXT_TTL_SECONDS, servicePtr.ttl)
        // Instance name "DiPlay 2.0" contains a dot and must survive as ONE unsplit label.
        assertEquals(
            listOf("DiPlay 2.0", "_airplay", "_tcp", "local"),
            (servicePtr.rdata as DnsRdata.Ptr).target.labels,
        )

        val srv = decoded.answers.single { it.type == Rfc6762DnsCodec.TYPE_SRV }
        assertTrue("unique SRV must set cache-flush", srv.cacheFlush)
        assertEquals(Rfc6762DnsCodec.DEFAULT_HOST_SRV_TTL_SECONDS, srv.ttl)
        val srvData = srv.rdata as DnsRdata.Srv
        assertEquals(0, srvData.priority)
        assertEquals(0, srvData.weight)
        assertEquals(7000, srvData.port)
        assertEquals(listOf("carplay-020000000002", "local"), srvData.target.labels)

        val txt = decoded.answers.single { it.type == Rfc6762DnsCodec.TYPE_TXT }
        assertTrue("unique TXT must set cache-flush", txt.cacheFlush)
        assertEquals(Rfc6762DnsCodec.DEFAULT_PTR_TXT_TTL_SECONDS, txt.ttl)
        val decodedProps = (txt.rdata as DnsRdata.Txt).toProperties()
        assertEquals(CarPlayBonjourProtocol.airPlayTxtRecords(config, identity), decodedProps)

        val aRecord = decoded.answers.single { it.type == Rfc6762DnsCodec.TYPE_A }
        assertTrue("unique A must set cache-flush", aRecord.cacheFlush)
        assertEquals(Rfc6762DnsCodec.DEFAULT_HOST_SRV_TTL_SECONDS, aRecord.ttl)
        assertArrayEquals(ipv4.address, (aRecord.rdata as DnsRdata.A).address.address)

        val aaaaRecord = decoded.answers.single { it.type == Rfc6762DnsCodec.TYPE_AAAA }
        assertTrue("unique AAAA must set cache-flush", aaaaRecord.cacheFlush)
        assertEquals(Rfc6762DnsCodec.DEFAULT_HOST_SRV_TTL_SECONDS, aaaaRecord.ttl)
        assertArrayEquals(ipv6.address, (aaaaRecord.rdata as DnsRdata.Aaaa).address.address)
    }

    @Test
    fun utf8InstanceNamesAndEmptyOrSpecialTxtValuesRoundTripCleanly() {
        val utf8Name = "杨的车机.CarPlay"
        val request = sampleRequest(serviceName = utf8Name)
        val published = PublishedServiceRecords.fromRequest(request)
        val decoded = Rfc6762DnsCodec.decode(Rfc6762DnsCodec.encode(published.buildAnnouncementMessage()))
        val ptr = decoded.answers.single {
            it.type == Rfc6762DnsCodec.TYPE_PTR &&
                it.name.equalsIgnoreCase(DnsName(listOf("_airplay", "_tcp", "local")))
        }
        assertEquals(utf8Name, (ptr.rdata as DnsRdata.Ptr).target.labels.first())

        // Empty TXT must encode as a single 0x00 byte per RFC 6763 §6.1.
        val emptyTxtRecord = DnsRecord(
            name = DnsName(listOf("empty", "_airplay", "_tcp", "local")),
            type = Rfc6762DnsCodec.TYPE_TXT,
            cacheFlush = true,
            ttl = 4500L,
            rdata = DnsRdata.Txt.fromMap(emptyMap()),
        )
        val emptyMsg = Rfc6762DnsCodec.decode(
            Rfc6762DnsCodec.encode(
                DnsMessage(flags = Rfc6762DnsCodec.RESPONSE_FLAGS, answers = listOf(emptyTxtRecord)),
            ),
        )
        val emptyDecoded = emptyMsg.answers.single().rdata as DnsRdata.Txt
        assertTrue(emptyDecoded.toProperties().isEmpty())

        // TXT values containing '=' and case-insensitive key lookup (first key wins per RFC 6763 §6.4).
        val txt = DnsRdata.Txt(
            listOf(
                "ID=AA:BB:CC:DD:EE:FF".toByteArray(Charsets.UTF_8),
                "id=IGNORED".toByteArray(Charsets.UTF_8),
                "token=abc==def".toByteArray(Charsets.UTF_8),
                "flagOnly".toByteArray(Charsets.UTF_8),
            ),
        )
        assertEquals("AA:BB:CC:DD:EE:FF", txt.propertyIgnoreCase("id"))
        assertEquals("abc==def", txt.propertyIgnoreCase("TOKEN"))
        assertNull(txt.propertyIgnoreCase("flagOnly"))
    }

    @Test
    fun longInstanceNameIsSafelyTruncatedTo63Utf8BytesWithoutSplittingCodePoints() {
        val longChineseName = "车".repeat(30) // 90 UTF-8 bytes
        val label = DnsName.serviceInstance(longChineseName, DnsName.localServiceType("_airplay._tcp")).labels.first()
        val utf8 = label.toByteArray(Charsets.UTF_8)
        assertTrue("label UTF-8 length must be <= 63 (${utf8.size})", utf8.size in 1..63)
        assertEquals(63, utf8.size) // 21 x 3-byte chars
        assertEquals("车".repeat(21), label)
    }

    @Test
    fun queryResponseMatchesAirPlayInstanceHostCaseInsensitivelyAndIncludesOneRttAdditionals() {
        val published = PublishedServiceRecords.fromRequest(sampleRequest())

        // 1. PTR query for _AIRPLAY._TCP.LOCAL. (mixed/upper case) -> PTR answer + SRV/TXT/A/AAAA additional
        val ptrQuery = DnsMessage(
            flags = Rfc6762DnsCodec.QUERY_FLAGS,
            questions = listOf(
                DnsQuestion(
                    name = DnsName(listOf("_AIRPLAY", "_TCP", "LOCAL")),
                    qType = Rfc6762DnsCodec.TYPE_PTR,
                    unicastResponse = false,
                ),
            ),
        )
        val ptrPlan = published.buildQueryResponses(ptrQuery)
        assertNull(ptrPlan.unicastResponse)
        val ptrResp = requireNotNull(ptrPlan.multicastResponse)
        assertEquals(1, ptrResp.answers.size)
        assertEquals(Rfc6762DnsCodec.TYPE_PTR, ptrResp.answers.single().type)
        assertEquals(
            setOf(
                Rfc6762DnsCodec.TYPE_SRV,
                Rfc6762DnsCodec.TYPE_TXT,
                Rfc6762DnsCodec.TYPE_A,
                Rfc6762DnsCodec.TYPE_AAAA,
            ),
            ptrResp.additional.map { it.type }.toSet(),
        )

        // 2. Host AAAA query with QU=true -> unicast response with AAAA answer + A additional
        val hostQuery = DnsMessage(
            flags = Rfc6762DnsCodec.QUERY_FLAGS,
            questions = listOf(
                DnsQuestion(
                    name = DnsName(listOf("CARPLAY-020000000002", "LOCAL")),
                    qType = Rfc6762DnsCodec.TYPE_AAAA,
                    unicastResponse = true,
                ),
            ),
        )
        val hostPlan = published.buildQueryResponses(hostQuery)
        assertNull(hostPlan.multicastResponse)
        val hostResp = requireNotNull(hostPlan.unicastResponse)
        assertEquals(listOf(Rfc6762DnsCodec.TYPE_AAAA), hostResp.answers.map { it.type })
        assertEquals(listOf(Rfc6762DnsCodec.TYPE_A), hostResp.additional.map { it.type })

        // 3. Unowned _raop._tcp.local. query -> no response when only _airplay._tcp is published
        val raopQuery = DnsMessage(
            flags = Rfc6762DnsCodec.QUERY_FLAGS,
            questions = listOf(
                DnsQuestion(DnsName(listOf("_raop", "_tcp", "local")), Rfc6762DnsCodec.TYPE_PTR),
            ),
        )
        val unownedPlan = published.buildQueryResponses(raopQuery)
        assertNull(unownedPlan.multicastResponse)
        assertNull(unownedPlan.unicastResponse)

        // 4. When _raop._tcp IS published, responder answers it identically
        val raopPublished = PublishedServiceRecords.fromRequest(sampleRequest(serviceType = "_raop._tcp"))
        val ownedRaopPlan = raopPublished.buildQueryResponses(raopQuery)
        assertNotNull(ownedRaopPlan.multicastResponse)
        assertEquals(Rfc6762DnsCodec.TYPE_PTR, ownedRaopPlan.multicastResponse!!.answers.single().type)
    }

    @Test
    fun legacyUnicastQueryEchoesIdAndQuestionsClearsCacheFlushAndCapsTtlToTenSeconds() {
        val published = PublishedServiceRecords.fromRequest(sampleRequest())
        val query = DnsMessage(
            id = 0x1234,
            flags = Rfc6762DnsCodec.QUERY_FLAGS,
            questions = listOf(
                DnsQuestion(DnsName(listOf("_airplay", "_tcp", "local")), Rfc6762DnsCodec.TYPE_PTR),
            ),
        )
        val plan = published.buildQueryResponses(query, legacyUnicast = true)
        assertNull(plan.multicastResponse)
        val resp = requireNotNull(plan.unicastResponse)
        assertEquals(0x1234, resp.id)
        assertEquals(1, resp.questions.size)
        for (record in resp.answers + resp.additional) {
            assertFalse("legacy unicast must not set cache-flush", record.cacheFlush)
            assertTrue("legacy unicast TTL must be <= 10s (was ${record.ttl})", record.ttl in 1L..10L)
        }
    }

    @Test
    fun knownAnswerSuppressionFollowsRfc6762HalfTtlRuleAndSplitsMixedQuQm() {
        val published = PublishedServiceRecords.fromRequest(sampleRequest())

        // Known answer with TTL >= half (2250s for 4500s PTR) suppresses the PTR answer.
        val suppressedQuery = DnsMessage(
            flags = Rfc6762DnsCodec.QUERY_FLAGS,
            questions = listOf(
                DnsQuestion(DnsName(listOf("_airplay", "_tcp", "local")), Rfc6762DnsCodec.TYPE_PTR),
            ),
            answers = listOf(
                published.servicePtr.copy(ttl = 3000L),
            ),
        )
        val suppressedPlan = published.buildQueryResponses(suppressedQuery)
        assertNull(suppressedPlan.multicastResponse)
        assertNull(suppressedPlan.unicastResponse)

        // Known answer with TTL < half (1000s < 2250s) MUST still be answered.
        val expiringQuery = suppressedQuery.copy(
            answers = listOf(published.servicePtr.copy(ttl = 1000L)),
        )
        assertNotNull(published.buildQueryResponses(expiringQuery).multicastResponse)

        // Mixed QU + QM in a single query produces both unicast and multicast plans.
        val mixedQuery = DnsMessage(
            flags = Rfc6762DnsCodec.QUERY_FLAGS,
            questions = listOf(
                DnsQuestion(published.hostName, Rfc6762DnsCodec.TYPE_A, unicastResponse = true),
                DnsQuestion(published.serviceTypeName, Rfc6762DnsCodec.TYPE_PTR, unicastResponse = false),
            ),
        )
        val mixedPlan = published.buildQueryResponses(mixedQuery)
        assertNotNull(mixedPlan.unicastResponse)
        assertNotNull(mixedPlan.multicastResponse)
        assertEquals(listOf(Rfc6762DnsCodec.TYPE_A), mixedPlan.unicastResponse!!.answers.map { it.type })
        assertEquals(listOf(Rfc6762DnsCodec.TYPE_PTR), mixedPlan.multicastResponse!!.answers.map { it.type })
    }

    @Test
    fun goodbyePacketSetsTtlZeroOnAllPublishedRecordsAndPreservesUnknownOptNsecOnDecode() {
        val published = PublishedServiceRecords.fromRequest(sampleRequest())
        val goodbye = Rfc6762DnsCodec.decode(Rfc6762DnsCodec.encode(published.buildGoodbyeMessage()))
        assertTrue(goodbye.isResponse)
        assertEquals(5, goodbye.answers.size) // PTR, SRV, TXT, A, AAAA
        assertTrue(goodbye.answers.all { it.ttl == 0L })
        assertTrue(goodbye.answers.none { it.cacheFlush })

        // Real iOS responses carry EDNS OPT (41) and NSEC (47) records in additional; decode must preserve them.
        val withOptAndNsec = DnsMessage(
            flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
            answers = listOf(published.servicePtr),
            additional = listOf(
                DnsRecord(
                    name = DnsName(emptyList()),
                    type = Rfc6762DnsCodec.TYPE_OPT,
                    rClass = 1440,
                    ttl = 0L,
                    rdata = DnsRdata.Raw(byteArrayOf(0x00, 0x04, 0x00, 0x02, 0x12, 0x34)),
                ),
                DnsRecord(
                    name = published.hostName,
                    type = Rfc6762DnsCodec.TYPE_NSEC,
                    cacheFlush = true,
                    ttl = 120L,
                    rdata = DnsRdata.Raw(byteArrayOf(0x00, 0x01, 0x40)),
                ),
            ),
        )
        val roundTripped = Rfc6762DnsCodec.decode(Rfc6762DnsCodec.encode(withOptAndNsec))
        assertEquals(1, roundTripped.answers.size)
        assertEquals(2, roundTripped.additional.size)
        assertEquals(Rfc6762DnsCodec.TYPE_OPT, roundTripped.additional[0].type)
        assertEquals(Rfc6762DnsCodec.TYPE_NSEC, roundTripped.additional[1].type)
    }

    @Test
    fun malformedAndAdversarialPacketsFailSafelyWithoutCrashingOrLooping() {
        // 1. Empty & short headers
        assertNull(Rfc6762DnsCodec.decodeOrNull(ByteArray(0)))
        assertNull(Rfc6762DnsCodec.decodeOrNull(ByteArray(11)))

        // 2. Huge section count (OOM protection)
        val hugeQd = ByteArray(12).apply {
            this[4] = 0xFF.toByte()
            this[5] = 0xFF.toByte()
        }
        assertNull(Rfc6762DnsCodec.decodeOrNull(hugeQd))

        // 3. Self-referencing compression pointer loop at offset 12 -> 0xC0 0x0C
        val selfLoop = byteArrayOf(
            0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0,
            0xC0.toByte(), 0x0C, 0, 12, 0, 1,
        )
        assertNull(Rfc6762DnsCodec.decodeOrNull(selfLoop))

        // 4. Mutual two-node pointer cycle (offset 12 -> 14, offset 14 -> 12)
        val cycle = byteArrayOf(
            0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0,
            0xC0.toByte(), 0x0E,
            0xC0.toByte(), 0x0C,
            0, 12, 0, 1,
        )
        assertNull(Rfc6762DnsCodec.decodeOrNull(cycle))

        // 4b. Label followed by back-pointer to start of the same name (offset 12: 1,'a',0xC0,0x0C)
        val labelBackLoop = byteArrayOf(
            0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0,
            1, 'a'.code.toByte(), 0xC0.toByte(), 0x0C,
            0, 12, 0, 1,
        )
        assertNull(Rfc6762DnsCodec.decodeOrNull(labelBackLoop))

        // 5. Pointer out of bounds (>= length) and pointer into DNS header (< 12)
        val oobPtr = byteArrayOf(
            0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0,
            0xC0.toByte(), 0x50, 0, 12, 0, 1,
        )
        assertNull(Rfc6762DnsCodec.decodeOrNull(oobPtr))
        val headerPtr = byteArrayOf(
            0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0,
            0xC0.toByte(), 0x02, 0, 12, 0, 1,
        )
        assertNull(Rfc6762DnsCodec.decodeOrNull(headerPtr))

        // 6. Reserved label bits 0x40 / 0x80
        val reservedLabel = byteArrayOf(
            0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0,
            0x41, 'a'.code.toByte(), 0, 0, 12, 0, 1,
        )
        assertNull(Rfc6762DnsCodec.decodeOrNull(reservedLabel))

        // 7. Uncompressed name > 255 wire bytes (five 60-byte labels = 305 bytes)
        val overlongName = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            repeat(5) {
                write(60)
                write(ByteArray(60) { 'a'.code.toByte() })
            }
            write(0)
            write(byteArrayOf(0, 1, 0, 1))
        }.toByteArray()
        assertNull(Rfc6762DnsCodec.decodeOrNull(overlongName))

        // 8. A record with rdLength != 4 and PTR whose label overruns rdLength
        val badA = byteArrayOf(
            0, 0, 0x84.toByte(), 0, 0, 0, 0, 1, 0, 0, 0, 0,
            1, 'a'.code.toByte(), 0,
            0, 1, 0, 1, 0, 0, 0, 120, 0, 3, // rdLength = 3 (invalid for A)
            1, 2, 3,
        )
        assertNull(Rfc6762DnsCodec.decodeOrNull(badA))

        val ptrOverrunRdata = byteArrayOf(
            0, 0, 0x84.toByte(), 0, 0, 0, 0, 1, 0, 0, 0, 0,
            1, 'a'.code.toByte(), 0,
            0, 12, 0, 1, 0, 0, 0, 120, 0, 2, // rdLength = 2
            5, 'x'.code.toByte(), 'y'.code.toByte(), 'z'.code.toByte(), '1'.code.toByte(), '2'.code.toByte(), 0,
        )
        assertNull(Rfc6762DnsCodec.decodeOrNull(ptrOverrunRdata))

        // 9. Deterministic mutation fuzzing of valid announcement packet must never throw
        val valid = Rfc6762DnsCodec.encode(PublishedServiceRecords.fromRequest(sampleRequest()).buildAnnouncementMessage())
        val rng = Random(42L)
        repeat(200) {
            val truncatedLen = rng.nextInt(valid.size + 1)
            val mutated = valid.copyOf(truncatedLen)
            if (mutated.isNotEmpty()) {
                repeat(3) {
                    mutated[rng.nextInt(mutated.size)] = rng.nextInt(256).toByte()
                }
            }
            // Must return either a valid DnsMessage or null — never crash or hang.
            Rfc6762DnsCodec.decodeOrNull(mutated, mutated.size)
        }
    }

    private fun hasCompressionPointer(wire: ByteArray): Boolean {
        for (i in 12 until wire.size - 1) {
            if ((wire[i].toInt() and 0xC0) == 0xC0) return true
        }
        return false
    }
}
