package com.shilapi.xcertplay.orchestration

import com.shilapi.xcertplay.mfi.MfiAuthenticationClient
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.mfi.MfiDeviceScanner
import com.shilapi.xcertplay.mfi.MfiDiscoveryError
import com.shilapi.xcertplay.transport.I2cTransport
import java.io.Closeable
import java.io.IOException

/** Signals the normal, retryable state where the MFi address probe found no chip. */
internal class MfiCoprocessorNotFoundException(
    message: String = "No MFi authentication coprocessor responded to the device probe",
) : IOException(message)

/** An opened MFi coprocessor client plus the handle that releases its backing transport. */
class MfiSession(
    val client: MfiAuthenticator,
    private val closeable: Closeable?,
) : Closeable {
    override fun close() {
        closeable?.close()
    }
}

/** Runs the documented address probe and wraps the first responding MFi coprocessor. */
object MfiRuntime {
    /**
     * Scans the transport and reports one line per probed candidate address: "ok" for the chip
     * that answered, or the failure the last attempt produced for that address.
     */
    fun scan(
        transport: I2cTransport,
        onProbe: (address7Bit: Int, outcome: String) -> Unit = { _, _ -> },
    ): MfiAuthenticationClient {
        val discovery = MfiDeviceScanner(
            transport = transport,
            probeTimeoutMillis = MFI_STARTUP_PROBE_TIMEOUT_MILLIS,
        ).scan()
        val chip = discovery.chip
        discovery.failures
            .filter { failure -> failure.address7Bit != chip?.address7Bit }
            .forEach { failure -> onProbe(failure.address7Bit, failure.error.describe()) }
        chip?.let { onProbe(it.address7Bit, "ok") }
        val found = chip
            ?: throw MfiCoprocessorNotFoundException(
                "No MFi authentication coprocessor responded: " +
                    discovery.failures.joinToString { "0x${it.address7Bit.toString(16)}=${it.error}" },
            )
        return MfiAuthenticationClient(transport, found.address7Bit)
    }

    private const val MFI_STARTUP_PROBE_TIMEOUT_MILLIS = 15_000L
}

/** One-line, log-friendly summary of a probe failure; carries the transport's errno text. */
private fun MfiDiscoveryError.describe(): String = when (this) {
    is MfiDiscoveryError.Transport -> cause.message ?: cause.javaClass.simpleName
    is MfiDiscoveryError.InvalidCandidateAddress -> "invalid candidate address 0x${actual.toString(16)}"
    is MfiDiscoveryError.UnexpectedResponseLength -> "unexpected response length $actual, expected $expected"
    is MfiDiscoveryError.InvalidDeviceVersion -> "invalid device version 0x${actual.toString(16)}"
}
