package com.shilapi.xcertplay.concurrent

import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared bounded thread pools for short-lived I/O and periodic background work.
 * Avoids unbounded Thread().start() creation and excessive idle single-thread pools
 * on memory-constrained automotive head units.
 */
object DiPlayExecutors {
    private val ioCounter = AtomicInteger(1)
    private val schedCounter = AtomicInteger(1)

    // With an unbounded queue, ThreadPoolExecutor only spawns beyond corePoolSize once the queue is
    // full. Match core and max with allowCoreThreadTimeOut so blocking I/O can scale up to 6 workers
    // and still reclaim all idle threads after 30s.
    val io: ExecutorService = ThreadPoolExecutor(
        6,
        6,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        daemonFactory("diplay-io-", ioCounter),
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    val scheduled: ScheduledExecutorService = ScheduledThreadPoolExecutor(
        2,
        daemonFactory("diplay-sched-", schedCounter),
    ).apply {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            removeOnCancelPolicy = true
        }
    }

    /**
     * Creates a lightweight FIFO serializing executor backed by [backing] (defaults to [io])
     * without retaining a dedicated idle OS thread.
     */
    fun newSerialExecutor(backing: Executor = io): Executor = SerialExecutor(backing)

    private fun daemonFactory(prefix: String, counter: AtomicInteger): ThreadFactory = ThreadFactory { task ->
        Thread(task, prefix + counter.getAndIncrement()).apply { isDaemon = true }
    }

    private class SerialExecutor(private val backing: Executor) : Executor {
        private val lock = Any()
        private val tasks = ArrayDeque<Runnable>()
        private var active: Runnable? = null

        override fun execute(command: Runnable) {
            val toSchedule: Runnable?
            synchronized(lock) {
                tasks.addLast(Runnable {
                    try {
                        command.run()
                    } finally {
                        scheduleNext()
                    }
                })
                if (active == null) {
                    active = tasks.removeFirst()
                    toSchedule = active
                } else {
                    toSchedule = null
                }
            }
            toSchedule?.let(backing::execute)
        }

        private fun scheduleNext() {
            val next: Runnable?
            synchronized(lock) {
                active = if (tasks.isEmpty()) null else tasks.removeFirst()
                next = active
            }
            next?.let(backing::execute)
        }
    }
}
