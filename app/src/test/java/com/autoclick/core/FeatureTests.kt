package com.autoclick.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.Collections
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private class Fake : TouchInjector {
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
    override val minStepMs: Int = 40

    override suspend fun tap(x: Int, y: Int) { calls.add("tap $x $y") }
    override suspend fun hold(x: Int, y: Int, durationMs: Int) { calls.add("hold $x $y $durationMs") }
    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) { calls.add("swipe") }
    override suspend fun stroke(points: List<Point>, durationMs: Int) { calls.add("stroke ${points.size}") }
    override suspend fun multiStrokes(strokes: List<TimedStroke>) {
        calls.add("multi " + strokes.joinToString(",") { it.durationMs.toString() })
    }
    override suspend fun key(code: Int) { calls.add("key $code") }
    override suspend fun typeText(text: String) { calls.add("text $text") }
    override fun close() {}
}

private class Run(
    script: String,
    resolver: ((String) -> String?)? = null,
    finder: ImageFinder? = null,
    reader: TextReader? = null
) {
    val fake = Fake()
    val latch = CountDownLatch(1)
    @Volatile var completed: Boolean? = null
    val errors: MutableList<Pair<Int, String>> = Collections.synchronizedList(mutableListOf<Pair<Int, String>>())
    private val scope = CoroutineScope(Dispatchers.Default)
    private val engine = Engine(
        fake,
        object : EngineListener {
            override fun onError(line: Int, message: String) { errors.add(line to message) }
            override fun onFinished(completed: Boolean) {
                this@Run.completed = completed
                latch.countDown()
            }
        },
        resolver = resolver, finder = finder, textReader = reader
    )
    private val commands = Parser.parse(script).commands

    fun go(): Run {
        engine.start(scope, commands)
        assertTrue("script did not finish", latch.await(5, TimeUnit.SECONDS))
        scope.cancel()
        return this
    }

    fun calls(): List<String> = fake.calls.toList()
}

class LanguageEngineTest {

    @Test
    fun arithmeticAndExpressions() {
        assertEquals(listOf("tap 1 1"), Run("set a 10\nsub a 3\nmul a 4\ndiv a 7\nmod a 3\ntap \$a 1").go().calls())
        assertEquals(listOf("tap 20 6"), Run("set a 5\nset b = \$a * 2 + 10\ntap \$b (\$a+1)").go().calls())
    }

    @Test
    fun divisionByZeroIsAnError() {
        val r = Run("set a 1\ndiv a 0").go()
        assertEquals(false, r.completed)
        assertEquals(2, r.errors.first().first)
    }

    @Test
    fun functionsHaveLocalParameters() {
        val r = Run("def pair x y\n  tap \$x \$y\n  tap (\$x+1) (\$y+1)\nend\ncall pair 10 20\ncall pair 1 2").go()
        assertEquals(listOf("tap 10 20", "tap 11 21", "tap 1 2", "tap 2 3"), r.calls())
        val local = Run("set x 7\ndef f x\n  set x 99\nend\ncall f 1\ntap \$x 0").go()
        assertEquals(listOf("tap 7 0"), local.calls())
    }

    @Test
    fun endlessRecursionIsStopped() {
        val r = Run("def f\n  call f\nend\ncall f").go()
        assertEquals(false, r.completed)
        assertEquals(2, r.errors.first().first)
    }

    @Test
    fun breakAndContinue() {
        val src = "set i 0\nrepeat 10\n  add i 1\n  if \$i == 2\n    continue\n  end\n" +
            "  if \$i == 4\n    break\n  end\n  tap \$i 0\nend"
        assertEquals(listOf("tap 1 0", "tap 3 0"), Run(src).go().calls())
    }

    @Test
    fun includeBringsFunctionsFromAnotherScript() {
        val lib = mapOf("lib" to "def hit x\n  tap \$x 5\nend")
        assertEquals(listOf("tap 3 5"), Run("include lib\ncall hit 3", { lib[it] }).go().calls())
        val missing = Run("include nothing\ntap 1 1", { null }).go()
        assertEquals(false, missing.completed)
        assertEquals(1, missing.errors.first().first)
    }

    @Test
    fun multiRunsEveryGestureWithItsOwnDuration() {
        val r = Run("multi\n  tap 1 2 100\n  swipe 0 0 100 0 300\nend\npinch 500 500 100 300 400").go()
        assertEquals(listOf("multi 100,300", "multi 400,400"), r.calls())
    }

    @Test
    fun keysAndTypedText() {
        val r = Run("set n 5\nkey back\nkey 66\ntext \"hi there\"\ntext \"score \$n\"").go()
        assertEquals(listOf("key 4", "key 66", "text hi there", "text score 5"), r.calls())
    }

    @Test
    fun drawingCommands() {
        val circle = Run("circle 500 500 100 800\nrect 100 100 200 300 900").go().calls()
        assertEquals(2, circle.size)
        assertTrue(circle.all { it.startsWith("stroke ") })
        // A and B are two strokes each
        assertEquals(4, Run("write \"AB\" 100 100 60 1000").go().calls().count { it.startsWith("stroke ") })
    }

    @Test
    fun screenFindersAndOcr() {
        var seen = ""
        val finder = object : ImageFinder {
            override suspend fun findImage(name: String, minPercent: Int, area: IntArray?): Pair<Int, Int>? {
                seen = "$name $minPercent"
                return 7 to 8
            }
            override suspend fun findColor(rgb: Int, tolerance: Int, area: IntArray?): Pair<Int, Int>? = null
        }
        val reader = object : TextReader {
            override suspend fun readNumber(x: Int, y: Int, w: Int, h: Int): Int? = 42
        }
        val r = Run(
            "if find coin.png sim 80\n  tap \$found_x \$found_y\nend\nread score 0 0 10 10\ntap \$score 1\n" +
                "if findcolor #FF0000\n  tap 9 9\nend",
            finder = finder, reader = reader
        ).go()
        assertEquals(listOf("tap 7 8", "tap 42 1"), r.calls())
        assertEquals("coin.png 80", seen)
    }

    @Test
    fun stopCancelsAnEndlessLoop() {
        val fake = Fake()
        val latch = CountDownLatch(1)
        var completed: Boolean? = null
        val engine = Engine(fake, object : EngineListener {
            override fun onFinished(completed2: Boolean) {
                completed = completed2
                latch.countDown()
            }
        })
        val scope = CoroutineScope(Dispatchers.Default)
        engine.start(scope, Parser.parse("repeat forever\n  tap 1 2\n  wait 10\nend").commands)
        Thread.sleep(150)
        assertTrue(engine.isRunning)
        engine.stop()
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(false, completed)
        assertFalse(fake.calls.isEmpty())
        scope.cancel()
    }
}

class PlannerAndFontTest {
    private val num: (Num) -> Int = { (it as Num.Lit).value }
    private fun plan(src: String) =
        StrokePlanner.planAll(Parser.parse(src).commands[0], null, { 20 }, 0, 0, num)!!

    @Test
    fun pinchMovesTwoFingersApart() {
        val s = plan("pinch 500 500 100 300 400")
        assertEquals(2, s.size)
        assertEquals(Point(400f, 500f), s[0].points.first())
        assertEquals(Point(200f, 500f), s[0].points.last())
        assertEquals(Point(600f, 500f), s[1].points.first())
        assertEquals(Point(800f, 500f), s[1].points.last())
    }

    @Test
    fun rotateSweepsTheAngle() {
        val s = plan("rotate 500 500 100 0 90 600")
        // finger 1 goes from 0 to 90 degrees around (500, 500), finger 2 is on the opposite side
        assertEquals(600f, s[0].points.first().x, 0.01f)
        assertEquals(500f, s[0].points.first().y, 0.01f)
        assertEquals(500f, s[0].points.last().x, 0.01f)
        assertEquals(600f, s[0].points.last().y, 0.01f)
        assertEquals(400f, s[1].points.first().x, 0.01f)
        assertEquals(500f, s[1].points.last().x, 0.01f)
        assertEquals(400f, s[1].points.last().y, 0.01f)
    }

    @Test
    fun circleStartsAtTheTop() {
        val p = plan("circle 500 500 100 800")[0].points
        assertEquals(500f, p.first().x, 0.01f)
        assertEquals(400f, p.first().y, 0.01f)
        assertEquals(p.first().x, p.last().x, 0.01f)
        assertEquals(p.first().y, p.last().y, 0.01f)
    }

    @Test
    fun writeStrokesFollowEachOther() {
        val s = plan("write \"AB\" 0 0 60 1000")
        assertEquals(4, s.size)
        assertEquals(0, s[0].startMs)
        assertTrue(s[1].startMs >= s[0].durationMs)
        assertTrue(s.last().startMs > s.first().startMs)
    }

    @Test
    fun fontCoversLettersAndDigits() {
        for (c in "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.,!?-+=:/ ") assertTrue("$c", StrokeFont.supported(c))
        val a = StrokeFont.layout("A", 0, 0, 60)
        assertEquals(Point(0f, 60f), a[0].first())
        assertEquals(Point(20f, 0f), a[0][1])
        assertEquals(0, StrokeFont.layout("~", 0, 0, 60).size)
    }
}

class VisionTest {
    /** Random colored 8x8 cells: sharp edges like a real UI, but not a one-pixel noise. */
    private fun noise(w: Int, h: Int, seed: Long = 42): Frame {
        val rnd = java.util.Random(seed)
        val cw = (w + 7) / 8
        val cells = IntArray(cw * ((h + 7) / 8)) { rnd.nextInt(0x1000000) }
        return Frame(w, h, IntArray(w * h) { cells[(it / w / 8) * cw + (it % w) / 8] })
    }

    private fun cut(f: Frame, x: Int, y: Int, w: Int, h: Int): Frame =
        Frame(w, h, IntArray(w * h) { f.rgb[(y + it / w) * f.width + x + it % w] })

    @Test
    fun findsAnExactTemplate() {
        val screen = noise(200, 300)
        val tpl = cut(screen, 53, 71, 36, 24)
        assertEquals(Pair(53 + 18, 71 + 12), TemplateMatcher.find(screen, tpl, 99, null))
        assertEquals(Pair(71, 83), TemplateMatcher.find(screen, tpl, 99, intArrayOf(40, 60, 100, 60)))
    }

    @Test
    fun toleratesSmallDifferences() {
        val screen = noise(200, 300)
        val tpl = cut(screen, 120, 150, 40, 30)
        val rnd = java.util.Random(7)
        for (i in tpl.rgb.indices) if (rnd.nextInt(100) < 3) tpl.rgb[i] = rnd.nextInt(0x1000000)
        assertEquals(Pair(120 + 20, 150 + 15), TemplateMatcher.find(screen, tpl, 90, null))
    }

    @Test
    fun doesNotFindWhatIsNotThere() {
        val screen = noise(200, 300)
        val other = noise(40, 30, seed = 99)
        assertEquals(null, TemplateMatcher.find(screen, other, 90, null))
        assertEquals(null, TemplateMatcher.find(screen, cut(screen, 53, 71, 36, 24), 90, intArrayOf(150, 0, 50, 50)))
    }

    @Test
    fun findsAColorRegion() {
        val rgb = IntArray(50 * 50)
        for (y in 20..24) for (x in 10..14) rgb[y * 50 + x] = 0xFF0000
        val f = Frame(50, 50, rgb)
        assertEquals(Pair(12, 22), TemplateMatcher.findColor(f, 0xFE0000, 2, null))
        assertEquals(null, TemplateMatcher.findColor(f, 0x00FF00, 2, null))
    }
}

class RecorderTest {
    private val device = TouchDevice("/dev/input/event3", "ts", 1079, 2399, 9, 0, 0, true)
    private val screen = ScreenInfo(1080, 2400, 0)

    private fun ev(sb: ByteBuffer, ms: Long, type: Int, code: Int, value: Int) {
        sb.putLong(ms / 1000).putLong((ms % 1000) * 1000)
        sb.putShort(type.toShort()).putShort(code.toShort()).putInt(value)
    }

    private fun buf(f: (ByteBuffer) -> Unit): ByteArray {
        val b = ByteBuffer.allocate(24 * 200).order(ByteOrder.LITTLE_ENDIAN)
        f(b)
        return b.array().copyOf(b.position())
    }

    private fun down(b: ByteBuffer, t: Long, slot: Int, id: Int, x: Int, y: Int) {
        ev(b, t, 3, Evdev.ABS_MT_SLOT, slot)
        ev(b, t, 3, Evdev.ABS_MT_TRACKING_ID, id)
        ev(b, t, 3, Evdev.ABS_MT_POSITION_X, x)
        ev(b, t, 3, Evdev.ABS_MT_POSITION_Y, y)
        ev(b, t, 0, 0, 0)
    }

    private fun up(b: ByteBuffer, t: Long, slot: Int) {
        ev(b, t, 3, Evdev.ABS_MT_SLOT, slot)
        ev(b, t, 3, Evdev.ABS_MT_TRACKING_ID, -1)
        ev(b, t, 0, 0, 0)
    }

    private fun move(b: ByteBuffer, t: Long, slot: Int, x: Int, y: Int) {
        ev(b, t, 3, Evdev.ABS_MT_SLOT, slot)
        ev(b, t, 3, Evdev.ABS_MT_POSITION_X, x)
        ev(b, t, 3, Evdev.ABS_MT_POSITION_Y, y)
        ev(b, t, 0, 0, 0)
    }

    @Test
    fun recordsTapsSwipesAndWaits() {
        val bytes = buf { b ->
            down(b, 1_000_000, 0, 16, 540, 1200)
            up(b, 1_000_100, 0)
            down(b, 1_002_000, 0, 17, 300, 1500)
            move(b, 1_002_100, 0, 300, 1000)
            move(b, 1_002_300, 0, 300, 500)
            up(b, 1_002_400, 0)
        }
        val rec = TouchRecorder(device, screen, true)
        rec.feed(bytes, bytes.size)
        assertEquals("tap 540 1200 100\nwait 1900\nswipe 300 1500 300 500 400\n", rec.toScript())
    }

    @Test
    fun fingersAtTheSameTimeBecomeAMulti() {
        val bytes = buf { b ->
            down(b, 2_000_000, 0, 1, 100, 100)
            down(b, 2_000_050, 1, 2, 400, 400)
            up(b, 2_000_300, 0)
            up(b, 2_000_300, 1)
        }
        val rec = TouchRecorder(device, screen, true)
        // feed in odd chunks: records may be split between reads
        rec.feed(bytes, 50)
        rec.feed(bytes.copyOfRange(50, bytes.size), bytes.size - 50)
        assertEquals("multi\n  hold 100 100 300\n  hold 400 400 250\nend\n", rec.toScript())
    }

    @Test
    fun leavesOutTouchesInIgnoredAreas() {
        val bytes = buf { b ->
            down(b, 1_000_000, 0, 1, 540, 1200)
            up(b, 1_000_100, 0)
            down(b, 1_001_000, 0, 2, 50, 50)
            up(b, 1_001_100, 0)
        }
        val rec = TouchRecorder(device, screen, true)
        rec.feed(bytes, bytes.size)
        assertEquals("tap 540 1200 100\n", rec.toScript { x, y -> x < 100 && y < 100 })
    }

    @Test
    fun rawCoordinatesMapBack() {
        val s = ScreenInfo(2400, 1080, 1)
        val raw = Evdev.toRaw(700f, 300f, s, device)
        assertEquals(Pair(700, 300), Evdev.fromRaw(raw.first, raw.second, s, device))
    }
}

class ScheduleAndDryRunTest {
    private fun utc(h: Int, m: Int): Long {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        c.clear()
        c.set(2026, Calendar.DECEMBER, 19, h, m, 0)
        return c.timeInMillis
    }

    @Test
    fun nextRunTimes() {
        val utcZone = TimeZone.getTimeZone("UTC")
        val daily = Schedule(1, "s", 0, 8 * 60 + 30, true)
        assertEquals(utc(8, 30), ScheduleMath.next(daily, utc(7, 0), utcZone))
        assertEquals(utc(8, 30) + 24 * 3_600_000L, ScheduleMath.next(daily, utc(9, 0), utcZone))
        val every = Schedule(2, "s", 30, -1, true)
        assertEquals(utc(7, 30), ScheduleMath.next(every, utc(7, 0), utcZone))
    }

    @Test
    fun scheduleEncoding() {
        val s = Schedule(3, "my script", 0, 90, false)
        assertEquals(s, Schedule.decode(s.encode()))
        assertEquals("daily at 01:30", s.describe())
    }

    @Test
    fun dryRunFollowsLoopsAndWaits() {
        val cmds = Parser.parse("repeat 3\n  tap 10 10\n  wait 100\nend").commands
        val r = runBlocking { DryRun.simulate(cmds, null, true) }
        assertEquals(3, r.events.size)
        assertEquals(390L, r.totalMs)
        assertFalse(r.truncated)
    }

    @Test
    fun dryRunCutsOffEndlessScripts() {
        val r = runBlocking { DryRun.simulate(Parser.parse("repeat forever\n  tap 1 1\nend").commands, null, true) }
        assertTrue(r.truncated)
    }

    @Test
    fun dryRunUsesTheScreenCheckAssumption() {
        val cmds = Parser.parse("if pixel 1 1 #FF0000\n  tap 1 1\nelse\n  tap 2 2\nend").commands
        val yes = runBlocking { DryRun.simulate(cmds, null, true) }
        val no = runBlocking { DryRun.simulate(cmds, null, false) }
        assertEquals(Point(1f, 1f), yes.events[0].strokes[0].points[0])
        assertEquals(Point(2f, 2f), no.events[0].strokes[0].points[0])
    }
}
