package com.shilapi.xcertplay.airplay

import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito

/**
 * [BindCompat.datagramAnyPort] at the system socket boundary (Mockito construction substitution, no
 * production injection point): a failed bind must not leak the socket it already allocated, the
 * IPv6-first/IPv4-fallback order and the propagated exception must stay exactly as before, and a
 * non-refusal error must not fall back.
 */
class BindCompatDatagramBindTest {

    @Test
    fun anIpv6RefusalFallsBackToIpv4AndClosesTheFailedSocket() {
        val refusal = SocketException("ipv6 wildcard refused")
        val constructions = AtomicInteger(0)
        Mockito.mockConstruction(DatagramSocket::class.java) { mock, _ ->
            if (constructions.getAndIncrement() == 0) {
                Mockito.doThrow(refusal).`when`(mock).bind(Mockito.any())
            }
        }.use { construction ->
            val socket = BindCompat.datagramAnyPort()

            try {
                // The fallback contract is the bind addresses, not just the second constructed object.
                val captor = ArgumentCaptor.forClass(SocketAddress::class.java)
                val ipv6 = construction.constructed()[0]
                val ipv4 = construction.constructed()[1]
                Mockito.verify(ipv6).bind(captor.capture())
                assertEquals(InetSocketAddress(InetAddress.getByName("::"), 0), captor.value)
                Mockito.verify(ipv4).bind(captor.capture())
                assertEquals(InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0), captor.value)

                assertSame(ipv4, socket)
                Mockito.verify(ipv6).close()
                Mockito.verify(ipv4, Mockito.never()).close()
            } finally {
                socket.close()
            }
        }
    }

    @Test
    fun aNonRefusalFailureKeepsTheOriginalErrorAndClosesTheFailedSocket() {
        val denied = SecurityException("bind denied")
        Mockito.mockConstruction(DatagramSocket::class.java) { mock, _ ->
            Mockito.doThrow(denied).`when`(mock).bind(Mockito.any())
        }.use { construction ->
            val thrown = assertThrows(SecurityException::class.java) { BindCompat.datagramAnyPort() }

            assertSame(denied, thrown)
            assertEquals(1, construction.constructed().size)
            Mockito.verify(construction.constructed()[0]).close()
        }
    }

    @Test
    fun whenBothFamiliesRefuseTheIpv4FailurePropagatesAndBothSocketsAreClosed() {
        val ipv6Refusal = SocketException("ipv6 refused")
        val ipv4Refusal = SocketException("ipv4 refused")
        val constructions = AtomicInteger(0)
        Mockito.mockConstruction(DatagramSocket::class.java) { mock, _ ->
            val failure = if (constructions.getAndIncrement() == 0) ipv6Refusal else ipv4Refusal
            Mockito.doThrow(failure).`when`(mock).bind(Mockito.any())
        }.use { construction ->
            val thrown = assertThrows(SocketException::class.java) { BindCompat.datagramAnyPort() }

            assertSame(ipv4Refusal, thrown)
            assertEquals(2, construction.constructed().size)
            construction.constructed().forEach { Mockito.verify(it).close() }
        }
    }

    /** Control for the unchanged happy path: the caller owns the returned socket; not a red test. */
    @Test
    fun anIpv6SuccessKeepsTheOnlySocketOpenAndOwnedByTheCaller() {
        Mockito.mockConstruction(DatagramSocket::class.java) { _, _ -> }.use { construction ->
            val socket = BindCompat.datagramAnyPort()
            try {
                assertEquals(1, construction.constructed().size)
                assertSame(construction.constructed()[0], socket)
                val captor = ArgumentCaptor.forClass(SocketAddress::class.java)
                Mockito.verify(socket).bind(captor.capture())
                assertEquals(InetSocketAddress(InetAddress.getByName("::"), 0), captor.value)
                Mockito.verify(socket, Mockito.never()).close()
            } finally {
                socket.close()
            }
        }
    }

    @Test
    fun wildcardAddressReturnsIpv4WhenIpv6WildcardBindRefusesEvenIfSocketReportsIpv6() {
        val ipv6 = InetAddress.getByName("::")
        val refusal = SocketException("Can't bind to a link-local address without a scope id: /::")
        Mockito.mockConstruction(DatagramSocket::class.java) { mock, _ ->
            Mockito.`when`(mock.localAddress).thenReturn(ipv6)
            Mockito.doAnswer { inv ->
                val addr = inv.getArgument<InetSocketAddress>(0).address
                if (addr == ipv6) throw refusal
                null
            }.`when`(mock).bind(Mockito.any())
        }.use {
            assertEquals(InetAddress.getByName("0.0.0.0"), BindCompat.wildcardAddress())
        }
    }
}
