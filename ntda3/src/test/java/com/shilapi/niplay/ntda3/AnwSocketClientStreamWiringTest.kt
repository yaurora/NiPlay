package com.shilapi.niplay.ntda3

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Structure nail for the stream wiring: `AnwSocketClient.stream()` must hand the
 * vendor-link seam the client's own readiness truth (`inboundLink.isReady` — becomes true
 * only after the vendor connect-status or the listen first frame) and route every vendor
 * call through `::vendorCall`, the timed binder funnel. Swapping either for a constant
 * (`{ true }`) or a direct call would compile and pass every seam test while silently
 * writing to a not-ready link or wedging the connect() caller on a hung binder transact.
 *
 * AnwSocketClient cannot be instantiated in a unit test (it builds DexClassLoaders over
 * /system paths and binds the AnwSdkService), so this pins the construction site textually,
 * alongside the parcel wire test in IAnwSPPDataCallBackStubWireTest.
 */
class AnwSocketClientStreamWiringTest {

    @Test
    fun streamWiringPassesTheClientReadinessTruth() {
        val source = anwSocketClientSource()

        assertTrue(
            "stream() must pass inboundLink.isReady, never a constant: readiness is the " +
                "vendor truth (connect status 1 / listen first frame), and writing before it " +
                "would violate the no-byte-before-ready contract",
            source.contains("isReady = { inboundLink.isReady }"),
        )
    }

    @Test
    fun streamWiringRoutesVendorCallsThroughTheTimedBinderFunnel() {
        val source = anwSocketClientSource()

        assertTrue(
            "stream() must pass ::vendorCall so every vendor write goes through the timed " +
                "binder funnel (anwInvoke); a direct reflective call could wedge the writer " +
                "on a hung vendor transact",
            source.contains("vendorInvoke = ::vendorCall"),
        )
    }

    /**
     * Secondary guard only: the content, bound and redaction of these lines are behaviour-tested
     * (AnwDiagnosticsTest, AnwConnectionPolicyTest, AnwVendorLinkTest, the callback wiring tests).
     * This class cannot be constructed in a unit test, so the remaining wiring is pinned here.
     */
    @Test
    fun anwEvidenceStaysWiredToTheBoundedLogcatSink() {
        val source = anwSocketClientSource()

        assertTrue("each driver attempt must start a fresh evidence budget",
            source.contains("diagnostics.beginAttempt()"))
        assertTrue("each route attempt must reach the bounded log",
            source.contains("onRoute = diagnostics::emit"))
        assertTrue("each ladder segment must reach the bounded log",
            source.contains("onSegment = diagnostics::emit"))
        assertTrue("the ready outcome must reach the bounded log",
            source.contains("diagnostics.emit(AnwDiagnostics.ready("))
        assertTrue("callback registration must be recorded",
            source.contains("AnwRegistryAction.REGISTER, elapsedSinceStart()"))
        assertTrue("callback unregistration must be recorded",
            source.contains("AnwRegistryAction.UNREGISTER, elapsedSinceStart()"))
        assertTrue("the first accepted frame must be recorded",
            source.contains("diagnostics.emit(AnwDiagnostics.firstFrame(family, index, bytes.size, elapsedMs))"))
        assertTrue("owned-index cleanup must be recorded",
            source.contains("onDiagnostic = diagnostics::emit, elapsedMillis = ::elapsedSinceStart"))
        assertTrue("the attempt's log must be closed so a suppression summary is not lost",
            source.contains("diagnostics.close()"))
    }

    private fun anwSocketClientSource(): String {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(4) {
            val candidate = File(dir, "src/main/java/com/shilapi/niplay/ntda3/AnwSocketClient.kt")
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile ?: return@repeat
        }
        throw AssertionError("AnwSocketClient.kt not found from ${System.getProperty("user.dir")}")
    }
}
