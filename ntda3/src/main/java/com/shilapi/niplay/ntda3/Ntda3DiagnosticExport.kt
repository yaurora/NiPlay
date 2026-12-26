package com.shilapi.niplay.ntda3

import android.content.Context
import android.os.Build
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal object Ntda3DiagnosticExport {
    private val secret = Regex("(?i)(pass(word|phrase)?|token|private.?key|certificate|pair.?record|ssid|body=|payload=|hex=)")
    private val mac = Regex("(?i)(?<![0-9a-f])(?:[0-9a-f]{2}:){5}[0-9a-f]{2}(?![0-9a-f])")
    private val p2pSsid = Regex("(?i)DIRECT-[0-9a-zA-Z]{2}-[0-9a-zA-Z_-]+")
    private val identifier = Regex("(?i)\\b[0-9a-f]{24,}\\b|\\b[0-9a-f]{8}-[0-9a-f-]{27,}\\b|\\b[0-9a-f]{8}-[0-9a-f]{16}\\b")
    private val address = Regex("(?<![0-9])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![0-9])")
    private val namedDevice = Regex("(?i)(phone|device|peer|host)?name[=:]")
    private val ipv6 = Regex("(?i)(?:[0-9a-f]{1,4}:)*[0-9a-f]{0,4}::[0-9a-f:]*(?:%[a-z0-9_.-]+)?|(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}")

    private const val DIR_NAME = "diagnostic-reports"
    private const val PREFIX = "niplay-report-"
    private const val SUFFIX = ".txt"
    private const val MAX_KEEP = 8
    private const val MAX_LINE_CHARS = 700

    fun neverExported(line: String): Boolean =
        line.contains("TRACE ") || line.contains("PHONE ") || line.contains('\n') || line.contains('\r')

    fun redact(line: String): String? {
        if (neverExported(line)) return null
        if (secret.containsMatchIn(line) || namedDevice.containsMatchIn(line)) return null
        return line.replace(mac, "[address]")
            .replace(p2pSsid, "[wifi-direct-ssid]")
            .replace(identifier, "[identifier]")
            .replace(address, "[ip]")
            .replace(ipv6, "[ip]")
            .take(MAX_LINE_CHARS)
    }

    fun redactMultiline(text: String): String {
        val parts = text.split(Regex("\\r\\n|\\n|\\r"))
            .filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "[redacted]"
        return parts.joinToString("\n") { redact(it) ?: "[redacted]" }
    }

    fun formatReport(
        context: Context,
        status: CarPlayStatus?,
        sessionActive: Boolean,
        reachedStage: Int,
        firstFrame: String?,
        transport: CarPlayTransport,
        wirelessMode: WirelessHotspotMode,
        rawLines: List<String>,
        nowMillis: Long = System.currentTimeMillis(),
        otaSummary: String? = null,
        wirelessTimingSummary: String? = null,
    ): String {
        val report = Ntda3Diagnostics.report(
            context = context,
            status = status,
            sessionActive = sessionActive,
            reachedStage = reachedStage,
            firstFrame = firstFrame,
            transport = transport,
            wirelessMode = wirelessMode,
        )
        val utc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(nowMillis))
        return buildString {
            appendLine("NiPlay Diagnostic Report")
            appendLine("exported_utc=$utc")
            appendLine("version=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, build=${BuildConfig.GIT_BUILD_STAMP})")
            appendLine("android_sdk=${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE ?: "unknown"})")
            appendLine("device=${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("transport=${transport.name} mode=${wirelessMode.name} active=$sessionActive")
            if (!otaSummary.isNullOrBlank()) {
                appendLine(otaSummary)
            }
            appendLine()
            appendLine("[Stages]")
            report.stages.forEach { stage ->
                appendLine("- ${context.getString(stage.labelRes)}: ${context.getString(stage.state.labelRes)}")
            }
            appendLine()
            appendLine("[Last Failure]")
            appendLine(report.failure?.let(::redactMultiline) ?: "none")
            appendLine()
            appendLine("[First Frame]")
            appendLine(report.firstFrame?.let(::redactMultiline) ?: "none")
            appendLine()
            appendLine("[Wireless Timing]")
            appendLine(wirelessTimingSummary?.let(::redactMultiline) ?: "none")
            appendLine()
            appendLine("[Redacted Log]")
            val redacted = rawLines.mapNotNull(::redact)
            if (redacted.isEmpty()) {
                appendLine("(empty)")
            } else {
                redacted.forEach(::appendLine)
            }
        }
    }

    fun saveReport(
        context: Context,
        content: String,
        dirOverride: File? = null,
        nowMillis: Long = System.currentTimeMillis(),
    ): File {
        val directory = dirOverride
            ?: context.getExternalFilesDir(DIR_NAME)
            ?: File(context.filesDir, DIR_NAME)
        if (!directory.exists() && !directory.mkdirs()) {
            throw java.io.IOException("Failed to create report directory: ${directory.absolutePath}")
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(nowMillis))
        val target = File(directory, "$PREFIX$stamp$SUFFIX")
        target.writeText(content, Charsets.UTF_8)
        prune(directory)
        return target
    }

    private fun prune(directory: File) {
        val reports = directory.listFiles { file ->
            file.isFile && file.name.startsWith(PREFIX) && file.name.endsWith(SUFFIX)
        }?.sortedByDescending { it.lastModified() } ?: return
        if (reports.size <= MAX_KEEP) return
        reports.drop(MAX_KEEP).forEach { it.delete() }
    }
}
