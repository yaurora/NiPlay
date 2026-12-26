package com.shilapi.xcertplay.network

import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * DNS domain name stored as raw unescaped labels so DNS-SD instance names containing dots or
 * UTF-8 characters (e.g. `"DiPlay 2.0"`, `"杨的车机"`) stay a single label on the wire.
 */
data class DnsName(val labels: List<String>) {
    fun canonicalLabels(): List<String> = labels.map(::asciiLowercase)

    fun equalsIgnoreCase(other: DnsName): Boolean {
        if (labels.size != other.labels.size) return false
        for (i in labels.indices) {
            if (!asciiEqualsIgnoreCase(labels[i], other.labels[i])) return false
        }
        return true
    }

    fun endsWithIgnoreCase(suffix: DnsName): Boolean {
        if (suffix.labels.size > labels.size) return false
        val offset = labels.size - suffix.labels.size
        for (i in suffix.labels.indices) {
            if (!asciiEqualsIgnoreCase(labels[offset + i], suffix.labels[i])) return false
        }
        return true
    }

    fun toDottedString(): String =
        if (labels.isEmpty()) "." else labels.joinToString(".") + "."

    companion object {
        fun fromDotted(name: String): DnsName {
            val trimmed = name.trim().trimEnd('.')
            if (trimmed.isEmpty()) return DnsName(emptyList())
            val parts = trimmed.split('.')
            require(parts.all { it.isNotEmpty() }) { "DNS name contains empty label: $name" }
            return DnsName(parts)
        }

        /** Normalizes a service type such as `"_airplay._tcp"` to `["_airplay", "_tcp", "local"]`. */
        fun localServiceType(serviceType: String): DnsName {
            val base = fromDotted(serviceType)
            require(base.labels.isNotEmpty()) { "Service type must not be blank" }
            return if (asciiEqualsIgnoreCase(base.labels.last(), "local")) {
                base
            } else {
                DnsName(base.labels + "local")
            }
        }

        /** Normalizes a host name such as `"carplay-020000000002"` to `["carplay-020000000002", "local"]`. */
        fun localHost(hostName: String): DnsName {
            val trimmed = hostName.trim().trimEnd('.')
            require(trimmed.isNotEmpty()) { "Host name must not be blank" }
            val parts = trimmed.split('.').filter { it.isNotEmpty() }
            require(parts.isNotEmpty()) { "Host name must not be blank" }
            val truncated = parts.map(::truncateUtf8Label)
            return if (asciiEqualsIgnoreCase(truncated.last(), "local")) {
                DnsName(truncated)
            } else {
                DnsName(truncated + "local")
            }
        }

        /**
         * Builds `<instance>.<serviceType>` keeping [instanceName] as a single DNS label per
         * RFC 6763 §4.1.1, safely clamped to 63 UTF-8 bytes on a code-point boundary.
         */
        fun serviceInstance(instanceName: String, serviceType: DnsName): DnsName {
            val label = truncateUtf8Label(instanceName.trim())
            require(label.isNotEmpty()) { "Service instance name must not be blank" }
            return DnsName(listOf(label) + serviceType.labels)
        }

        internal fun truncateUtf8Label(input: String): String {
            val raw = input.toByteArray(Charsets.UTF_8)
            if (raw.size <= Rfc6762DnsCodec.MAX_LABEL_BYTES) return input
            val sb = StringBuilder()
            var usedBytes = 0
            var i = 0
            while (i < input.length) {
                val cp = input.codePointAt(i)
                val charCount = Character.charCount(cp)
                val utf8Len = when {
                    cp <= 0x7F -> 1
                    cp <= 0x7FF -> 2
                    cp <= 0xFFFF -> 3
                    else -> 4
                }
                if (usedBytes + utf8Len > Rfc6762DnsCodec.MAX_LABEL_BYTES) break
                sb.append(input, i, i + charCount)
                usedBytes += utf8Len
                i += charCount
            }
            return sb.toString()
        }

        internal fun asciiLowercase(value: String): String {
            var changed = false
            for (i in value.indices) {
                val c = value[i]
                if (c in 'A'..'Z') {
                    changed = true
                    break
                }
            }
            if (!changed) return value
            val chars = CharArray(value.length)
            for (i in value.indices) {
                val c = value[i]
                chars[i] = if (c in 'A'..'Z') (c.code + 32).toChar() else c
            }
            return String(chars)
        }

        internal fun asciiEqualsIgnoreCase(a: String, b: String): Boolean {
            if (a.length != b.length) return false
            for (i in a.indices) {
                var ca = a[i]
                var cb = b[i]
                if (ca == cb) continue
                if (ca in 'A'..'Z') ca = (ca.code + 32).toChar()
                if (cb in 'A'..'Z') cb = (cb.code + 32).toChar()
                if (ca != cb) return false
            }
            return true
        }
    }
}

data class DnsQuestion(
    val name: DnsName,
    val qType: Int,
    val qClass: Int = Rfc6762DnsCodec.CLASS_IN,
    val unicastResponse: Boolean = false,
)

sealed interface DnsRdata {
    data class A(val address: Inet4Address) : DnsRdata

    data class Aaaa(val address: Inet6Address) : DnsRdata

    data class Ptr(val target: DnsName) : DnsRdata

    data class Srv(
        val priority: Int,
        val weight: Int,
        val port: Int,
        val target: DnsName,
    ) : DnsRdata

    class Txt(val entries: List<ByteArray>) : DnsRdata {
        /** Decodes RFC 6763 key=value entries preserving insertion order (first key wins). */
        fun toProperties(): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            val seenLowerKeys = HashSet<String>()
            for (entry in entries) {
                if (entry.isEmpty()) continue
                val eqIndex = indexOfByte(entry, '='.code.toByte())
                if (eqIndex <= 0) continue
                val key = String(entry, 0, eqIndex, Charsets.UTF_8)
                val lowerKey = DnsName.asciiLowercase(key)
                if (!seenLowerKeys.add(lowerKey)) continue
                val value = String(entry, eqIndex + 1, entry.size - eqIndex - 1, Charsets.UTF_8)
                result[key] = value
            }
            return result
        }

        /** Looks up an RFC 6763 TXT property key ASCII-case-insensitively (first match wins). */
        fun propertyIgnoreCase(key: String): String? {
            for (entry in entries) {
                if (entry.isEmpty()) continue
                val eqIndex = indexOfByte(entry, '='.code.toByte())
                if (eqIndex <= 0) continue
                val entryKey = String(entry, 0, eqIndex, Charsets.UTF_8)
                if (DnsName.asciiEqualsIgnoreCase(entryKey, key)) {
                    return String(entry, eqIndex + 1, entry.size - eqIndex - 1, Charsets.UTF_8)
                }
            }
            return null
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Txt) return false
            if (entries.size != other.entries.size) return false
            for (i in entries.indices) {
                if (!entries[i].contentEquals(other.entries[i])) return false
            }
            return true
        }

        override fun hashCode(): Int {
            var h = 1
            for (entry in entries) {
                h = 31 * h + entry.contentHashCode()
            }
            return h
        }

        companion object {
            fun fromMap(properties: Map<String, String>): Txt {
                val list = ArrayList<ByteArray>(properties.size)
                for ((key, value) in properties) {
                    val encoded = "$key=$value".toByteArray(Charsets.UTF_8)
                    require(encoded.size <= Rfc6762DnsCodec.MAX_TXT_STRING_BYTES) {
                        "TXT entry '$key' exceeds 255 bytes (${encoded.size})"
                    }
                    list.add(encoded)
                }
                return Txt(list)
            }

            private fun indexOfByte(bytes: ByteArray, target: Byte): Int {
                for (i in bytes.indices) {
                    if (bytes[i] == target) return i
                }
                return -1
            }
        }
    }

    class Raw(val bytes: ByteArray) : DnsRdata {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Raw && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = bytes.contentHashCode()
    }
}

data class DnsRecord(
    val name: DnsName,
    val type: Int,
    val rClass: Int = Rfc6762DnsCodec.CLASS_IN,
    val cacheFlush: Boolean = false,
    val ttl: Long,
    val rdata: DnsRdata,
) {
    /** Compares RR identity (name, type, class, RDATA) ignoring TTL and cache-flush bit. */
    fun sameRrIdentity(other: DnsRecord): Boolean {
        if (type != other.type || rClass != other.rClass) return false
        if (!name.equalsIgnoreCase(other.name)) return false
        return when (val a = rdata) {
            is DnsRdata.A -> other.rdata is DnsRdata.A && a.address.address.contentEquals(other.rdata.address.address)
            is DnsRdata.Aaaa -> other.rdata is DnsRdata.Aaaa && a.address.address.contentEquals(other.rdata.address.address)
            is DnsRdata.Ptr -> other.rdata is DnsRdata.Ptr && a.target.equalsIgnoreCase(other.rdata.target)
            is DnsRdata.Srv -> other.rdata is DnsRdata.Srv &&
                a.priority == other.rdata.priority &&
                a.weight == other.rdata.weight &&
                a.port == other.rdata.port &&
                a.target.equalsIgnoreCase(other.rdata.target)
            is DnsRdata.Txt -> other.rdata is DnsRdata.Txt && a == other.rdata
            is DnsRdata.Raw -> other.rdata is DnsRdata.Raw && a == other.rdata
        }
    }
}

data class DnsMessage(
    val id: Int = 0,
    val flags: Int,
    val questions: List<DnsQuestion> = emptyList(),
    val answers: List<DnsRecord> = emptyList(),
    val authorities: List<DnsRecord> = emptyList(),
    val additional: List<DnsRecord> = emptyList(),
) {
    val isResponse: Boolean get() = (flags and Rfc6762DnsCodec.FLAG_QR) != 0
    val opcode: Int get() = (flags and Rfc6762DnsCodec.FLAG_OPCODE_MASK) ushr 11
    val isAuthoritative: Boolean get() = (flags and Rfc6762DnsCodec.FLAG_AA) != 0
    val isTruncated: Boolean get() = (flags and Rfc6762DnsCodec.FLAG_TC) != 0
    val rcode: Int get() = flags and Rfc6762DnsCodec.FLAG_RCODE_MASK
}

data class QueryResponsePlan(
    val multicastResponse: DnsMessage? = null,
    val unicastResponse: DnsMessage? = null,
)

/**
 * Pure RFC 1035 / RFC 6762 / RFC 6763 DNS wire codec with name compression and bounded,
 * loop-safe decompression. Uses only Java 7 / Android API 19 APIs.
 */
object Rfc6762DnsCodec {
    const val MDNS_PORT = 5353
    val MDNS_IPV4_GROUP_BYTES: ByteArray = byteArrayOf(224.toByte(), 0, 0, 251.toByte())
    val MDNS_IPV6_GROUP_BYTES: ByteArray = byteArrayOf(
        0xFF.toByte(), 0x02, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0xFB.toByte(),
    )

    const val FLAG_QR = 0x8000
    const val FLAG_OPCODE_MASK = 0x7800
    const val FLAG_AA = 0x0400
    const val FLAG_TC = 0x0200
    const val FLAG_RCODE_MASK = 0x000F

    const val QUERY_FLAGS = 0x0000
    const val RESPONSE_FLAGS = FLAG_QR or FLAG_AA

    const val CLASS_IN = 1
    const val CLASS_ANY = 255
    const val CLASS_MASK = 0x7FFF
    const val CLASS_HIGH_BIT = 0x8000

    const val TYPE_A = 1
    const val TYPE_PTR = 12
    const val TYPE_TXT = 16
    const val TYPE_AAAA = 28
    const val TYPE_SRV = 33
    const val TYPE_OPT = 41
    const val TYPE_NSEC = 47
    const val TYPE_ANY = 255

    const val DEFAULT_PTR_TXT_TTL_SECONDS = 4500L
    const val DEFAULT_HOST_SRV_TTL_SECONDS = 120L
    const val LEGACY_UNICAST_MAX_TTL_SECONDS = 10L

    internal const val HEADER_SIZE = 12
    internal const val MAX_LABEL_BYTES = 63
    internal const val MAX_WIRE_NAME_BYTES = 255
    internal const val MAX_TXT_STRING_BYTES = 255
    private const val MAX_POINTER_OFFSET = 0x3FFF
    private const val MAX_POINTER_JUMPS = 64
    private const val MAX_TOTAL_RECORDS = 512

    val SERVICES_META_QUERY_NAME: DnsName = DnsName(listOf("_services", "_dns-sd", "_udp", "local"))

    fun encode(message: DnsMessage): ByteArray {
        val out = ByteArrayOutputStream(512)
        val compression = HashMap<List<String>, Int>()

        writeU16(out, message.id and 0xFFFF)
        writeU16(out, message.flags and 0xFFFF)
        writeU16(out, message.questions.size)
        writeU16(out, message.answers.size)
        writeU16(out, message.authorities.size)
        writeU16(out, message.additional.size)

        for (q in message.questions) {
            writeName(out, q.name, compression)
            writeU16(out, q.qType and 0xFFFF)
            val rawClass = (q.qClass and CLASS_MASK) or if (q.unicastResponse) CLASS_HIGH_BIT else 0
            writeU16(out, rawClass)
        }
        for (r in message.answers) {
            writeRecord(out, r, compression)
        }
        for (r in message.authorities) {
            writeRecord(out, r, compression)
        }
        for (r in message.additional) {
            writeRecord(out, r, compression)
        }
        return out.toByteArray()
    }

    fun decode(packet: ByteArray, length: Int = packet.size): DnsMessage =
        decodeOrNull(packet, length) ?: throw IllegalArgumentException("Malformed DNS/mDNS packet")

    /**
     * Decodes one DNS/mDNS packet with strict bounds, pointer-cycle, and record-count guards.
     * Returns `null` on any truncated, corrupted, or adversarial wire input.
     */
    fun decodeOrNull(packet: ByteArray, length: Int = packet.size): DnsMessage? {
        if (length < HEADER_SIZE || length > packet.size) return null

        val id = readU16(packet, 0)
        val flags = readU16(packet, 2)
        val qdCount = readU16(packet, 4)
        val anCount = readU16(packet, 6)
        val nsCount = readU16(packet, 8)
        val arCount = readU16(packet, 10)

        val totalEntries = qdCount + anCount + nsCount + arCount
        if (totalEntries > MAX_TOTAL_RECORDS) return null
        // Minimum wire size: question >= 5 bytes (root + qtype + qclass), RR >= 11 bytes.
        val minRequiredBytes = HEADER_SIZE + qdCount * 5 + (anCount + nsCount + arCount) * 11
        if (minRequiredBytes > length) return null

        var pos = HEADER_SIZE

        val questions = ArrayList<DnsQuestion>(qdCount)
        for (i in 0 until qdCount) {
            val decodedName = decodeName(packet, length, pos) ?: return null
            pos = decodedName.nextOffset
            if (pos + 4 > length) return null
            val qType = readU16(packet, pos)
            val rawClass = readU16(packet, pos + 2)
            pos += 4
            questions.add(
                DnsQuestion(
                    name = decodedName.name,
                    qType = qType,
                    qClass = rawClass and CLASS_MASK,
                    unicastResponse = (rawClass and CLASS_HIGH_BIT) != 0,
                ),
            )
        }

        val answers = readRecords(packet, length, pos, anCount) ?: return null
        pos = answers.nextOffset
        val authorities = readRecords(packet, length, pos, nsCount) ?: return null
        pos = authorities.nextOffset
        val additional = readRecords(packet, length, pos, arCount) ?: return null

        return DnsMessage(
            id = id,
            flags = flags,
            questions = questions,
            answers = answers.records,
            authorities = authorities.records,
            additional = additional.records,
        )
    }

    private fun writeRecord(
        out: ByteArrayOutputStream,
        record: DnsRecord,
        compression: HashMap<List<String>, Int>,
    ) {
        writeName(out, record.name, compression)
        writeU16(out, record.type and 0xFFFF)
        val rawClass = if (record.type == TYPE_OPT) {
            // EDNS OPT stores requestor's UDP payload size in the class field (all 16 bits).
            record.rClass and 0xFFFF
        } else {
            (record.rClass and CLASS_MASK) or if (record.cacheFlush) CLASS_HIGH_BIT else 0
        }
        writeU16(out, rawClass)
        writeU32(out, record.ttl)

        when (val rdata = record.rdata) {
            is DnsRdata.A -> {
                val bytes = rdata.address.address
                require(bytes.size == 4) { "Invalid IPv4 address length: ${bytes.size}" }
                writeU16(out, 4)
                out.write(bytes)
            }
            is DnsRdata.Aaaa -> {
                val bytes = rdata.address.address
                require(bytes.size == 16) { "Invalid IPv6 address length: ${bytes.size}" }
                writeU16(out, 16)
                out.write(bytes)
            }
            is DnsRdata.Ptr -> {
                // Pre-compute compressed RDATA using the exact offset where RDATA starts (+2 bytes for rdLength).
                val rdataStartOffset = out.size() + 2
                val rdataBuf = ByteArrayOutputStream(64)
                writeName(rdataBuf, rdata.target, compression, baseOffset = rdataStartOffset)
                val bytes = rdataBuf.toByteArray()
                require(bytes.size <= 0xFFFF) { "PTR RDATA too large: ${bytes.size}" }
                writeU16(out, bytes.size)
                out.write(bytes)
            }
            is DnsRdata.Srv -> {
                val rdataStartOffset = out.size() + 2
                val rdataBuf = ByteArrayOutputStream(64)
                writeU16(rdataBuf, rdata.priority and 0xFFFF)
                writeU16(rdataBuf, rdata.weight and 0xFFFF)
                writeU16(rdataBuf, rdata.port and 0xFFFF)
                // RFC 6762 §18.14 permits name compression in SRV RDATA for mDNS.
                writeName(rdataBuf, rdata.target, compression, baseOffset = rdataStartOffset)
                val bytes = rdataBuf.toByteArray()
                require(bytes.size <= 0xFFFF) { "SRV RDATA too large: ${bytes.size}" }
                writeU16(out, bytes.size)
                out.write(bytes)
            }
            is DnsRdata.Txt -> {
                val rdataBuf = ByteArrayOutputStream(128)
                if (rdata.entries.isEmpty()) {
                    // RFC 6763 §6.1: an empty TXT record MUST contain a single zero byte.
                    rdataBuf.write(0)
                } else {
                    for (entry in rdata.entries) {
                        require(entry.size <= MAX_TXT_STRING_BYTES) {
                            "TXT string exceeds 255 bytes: ${entry.size}"
                        }
                        rdataBuf.write(entry.size)
                        rdataBuf.write(entry)
                    }
                }
                val bytes = rdataBuf.toByteArray()
                require(bytes.size <= 0xFFFF) { "TXT RDATA too large: ${bytes.size}" }
                writeU16(out, bytes.size)
                out.write(bytes)
            }
            is DnsRdata.Raw -> {
                require(rdata.bytes.size <= 0xFFFF) { "Raw RDATA too large: ${rdata.bytes.size}" }
                writeU16(out, rdata.bytes.size)
                out.write(rdata.bytes)
            }
        }
    }

    private fun writeName(
        out: ByteArrayOutputStream,
        name: DnsName,
        compression: HashMap<List<String>, Int>,
        baseOffset: Int = 0,
    ) {
        if (name.labels.isEmpty()) {
            out.write(0)
            return
        }
        val encodedLabels = ArrayList<ByteArray>(name.labels.size)
        var totalWireBytes = 1 // terminating root 0x00
        for (label in name.labels) {
            val bytes = label.toByteArray(Charsets.UTF_8)
            require(bytes.size in 1..MAX_LABEL_BYTES) {
                "DNS label UTF-8 length must be 1..63 bytes (was ${bytes.size})"
            }
            totalWireBytes += 1 + bytes.size
            encodedLabels.add(bytes)
        }
        require(totalWireBytes <= MAX_WIRE_NAME_BYTES) {
            "DNS name wire length exceeds 255 bytes ($totalWireBytes)"
        }

        for (i in name.labels.indices) {
            val suffix = name.labels.subList(i, name.labels.size)
            val existingOffset = compression[suffix]
            if (existingOffset != null && existingOffset <= MAX_POINTER_OFFSET) {
                writeU16(out, 0xC000 or existingOffset)
                return
            }
            val currentOffset = baseOffset + out.size()
            if (currentOffset <= MAX_POINTER_OFFSET && !compression.containsKey(suffix)) {
                compression[suffix.toList()] = currentOffset
            }
            val labelBytes = encodedLabels[i]
            out.write(labelBytes.size)
            out.write(labelBytes)
        }
        out.write(0)
    }

    private class DecodedName(val name: DnsName, val nextOffset: Int)

    private class DecodedRecords(val records: List<DnsRecord>, val nextOffset: Int)

    private fun readRecords(
        packet: ByteArray,
        length: Int,
        startOffset: Int,
        count: Int,
    ): DecodedRecords? {
        var pos = startOffset
        val records = ArrayList<DnsRecord>(count)
        for (i in 0 until count) {
            val decodedName = decodeName(packet, length, pos) ?: return null
            pos = decodedName.nextOffset
            if (pos + 10 > length) return null
            val type = readU16(packet, pos)
            val rawClass = readU16(packet, pos + 2)
            val ttl = readU32(packet, pos + 4)
            val rdLength = readU16(packet, pos + 8)
            pos += 10
            val rdataStart = pos
            val rdataEnd = rdataStart + rdLength
            if (rdataEnd > length) return null

            val rdata = decodeRdata(packet, length, type, rdataStart, rdataEnd) ?: return null
            val rClass = if (type == TYPE_OPT) rawClass else rawClass and CLASS_MASK
            val cacheFlush = if (type == TYPE_OPT) false else (rawClass and CLASS_HIGH_BIT) != 0
            records.add(
                DnsRecord(
                    name = decodedName.name,
                    type = type,
                    rClass = rClass,
                    cacheFlush = cacheFlush,
                    ttl = ttl,
                    rdata = rdata,
                ),
            )
            pos = rdataEnd
        }
        return DecodedRecords(records, pos)
    }

    private fun decodeRdata(
        packet: ByteArray,
        length: Int,
        type: Int,
        rdataStart: Int,
        rdataEnd: Int,
    ): DnsRdata? {
        val rdLength = rdataEnd - rdataStart
        return when (type) {
            TYPE_A -> {
                if (rdLength != 4) return null
                val addrBytes = packet.copyOfRange(rdataStart, rdataEnd)
                val inet = InetAddress.getByAddress(addrBytes) as? Inet4Address ?: return null
                DnsRdata.A(inet)
            }
            TYPE_AAAA -> {
                if (rdLength != 16) return null
                val addrBytes = packet.copyOfRange(rdataStart, rdataEnd)
                val inet = InetAddress.getByAddress(addrBytes) as? Inet6Address ?: return null
                DnsRdata.Aaaa(inet)
            }
            TYPE_PTR -> {
                if (rdLength == 0) return null
                val target = decodeName(packet, length, rdataStart) ?: return null
                if (target.nextOffset != rdataEnd) return null
                DnsRdata.Ptr(target.name)
            }
            TYPE_SRV -> {
                if (rdLength < 7) return null // priority(2) + weight(2) + port(2) + at least 1-byte name
                val priority = readU16(packet, rdataStart)
                val weight = readU16(packet, rdataStart + 2)
                val port = readU16(packet, rdataStart + 4)
                val target = decodeName(packet, length, rdataStart + 6) ?: return null
                if (target.nextOffset != rdataEnd) return null
                DnsRdata.Srv(priority, weight, port, target.name)
            }
            TYPE_TXT -> {
                val entries = ArrayList<ByteArray>()
                var p = rdataStart
                while (p < rdataEnd) {
                    val strLen = packet[p].toInt() and 0xFF
                    p += 1
                    if (p + strLen > rdataEnd) return null
                    if (strLen > 0) {
                        entries.add(packet.copyOfRange(p, p + strLen))
                    }
                    p += strLen
                }
                DnsRdata.Txt(entries)
            }
            else -> DnsRdata.Raw(packet.copyOfRange(rdataStart, rdataEnd))
        }
    }

    private fun decodeName(packet: ByteArray, length: Int, startOffset: Int): DecodedName? {
        val labels = ArrayList<String>()
        var pos = startOffset
        var endOffset = -1
        var jumps = 0
        var totalWireBytes = 0
        var visitedPointers: HashSet<Int>? = null

        while (true) {
            if (pos >= length) return null
            val lenByte = packet[pos].toInt() and 0xFF
            val tag = lenByte and 0xC0
            when (tag) {
                0xC0 -> {
                    if (pos + 1 >= length) return null
                    val ptr = ((lenByte and 0x3F) shl 8) or (packet[pos + 1].toInt() and 0xFF)
                    if (ptr < HEADER_SIZE || ptr >= length) return null
                    jumps += 1
                    if (jumps > MAX_POINTER_JUMPS) return null
                    val visited = visitedPointers ?: HashSet<Int>().also {
                        it.add(startOffset)
                        visitedPointers = it
                    }
                    // Guard against self-pointers, jumps back to startOffset, and multi-hop cycles.
                    if (ptr == pos || !visited.add(ptr)) return null
                    visited.add(pos)
                    if (endOffset == -1) {
                        endOffset = pos + 2
                    }
                    pos = ptr
                }
                0x00 -> {
                    if (lenByte == 0) {
                        totalWireBytes += 1
                        if (totalWireBytes > MAX_WIRE_NAME_BYTES) return null
                        val next = if (endOffset == -1) pos + 1 else endOffset
                        return DecodedName(DnsName(labels), next)
                    }
                    totalWireBytes += 1 + lenByte
                    if (totalWireBytes + 1 > MAX_WIRE_NAME_BYTES) return null
                    val labelStart = pos + 1
                    val labelEnd = labelStart + lenByte
                    if (labelEnd > length) return null
                    labels.add(String(packet, labelStart, lenByte, Charsets.UTF_8))
                    pos = labelEnd
                }
                else -> return null // Reserved label types (0x40 / 0x80) are invalid in mDNS.
            }
        }
    }

    private fun writeU16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeU32(out: ByteArrayOutputStream, value: Long) {
        out.write(((value ushr 24) and 0xFFL).toInt())
        out.write(((value ushr 16) and 0xFFL).toInt())
        out.write(((value ushr 8) and 0xFFL).toInt())
        out.write((value and 0xFFL).toInt())
    }

    private fun readU16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun readU32(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toInt() and 0xFF).toLong() shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF).toLong() shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF).toLong() shl 8) or
            (bytes[offset + 3].toInt() and 0xFF).toLong()
}

/**
 * Immutable set of DNS-SD / mDNS records owned by a running CarPlay responder instance, plus
 * pure builders for announcements, goodbyes, browse queries, and targeted query responses.
 */
class PublishedServiceRecords private constructor(
    val serviceTypeName: DnsName,
    val instanceName: DnsName,
    val hostName: DnsName,
    val metaPtr: DnsRecord,
    val servicePtr: DnsRecord,
    val srvRecord: DnsRecord,
    val txtRecord: DnsRecord,
    val ipv4Records: List<DnsRecord>,
    val ipv6Records: List<DnsRecord>,
) {
    val allAddressRecords: List<DnsRecord> = ipv4Records + ipv6Records

    fun buildAnnouncementMessage(): DnsMessage = DnsMessage(
        id = 0,
        flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
        answers = buildList {
            add(metaPtr)
            add(servicePtr)
            add(srvRecord)
            add(txtRecord)
            addAll(allAddressRecords)
        },
    )

    fun buildGoodbyeMessage(): DnsMessage = DnsMessage(
        id = 0,
        flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
        answers = buildList {
            add(servicePtr.copy(ttl = 0L, cacheFlush = false))
            add(srvRecord.copy(ttl = 0L, cacheFlush = false))
            add(txtRecord.copy(ttl = 0L, cacheFlush = false))
            for (addr in allAddressRecords) {
                add(addr.copy(ttl = 0L, cacheFlush = false))
            }
        },
    )

    /**
     * Evaluates an incoming DNS query against owned records and builds multicast (QM) and/or
     * unicast (QU / legacy unicast) responses with RFC 6762 §7.1 known-answer suppression.
     */
    fun buildQueryResponses(
        query: DnsMessage,
        legacyUnicast: Boolean = false,
    ): QueryResponsePlan {
        if (query.isResponse || query.opcode != 0 || query.rcode != 0 || query.questions.isEmpty()) {
            return QueryResponsePlan()
        }

        if (legacyUnicast) {
            val matchedQuestions = ArrayList<DnsQuestion>()
            val answers = ArrayList<DnsRecord>()
            val additional = ArrayList<DnsRecord>()
            for (q in query.questions) {
                val match = matchQuestion(q)
                if (match.answers.isNotEmpty()) {
                    matchedQuestions.add(q.copy(unicastResponse = false))
                    addUnique(answers, match.answers)
                    addUnique(additional, match.additional)
                }
            }
            if (answers.isEmpty()) return QueryResponsePlan()
            val cleanAdditional = filterOutAlreadyPresent(additional, answers)
            return QueryResponsePlan(
                unicastResponse = DnsMessage(
                    id = query.id,
                    flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
                    questions = matchedQuestions,
                    answers = answers.map(::toLegacyUnicastRecord),
                    additional = cleanAdditional.map(::toLegacyUnicastRecord),
                ),
            )
        }

        val qmAnswers = ArrayList<DnsRecord>()
        val qmAdditional = ArrayList<DnsRecord>()
        val quAnswers = ArrayList<DnsRecord>()
        val quAdditional = ArrayList<DnsRecord>()

        for (q in query.questions) {
            val match = matchQuestion(q)
            if (match.answers.isEmpty()) continue
            val unsuppressed = match.answers.filterNot { candidate ->
                isSuppressedByKnownAnswers(candidate, query.answers)
            }
            if (unsuppressed.isEmpty()) continue
            if (q.unicastResponse) {
                addUnique(quAnswers, unsuppressed)
                addUnique(quAdditional, match.additional)
            } else {
                addUnique(qmAnswers, unsuppressed)
                addUnique(qmAdditional, match.additional)
            }
        }

        val multicast = if (qmAnswers.isEmpty()) {
            null
        } else {
            DnsMessage(
                id = 0,
                flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
                answers = qmAnswers,
                additional = filterOutAlreadyPresent(qmAdditional, qmAnswers),
            )
        }
        val unicast = if (quAnswers.isEmpty()) {
            null
        } else {
            DnsMessage(
                id = 0,
                flags = Rfc6762DnsCodec.RESPONSE_FLAGS,
                answers = quAnswers,
                additional = filterOutAlreadyPresent(quAdditional, quAnswers),
            )
        }
        return QueryResponsePlan(multicastResponse = multicast, unicastResponse = unicast)
    }

    private class QuestionMatch(
        val answers: List<DnsRecord> = emptyList(),
        val additional: List<DnsRecord> = emptyList(),
    )

    private fun matchQuestion(q: DnsQuestion): QuestionMatch {
        if (q.qClass != Rfc6762DnsCodec.CLASS_IN && q.qClass != Rfc6762DnsCodec.CLASS_ANY) {
            return QuestionMatch()
        }
        return when {
            q.name.equalsIgnoreCase(Rfc6762DnsCodec.SERVICES_META_QUERY_NAME) -> {
                if (q.qType == Rfc6762DnsCodec.TYPE_PTR || q.qType == Rfc6762DnsCodec.TYPE_ANY) {
                    QuestionMatch(answers = listOf(metaPtr))
                } else {
                    QuestionMatch()
                }
            }
            q.name.equalsIgnoreCase(serviceTypeName) -> {
                if (q.qType == Rfc6762DnsCodec.TYPE_PTR || q.qType == Rfc6762DnsCodec.TYPE_ANY) {
                    // RFC 6763 §12.1: attach SRV + TXT + A/AAAA so iOS resolves in one round-trip.
                    QuestionMatch(
                        answers = listOf(servicePtr),
                        additional = listOf(srvRecord, txtRecord) + allAddressRecords,
                    )
                } else {
                    QuestionMatch()
                }
            }
            q.name.equalsIgnoreCase(instanceName) -> when (q.qType) {
                Rfc6762DnsCodec.TYPE_SRV -> QuestionMatch(
                    answers = listOf(srvRecord),
                    additional = allAddressRecords,
                )
                Rfc6762DnsCodec.TYPE_TXT -> QuestionMatch(answers = listOf(txtRecord))
                Rfc6762DnsCodec.TYPE_ANY -> QuestionMatch(
                    answers = listOf(srvRecord, txtRecord),
                    additional = allAddressRecords,
                )
                else -> QuestionMatch()
            }
            q.name.equalsIgnoreCase(hostName) -> when (q.qType) {
                Rfc6762DnsCodec.TYPE_A -> QuestionMatch(
                    answers = ipv4Records,
                    additional = ipv6Records,
                )
                Rfc6762DnsCodec.TYPE_AAAA -> QuestionMatch(
                    answers = ipv6Records,
                    additional = ipv4Records,
                )
                Rfc6762DnsCodec.TYPE_ANY -> QuestionMatch(answers = allAddressRecords)
                else -> QuestionMatch()
            }
            else -> QuestionMatch()
        }
    }

    private fun isSuppressedByKnownAnswers(
        candidate: DnsRecord,
        knownAnswers: List<DnsRecord>,
    ): Boolean {
        if (knownAnswers.isEmpty()) return false
        val halfTtl = candidate.ttl / 2L
        for (known in knownAnswers) {
            if (known.sameRrIdentity(candidate) && known.ttl >= halfTtl) {
                return true
            }
        }
        return false
    }

    private fun toLegacyUnicastRecord(record: DnsRecord): DnsRecord = record.copy(
        cacheFlush = false,
        ttl = minOf(record.ttl, Rfc6762DnsCodec.LEGACY_UNICAST_MAX_TTL_SECONDS),
    )

    private fun addUnique(target: MutableList<DnsRecord>, candidates: List<DnsRecord>) {
        for (candidate in candidates) {
            var exists = false
            for (existing in target) {
                if (existing.sameRrIdentity(candidate)) {
                    exists = true
                    break
                }
            }
            if (!exists) target.add(candidate)
        }
    }

    private fun filterOutAlreadyPresent(
        candidates: List<DnsRecord>,
        present: List<DnsRecord>,
    ): List<DnsRecord> {
        val result = ArrayList<DnsRecord>(candidates.size)
        for (candidate in candidates) {
            var duplicated = false
            for (existing in present) {
                if (existing.sameRrIdentity(candidate)) {
                    duplicated = true
                    break
                }
            }
            if (!duplicated) result.add(candidate)
        }
        return result
    }

    companion object {
        fun fromRequest(request: CarPlayMdnsRequest): PublishedServiceRecords {
            require(request.port in 1..65535) { "mDNS service port must be in 1..65535 (was ${request.port})" }
            require(request.advertisedAddresses.isNotEmpty()) {
                "mDNS responder requires at least one advertised address"
            }

            val serviceTypeName = DnsName.localServiceType(request.serviceType)
            val instanceName = DnsName.serviceInstance(request.serviceName, serviceTypeName)
            val hostName = DnsName.localHost(request.hostName)

            val metaPtr = DnsRecord(
                name = Rfc6762DnsCodec.SERVICES_META_QUERY_NAME,
                type = Rfc6762DnsCodec.TYPE_PTR,
                cacheFlush = false,
                ttl = Rfc6762DnsCodec.DEFAULT_PTR_TXT_TTL_SECONDS,
                rdata = DnsRdata.Ptr(serviceTypeName),
            )
            val servicePtr = DnsRecord(
                name = serviceTypeName,
                type = Rfc6762DnsCodec.TYPE_PTR,
                cacheFlush = false,
                ttl = Rfc6762DnsCodec.DEFAULT_PTR_TXT_TTL_SECONDS,
                rdata = DnsRdata.Ptr(instanceName),
            )
            val srvRecord = DnsRecord(
                name = instanceName,
                type = Rfc6762DnsCodec.TYPE_SRV,
                cacheFlush = true,
                ttl = Rfc6762DnsCodec.DEFAULT_HOST_SRV_TTL_SECONDS,
                rdata = DnsRdata.Srv(
                    priority = 0,
                    weight = 0,
                    port = request.port,
                    target = hostName,
                ),
            )
            val txtRecord = DnsRecord(
                name = instanceName,
                type = Rfc6762DnsCodec.TYPE_TXT,
                cacheFlush = true,
                ttl = Rfc6762DnsCodec.DEFAULT_PTR_TXT_TTL_SECONDS,
                rdata = DnsRdata.Txt.fromMap(request.txtRecords),
            )

            val ipv4 = ArrayList<DnsRecord>()
            val ipv6 = ArrayList<DnsRecord>()
            val seenAddresses = HashSet<InetAddress>()
            for (address in request.advertisedAddresses) {
                if (!seenAddresses.add(address)) continue
                when (address) {
                    is Inet4Address -> ipv4.add(
                        DnsRecord(
                            name = hostName,
                            type = Rfc6762DnsCodec.TYPE_A,
                            cacheFlush = true,
                            ttl = Rfc6762DnsCodec.DEFAULT_HOST_SRV_TTL_SECONDS,
                            rdata = DnsRdata.A(address),
                        ),
                    )
                    is Inet6Address -> ipv6.add(
                        DnsRecord(
                            name = hostName,
                            type = Rfc6762DnsCodec.TYPE_AAAA,
                            cacheFlush = true,
                            ttl = Rfc6762DnsCodec.DEFAULT_HOST_SRV_TTL_SECONDS,
                            rdata = DnsRdata.Aaaa(address),
                        ),
                    )
                }
            }
            require(ipv4.isNotEmpty() || ipv6.isNotEmpty()) {
                "mDNS responder requires at least one IPv4 or IPv6 advertised address"
            }

            return PublishedServiceRecords(
                serviceTypeName = serviceTypeName,
                instanceName = instanceName,
                hostName = hostName,
                metaPtr = metaPtr,
                servicePtr = servicePtr,
                srvRecord = srvRecord,
                txtRecord = txtRecord,
                ipv4Records = ipv4,
                ipv6Records = ipv6,
            )
        }

        fun buildBrowseQueryMessage(
            browseServiceType: DnsName,
            unicastResponse: Boolean = false,
        ): DnsMessage = DnsMessage(
            id = 0,
            flags = Rfc6762DnsCodec.QUERY_FLAGS,
            questions = listOf(
                DnsQuestion(
                    name = browseServiceType,
                    qType = Rfc6762DnsCodec.TYPE_PTR,
                    qClass = Rfc6762DnsCodec.CLASS_IN,
                    unicastResponse = unicastResponse,
                ),
            ),
        )

        fun buildInstanceResolveQueryMessage(
            instanceName: DnsName,
            unicastResponse: Boolean = false,
        ): DnsMessage = DnsMessage(
            id = 0,
            flags = Rfc6762DnsCodec.QUERY_FLAGS,
            questions = listOf(
                DnsQuestion(
                    name = instanceName,
                    qType = Rfc6762DnsCodec.TYPE_SRV,
                    qClass = Rfc6762DnsCodec.CLASS_IN,
                    unicastResponse = unicastResponse,
                ),
                DnsQuestion(
                    name = instanceName,
                    qType = Rfc6762DnsCodec.TYPE_TXT,
                    qClass = Rfc6762DnsCodec.CLASS_IN,
                    unicastResponse = unicastResponse,
                ),
            ),
        )

        fun buildHostAddressQueryMessage(
            hostName: DnsName,
            queryIpv4: Boolean,
            queryIpv6: Boolean,
            unicastResponse: Boolean = false,
        ): DnsMessage {
            val questions = ArrayList<DnsQuestion>(2)
            if (queryIpv4) {
                questions.add(DnsQuestion(hostName, Rfc6762DnsCodec.TYPE_A, Rfc6762DnsCodec.CLASS_IN, unicastResponse))
            }
            if (queryIpv6) {
                questions.add(DnsQuestion(hostName, Rfc6762DnsCodec.TYPE_AAAA, Rfc6762DnsCodec.CLASS_IN, unicastResponse))
            }
            return DnsMessage(
                id = 0,
                flags = Rfc6762DnsCodec.QUERY_FLAGS,
                questions = questions,
            )
        }
    }
}
