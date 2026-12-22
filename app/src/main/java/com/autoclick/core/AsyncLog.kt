package com.autoclick.core

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Where formatted log lines go. Only the writer thread calls it. */
interface LogSink {
    fun write(timeMs: Long, text: String)
    fun flush()
}

/**
 * Asynchronous logger: [log] only queues an object, so the Engine thread never formats or
 * touches the disk. When the queue is full the line is dropped and counted.
 */
class AsyncLogger(private val sink: LogSink, capacity: Int = 4096, private val flushMs: Long = 250) {
    private class Entry(val timeMs: Long, val payload: Any?, val done: CountDownLatch?)

    private val queue = ArrayBlockingQueue<Entry>(capacity)
    private val dropped = AtomicLong()

    init {
        val t = Thread({ loop() }, "run-log")
        t.isDaemon = true
        t.priority = Thread.MIN_PRIORITY
        t.start()
    }

    /** [payload] is turned into text with toString() on the writer thread. */
    fun log(payload: Any) {
        if (!queue.offer(Entry(System.currentTimeMillis(), payload, null))) dropped.incrementAndGet()
    }

    /** Waits until everything queued so far is written. */
    fun flush(timeoutMs: Long = 1000): Boolean {
        val latch = CountDownLatch(1)
        if (!queue.offer(Entry(0, null, latch), timeoutMs, TimeUnit.MILLISECONDS)) return false
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun loop() {
        var lastFlush = System.currentTimeMillis()
        var dirty = false
        while (true) {
            val e = queue.poll(flushMs, TimeUnit.MILLISECONDS)
            try {
                val lost = dropped.getAndSet(0)
                if (lost > 0) {
                    sink.write(System.currentTimeMillis(), "$lost log lines dropped")
                    dirty = true
                }
                if (e?.payload != null) {
                    sink.write(e.timeMs, e.payload.toString())
                    dirty = true
                }
                val now = System.currentTimeMillis()
                if (dirty && (e?.done != null || now - lastFlush >= flushMs)) {
                    sink.flush()
                    lastFlush = now
                    dirty = false
                }
            } catch (ex: Exception) {
                // logging must never take the app down
            } finally {
                e?.done?.countDown()
            }
        }
    }
}

/** A command line of the log, looked up and trimmed only on the writer thread. */
class SourceLine(private val lines: List<String>, private val line: Int) {
    override fun toString() = "L$line: ${lines.getOrNull(line - 1)?.trim() ?: ""}"
}
