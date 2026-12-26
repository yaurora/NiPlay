package com.shilapi.xcertplay.concurrent

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiPlayExecutorsTest {

    @Test
    fun serialExecutorRunsTasksInFifoOrderAndRecoversFromExceptions() {
        val serial = DiPlayExecutors.newSerialExecutor()
        val order = Collections.synchronizedList(mutableListOf<Int>())
        val latch = CountDownLatch(1)

        // Note: ThreadPoolExecutor swallows uncaught exceptions only if execute/submit handles or thread uncaught handler catches;
        // wrap in try/catch inside test or rely on SerialExecutor finally block while using a custom backing executor to avoid polluting stderr/uncaught handlers.
        val directSerial = DiPlayExecutors.newSerialExecutor { runnable ->
            try {
                runnable.run()
            } catch (_: RuntimeException) {
                // Simulate worker thread surviving task exception after finally runs.
            }
        }
        directSerial.execute { order += 1 }
        directSerial.execute { throw IllegalStateException("boom") }
        directSerial.execute { order += 2 }
        assertEquals(listOf(1, 2), order)

        val asyncOrder = Collections.synchronizedList(mutableListOf<Int>())
        for (i in 1..20) {
            serial.execute {
                asyncOrder += i
                if (i == 20) latch.countDown()
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals((1..20).toList(), asyncOrder)
    }

    @Test
    fun scheduledExecutorRunsAndSupportsCancellation() {
        val runs = AtomicInteger(0)
        val latch = CountDownLatch(1)
        val task = DiPlayExecutors.scheduled.schedule({
            runs.incrementAndGet()
            latch.countDown()
        }, 10, TimeUnit.MILLISECONDS)
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        task.get(5, TimeUnit.SECONDS)
        assertEquals(1, runs.get())
        assertTrue(task.isDone)

        val cancelledRuns = AtomicInteger(0)
        val cancelled = DiPlayExecutors.scheduled.schedule({
            cancelledRuns.incrementAndGet()
        }, 1, TimeUnit.HOURS)
        assertTrue(cancelled.cancel(false))
        assertEquals(0, cancelledRuns.get())
    }

    @Test
    fun ioPoolRunsMoreThanTwoConcurrentTasksWithoutQueueStarvation() {
        val concurrentCount = 4
        val entered = CountDownLatch(concurrentCount)
        val release = CountDownLatch(1)
        val done = CountDownLatch(concurrentCount)
        repeat(concurrentCount) {
            DiPlayExecutors.io.execute {
                entered.countDown()
                try {
                    release.await(5, TimeUnit.SECONDS)
                } finally {
                    done.countDown()
                }
            }
        }
        try {
            assertTrue("Expected $concurrentCount concurrent io tasks to enter", entered.await(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
    }
}
