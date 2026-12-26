package com.shilapi.xcertplay

import android.content.Context
import com.shilapi.xcertplay.orchestration.WirelessBringupTimings

/** Only the latest received boot event, launch result, and redacted wireless timing summary; no Intent extras or device identifiers. */
internal object StartupDiagnosticSnapshot {
    private const val PREFS = "diplay_startup_diagnostics"

    fun received(context: Context, launchEnabled: Boolean) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong("receivedAt", System.currentTimeMillis())
                .putBoolean("launchEnabled", launchEnabled)
                .putString("launchResult", if (launchEnabled) "pending" else "disabled")
                .remove("failureClass").apply()
        }
    }

    fun launchResult(context: Context, failure: RuntimeException? = null) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("launchResult", if (failure == null) "startActivity-returned" else "failed")
                .putString("failureClass", failure?.javaClass?.simpleName?.take(80)
                    ?.replace(Regex("[^A-Za-z0-9_$]"), "?")).apply()
        }
    }

    fun recordWirelessTiming(context: Context, summary: String) {
        if (!summary.startsWith("${WirelessBringupTimings.DIAGNOSTIC_PREFIX} ")) return
        val safe = DiagnosticRedactor.redact(summary) ?: return
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("wirelessTimingSummary", safe)
                .putLong("wirelessTimingAtEpochMs", System.currentTimeMillis())
                .apply()
        }
    }

    fun wirelessTimingReport(context: Context, liveSummary: String? = null): String = runCatching {
        val liveRedacted = liveSummary
            ?.takeIf { it.startsWith("${WirelessBringupTimings.DIAGNOSTIC_PREFIX} ") }
            ?.let(DiagnosticRedactor::redact)
        if (liveRedacted != null) return liveRedacted
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("wirelessTimingSummary", null)
            ?.takeIf { it.startsWith("${WirelessBringupTimings.DIAGNOSTIC_PREFIX} ") }
            ?.let(DiagnosticRedactor::redact)
        if (saved.isNullOrBlank()) {
            "Wireless bring-up timing: none recorded yet."
        } else {
            saved
        }
    }.getOrDefault("Wireless bring-up timing unavailable.")

    fun report(context: Context): String = runCatching {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val receivedAt = prefs.getLong("receivedAt", 0)
        if (receivedAt == 0L) {
            "Boot diagnostics received=false; no boot delivery has been recorded by this version."
        } else {
            "Boot diagnostics received=true receivedAtEpochMs=$receivedAt " +
                "launchEnabledAtBoot=${prefs.getBoolean("launchEnabled", false)} " +
                "launchResult=${prefs.getString("launchResult", "unknown")} " +
                "failureClass=${prefs.getString("failureClass", "none") ?: "none"}; " +
                "startActivity-returned does not prove the OEM displayed the app."
        }
    }.getOrDefault("Boot diagnostics unavailable.")
}
