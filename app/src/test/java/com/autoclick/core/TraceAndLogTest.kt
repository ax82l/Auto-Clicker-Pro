package com.autoclick.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.runBlocking

class TraceAndLogTest {
    private val device = TouchDevice("/dev/input/event3", "ts", 1079, 2399, 9, 0, 0, true)
    private val screen = ScreenInfo(1080, 2400, 0)

    /** Two taps on the same spot: the kernel does not repeat unchanged X / Y the second time. */
    private fun stream(wide: Boolean): ByteArray {
        val b = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        fun ev(us: Long, type: Int, code: Int, value: Int) {
            if (wide) b.putLong(us / 1_000_000).putLong(us % 1_000_000)
            else b.putInt((us / 1_000_000).toInt()).putInt((us % 1_000_000).toInt())
            b.putShort(type.toShort()).putShort(code.toShort()).putInt(value)
        }
        ev(5_000_000, 3, Evdev.ABS_MT_TRACKING_ID, 1)
        ev(5_000_000, 3, Evdev.ABS_MT_POSITION_X, 540)
        ev(5_000_000, 3, Evdev.ABS_MT_POSITION_Y, 1200)
        ev(5_000_000, 0, 0, 0)
        ev(5_050_123, 3, Evdev.ABS_MT_TRACKING_ID, -1)
        ev(5_050_123, 0, 0, 0)
        ev(5_070_456, 3, Evdev.ABS_MT_TRACKING_ID, 2)
        ev(5_070_456, 0, 0, 0)
        ev(5_160_789, 3, Evdev.ABS_MT_TRACKING_ID, -1)
        ev(5_160_789, 0, 0, 0)
        return b.array().copyOf(b.position())
    }

    private fun record(wide: Boolean): Trace {
        val rec = TouchRecorder(device, screen, !wide) // deliberately wrong fallback
        val bytes = stream(wide)
        rec.feed(bytes, bytes.size)
        return rec.toTrace()!!
    }

    @Test
    fun bothLayoutsKeepMicrosecondsAndRepeatedPositions() {
        val trace = record(true)
        assertEquals(trace, record(false))
        assertEquals(listOf(0L, 50_123L, 70_456L, 160_789L), trace.events.map { it.tUs })
        assertEquals("DUDU", trace.events.joinToString("") { it.kind.toString() })
        assertTrue(trace.events.all { it.rx == 540 && it.ry == 1200 })
    }

    @Test
    fun traceSurvivesTextAndBlocks() {
        val trace = record(true)
        val text = "trace speed 100 ${trace.header()}\n" +
            trace.events.joinToString("") { "  ${it.toLine()}\n" } + "end\n"
        val parsed = Parser.parse(text)
        assertTrue(parsed.errors.toString(), parsed.ok)
        assertEquals(trace, (parsed.commands[0] as Command.Replay).trace)
        assertEquals(text, BlockCodec.toScript(BlockCodec.fromCommands(parsed.commands)).text)
    }

    @Test
    fun frameTimesAreAbsoluteAndScaledBySpeed() {
        var id = 0
        val frames = TracePlan.frames(record(true), 200, device) { ++id }
        assertEquals(listOf(0L, 25_061_500L, 35_228_000L, 80_394_500L), frames.map { it.atNs })
        assertEquals(listOf(1, 0, 1, 0), frames.map { it.downMask })
    }

    @Test
    fun unbalancedTraceIsAnError() {
        val r = Parser.parse("trace speed 100 panel 1079 2399 screen 1080 2400 0\n 0 0 D 1 1\nend")
        assertTrue(!r.ok)
    }

    @Test
    fun dryRunCountsTraceAndLetterGaps() = runBlocking {
        val commands = Parser.parse("write \"II\" 100 100 100 1000").commands
        val strokes = StrokePlanner.planAll(commands[0], null, { 10 }, 0, 0) { (it as Num.Lit).value }!!
        val sim = DryRun.simulate(commands, null, true)
        assertEquals(strokes.maxOf { it.startMs + it.durationMs }.toLong(), sim.totalMs)
    }

    @Test
    fun slowSinkNeverBlocksTheCaller() {
        val gate = CountDownLatch(1)
        val written = ArrayList<String>()
        val logger = AsyncLogger(object : LogSink {
            override fun write(timeMs: Long, text: String) {
                gate.await()
                synchronized(written) { written.add(text) }
            }

            override fun flush() {}
        }, capacity = 8)
        val start = System.nanoTime()
        repeat(1000) { logger.log("line $it") }
        assertTrue(System.nanoTime() - start < 1_000_000_000L)
        gate.countDown()
        Thread.sleep(500)
        assertTrue(synchronized(written) { written.any { it.endsWith("log lines dropped") } })
    }
}
