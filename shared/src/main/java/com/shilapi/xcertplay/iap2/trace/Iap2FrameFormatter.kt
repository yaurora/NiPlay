package com.shilapi.xcertplay.iap2.trace

import com.shilapi.xcertplay.iap2.catalog.Iap2Endpoints
import com.shilapi.xcertplay.iap2.catalog.Iap2FieldSpec
import com.shilapi.xcertplay.iap2.catalog.Iap2WireType
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.iap2.wire.Iap2Parameter
import com.shilapi.xcertplay.iap2.wire.Iap2ParameterList
import com.shilapi.xcertplay.iap2.wire.Iap2ProtocolException
import com.shilapi.xcertplay.iap2.wire.Iap2WireCodec

enum class Iap2TraceDirection(val label: String) {
    TX("TX"),
    RX("RX"),
}

/**
 * Human-readable rendering for the on-device iAP2 trace.
 *
 * Known endpoints use their field names and wire types. Unknown/medium-confidence endpoints still
 * show ordered parameter IDs and safe scalar/string/byte summaries, so no frame is invisible just
 * because it has not received a strict schema yet.
 */
object Iap2FrameFormatter {
    private const val MAX_PARAMETERS = 80
    private const val MAX_STRING_CHARS = 240
    private const val MAX_HEX_BYTES = 24

    fun format(
        direction: Iap2TraceDirection,
        context: String,
        frame: Iap2Frame,
    ): String {
        val endpoint = Iap2Endpoints.byId(frame.messageId)
        val encoded = frame.encodedFrame()
        val parameters = try {
            Iap2ParameterList.parse(frame.payload)
        } catch (_: Iap2ProtocolException) {
            null
        }
        val lines = ArrayList<String>()
        var redactedFieldCount = 0
        if (parameters == null) {
            lines += "  body=malformed TLV"
        } else {
            redactedFieldCount = appendParameters(
                messageId = frame.messageId,
                parentId = null,
                parameters = parameters,
                specs = endpoint?.fields.orEmpty(),
                depth = 1,
                lines = lines,
            )
        }
        val redactRawBody = redactedFieldCount > 0 || shouldRedactRawBody(frame.messageId, parameters)
        lines += if (redactRawBody) {
            "  raw-body=<redacted ${frame.payload.size} B>"
        } else {
            "  raw-body=${hexPreview(frame.payload)}"
        }

        val endpointText = endpoint?.let { " ${it.name}" }.orEmpty()
        return buildString {
            append("IAP2 ")
            append(direction.label)
            append(" [")
            append(context)
            append("] 0x")
            append(frame.messageId.toString(16).padStart(4, '0'))
            append(endpointText)
            append(" frame=")
            append(encoded.size)
            append("B body=")
            append(if (parameters == null) "malformed" else "${parameters.size} params")
            lines.forEach { line ->
                append('\n')
                append(line)
            }
        }
    }

    fun formatFailure(
        direction: Iap2TraceDirection,
        context: String,
        messageId: Int?,
        failure: Throwable,
    ): String = buildString {
        append("IAP2 ")
        append(direction.label)
        append(" [")
        append(context)
        append(']')
        messageId?.let {
            append(" 0x")
            append(it.toString(16).padStart(4, '0'))
            append(Iap2Endpoints.byId(it)?.let { endpoint -> " ${endpoint.name}" }.orEmpty())
        }
        append(" FAILED: ")
        append(failure.message ?: failure.javaClass.simpleName)
    }

    private fun appendParameters(
        messageId: Int,
        parentId: Int?,
        parameters: Iap2ParameterList,
        specs: List<Iap2FieldSpec>,
        depth: Int,
        lines: MutableList<String>,
    ): Int {
        var redactedCount = 0
        val fields = specs.associateBy(Iap2FieldSpec::id)
        parameters.asList().take(MAX_PARAMETERS).forEach { parameter ->
            val field = fields[parameter.id]
            val name = field?.name ?: "param"
            val value = if (isSensitiveCredentialField(messageId, parentId, parameter.id)) {
                redactedCount++
                "<redacted>"
            } else if (field == null) {
                formatOpaque(parameter.payload)
            } else {
                val (formatted, nestedRedacted) = formatKnown(messageId, parameter.id, parameter.payload, field, depth)
                redactedCount += nestedRedacted
                formatted
            }
            lines += "${indent(depth)}[${parameter.id}] $name: $value"
        }
        if (parameters.size > MAX_PARAMETERS) {
            lines += "${indent(depth)}... ${parameters.size - MAX_PARAMETERS} more parameters"
        }
        return redactedCount
    }

    private fun formatKnown(
        messageId: Int,
        parameterId: Int,
        payload: ByteArray,
        spec: Iap2FieldSpec,
        depth: Int,
    ): Pair<String, Int> = try {
        when (spec.type) {
            Iap2WireType.VOID -> (if (payload.isEmpty()) "void" else "void? ${hexPreview(payload)}") to 0
            Iap2WireType.U8 -> scalar("u8", payload, 1, Iap2WireCodec.readU8(payload)) to 0
            Iap2WireType.I8 -> scalar("i8", payload, 1, Iap2WireCodec.readI8(payload)) to 0
            Iap2WireType.U16 -> scalar("u16", payload, 2, Iap2WireCodec.readU16(payload)) to 0
            Iap2WireType.I16 -> scalar("i16", payload, 2, Iap2WireCodec.readI16(payload)) to 0
            Iap2WireType.U32 -> scalar("u32", payload, 4, Iap2WireCodec.readU32(payload)) to 0
            Iap2WireType.I32 -> scalar("i32", payload, 4, Iap2WireCodec.readI32(payload)) to 0
            Iap2WireType.U64 -> scalar("u64", payload, 8, Iap2WireCodec.readU64(payload)) to 0
            Iap2WireType.U16_LIST -> Iap2WireCodec.readU16List(payload)
                .joinToString(prefix = "[", postfix = "]") { "0x${it.toString(16).padStart(4, '0')}" } to 0
            Iap2WireType.BYTES -> bytes(payload) to 0
            Iap2WireType.STRING -> quote(truncate(Iap2WireCodec.readString(payload))) to 0
            Iap2WireType.STRING_LIST -> Iap2WireCodec.readStrings(payload)
                .joinToString(prefix = "[", postfix = "]") { quote(truncate(it)) } to 0
            Iap2WireType.GROUP -> {
                val nested = Iap2ParameterList.parse(payload)
                val nestedLines = ArrayList<String>()
                val nestedRedacted = appendParameters(
                    messageId = messageId,
                    parentId = parameterId,
                    parameters = nested,
                    specs = spec.children,
                    depth = depth + 1,
                    lines = nestedLines,
                )
                val groupText = if (nestedLines.isEmpty()) {
                    "{}"
                } else {
                    nestedLines.joinToString("\n", prefix = "{\n", postfix = "\n${indent(depth)}}")
                }
                groupText to nestedRedacted
            }
            Iap2WireType.OPAQUE -> formatOpaque(payload) to 0
        }
    } catch (_: Exception) {
        val unparseableSensitiveGroup =
            messageId == Iap2Endpoints.CARPLAY_START_SESSION.id && parameterId == 1
        if (unparseableSensitiveGroup) {
            "<redacted>" to 1
        } else {
            formatOpaque(payload) to 0
        }
    }

    private fun isSensitiveCredentialField(
        messageId: Int,
        parentId: Int?,
        parameterId: Int,
    ): Boolean = when (messageId) {
        Iap2Endpoints.WIFI_INFORMATION.id -> parentId == null && parameterId == 3
        Iap2Endpoints.ACCESSORY_WIFI_CONFIGURATION.id -> parentId == null && parameterId == 2
        Iap2Endpoints.CARPLAY_START_SESSION.id -> parentId == 1 && parameterId == 1
        else -> false
    }

    private fun shouldRedactRawBody(messageId: Int, parameters: Iap2ParameterList?): Boolean = when (messageId) {
        Iap2Endpoints.WIFI_INFORMATION.id -> true
        Iap2Endpoints.ACCESSORY_WIFI_CONFIGURATION.id -> true
        Iap2Endpoints.CARPLAY_START_SESSION.id -> parameters == null || parameters.first(1) != null
        else -> false
    }

    private fun formatOpaque(payload: ByteArray): String {
        if (payload.isEmpty()) return "void"
        readableString(payload)?.let { return quote(truncate(it)) }
        return when (payload.size) {
            1 -> "u8=${u8(payload[0])} (0x${hexPreview(payload)})"
            2 -> "u16=${Iap2WireCodec.readU16(payload)} (0x${hexPreview(payload)})"
            4 -> "u32=${Iap2WireCodec.readU32(payload)} (0x${hexPreview(payload)})"
            8 -> "u64=${Iap2WireCodec.readU64(payload)} (0x${hexPreview(payload)})"
            else -> bytes(payload)
        }
    }

    private fun scalar(
        name: String,
        payload: ByteArray,
        size: Int,
        value: Number,
    ): String {
        require(payload.size == size) { "expected $size bytes" }
        return "$name=$value (0x${hexPreview(payload)})"
    }

    private fun bytes(payload: ByteArray): String =
        "bytes=${payload.size} [${hexPreview(payload)}]"

    private fun readableString(payload: ByteArray): String? {
        if (payload.isEmpty() || payload.last() != 0.toByte()) return null
        val content = payload.copyOf(payload.size - 1)
        if (content.any { byte ->
                val value = byte.toInt() and 0xff
                value < 0x20 && value != 0x09
            }
        ) {
            return null
        }
        val decoded = content.decodeToString()
        if (decoded.contains('\uFFFD')) return null
        return decoded
    }

    private fun quote(value: String): String =
        "\"" + value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", "\\r")
            .replace("\n", "\\n")
            .replace("\t", "\\t") + "\""

    private fun truncate(value: String): String =
        if (value.length <= MAX_STRING_CHARS) value
        else value.take(MAX_STRING_CHARS) + "..."

    private fun hexPreview(payload: ByteArray): String {
        if (payload.isEmpty()) return "<empty>"
        val shown = payload.take(MAX_HEX_BYTES).joinToString(" ") {
            "%02x".format(it.toInt() and 0xff)
        }
        return if (payload.size <= MAX_HEX_BYTES) shown else "$shown ... (+${payload.size - MAX_HEX_BYTES}B)"
    }

    private fun u8(value: Byte): Int = value.toInt() and 0xff

    private fun indent(depth: Int): String = "  ".repeat(depth)
}
