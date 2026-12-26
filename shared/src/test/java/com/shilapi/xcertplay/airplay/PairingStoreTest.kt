package com.shilapi.xcertplay.airplay

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingStoreTest {
    @Test
    fun concurrentSaveGetLoadAndClearDoNotThrowOrCorruptEntries() {
        val store = PairingStore()
        val failure = AtomicReference<Throwable?>()
        val start = CountDownLatch(1)
        val threads = 8
        val executor = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) { id ->
                executor.submit {
                    try {
                        start.await()
                        for (i in 0 until 1_000) {
                            val key = "ctrl-$id-${i % 32}"
                            val value = ByteArray(32) { ((id * 31) + i).toByte() }
                            store.save(key, value)
                            store.get(key)
                            store.load("load-$key", value)
                            if (i % 100 == 0) store.clear()
                        }
                    } catch (error: Throwable) {
                        failure.compareAndSet(null, error)
                    }
                }
            }
            start.countDown()
            executor.shutdown()
            assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS))
            assertNull("unexpected concurrency error: ${failure.get()}", failure.get())
            val sample = ByteArray(32) { 7 }
            store.save("final", sample)
            assertArrayEquals(sample, store.get("final"))
        } finally {
            executor.shutdownNow()
        }
    }
}
