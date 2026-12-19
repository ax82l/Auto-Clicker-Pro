package com.autoclick.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private class FakeInjector : TouchInjector {
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
    override val minStepMs: Int = 40

    override suspend fun tap(x: Int, y: Int) {
        calls.add("tap $x $y")
    }

    override suspend fun hold(x: Int, y: Int, durationMs: Int) {
        calls.add("hold $x $y $durationMs")
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
        calls.add("swipe $x1 $y1 $x2 $y2 $durationMs")
    }

    override suspend fun stroke(points: List<Point>, durationMs: Int) {
        calls.add("stroke ${points.size}")
    }

    override fun close() {}
}

private class FakePixels(var color: Int) : PixelReader {
    override suspend fun colorAt(x: Int, y: Int): Int = color
}

class EngineTest {

    private class Run(
        script: String,
        val injector: FakeInjector = FakeInjector(),
        pixels: PixelReader? = null
    ) {
        val latch = CountDownLatch(1)

        @Volatile var completed: Boolean? = null
        val errors: MutableList<Pair<Int, String>> =
            Collections.synchronizedList(mutableListOf<Pair<Int, String>>())
        val scope = CoroutineScope(Dispatchers.Default)
        val engine = Engine(
            injector,
            object : EngineListener {
                override fun onError(line: Int, message: String) {
                    errors.add(line to message)
                }

                override fun onFinished(completed: Boolean) {
                    this@Run.completed = completed
                    latch.countDown()
                }
            },
            pixels
        )
        val commands = Parser.parse(script).commands

        fun start() = engine.start(scope, commands)
        fun await(): Boolean = latch.await(5, TimeUnit.SECONDS)
        fun close() = scope.cancel()
    }

    @Test
    fun repeatRunsBodyThreeTimes() {
        val run = Run("repeat 3\n  tap 1 2\nend")
        run.start()
        assertTrue(run.await())
        assertEquals(true, run.completed)
        assertEquals(listOf("tap 1 2", "tap 1 2", "tap 1 2"), run.injector.calls.toList())
        run.close()
    }

    @Test
    fun curvedCommandsGoThroughStroke() {
        val run = Run("arc 300 1500 700 500 bend 40 600")
        run.start()
        assertTrue(run.await())
        // 600 ms at a 40 ms minimum step -> 15 sample points
        assertEquals(listOf("stroke 15"), run.injector.calls.toList())
        run.close()
    }

    @Test
    fun stopCancelsAnEndlessLoop() {
        val run = Run("repeat forever\n  tap 1 2\n  wait 10\nend")
        run.start()
        Thread.sleep(150)
        assertTrue(run.engine.isRunning)
        run.engine.stop()
        assertTrue(run.await())
        assertEquals(false, run.completed)
        assertFalse(run.injector.calls.isEmpty())
        run.close()
    }

    @Test
    fun injectorFailureIsReportedWithItsLine() {
        val run = Run("tap 1 2\nmulti 300\n  finger 1 2 3 4\nend")
        // multi() is not implemented by the fake, like the compatibility injector
        run.start()
        assertTrue(run.await())
        assertEquals(false, run.completed)
        assertEquals(2, run.errors.first().first)
        run.close()
    }

    @Test
    fun variablesCountAndBranch() {
        val run = Run(
            "set n 0\nrepeat 3\n  add n 2\nend\n" +
                "if \$n == 6\n  tap 1 1\nelse\n  tap 2 2\nend"
        )
        run.start()
        assertTrue(run.await())
        assertEquals(true, run.completed)
        assertEquals(listOf("tap 1 1"), run.injector.calls.toList())
        run.close()
    }

    @Test
    fun variablesCanBeUsedAsCoordinates() {
        val run = Run("set i 0\nwhile \$i < 3\n  tap \$i 5\n  add i 1\nend")
        run.start()
        assertTrue(run.await())
        assertEquals(true, run.completed)
        assertEquals(listOf("tap 0 5", "tap 1 5", "tap 2 5"), run.injector.calls.toList())
        run.close()
    }

    @Test
    fun stopEndsTheScriptNormally() {
        val run = Run("tap 1 1\nstop\ntap 2 2")
        run.start()
        assertTrue(run.await())
        assertEquals(true, run.completed)
        assertEquals(listOf("tap 1 1"), run.injector.calls.toList())
        run.close()
    }

    @Test
    fun unsetVariableIsReportedWithItsLine() {
        val run = Run("tap 1 1\ntap \$x 1")
        run.start()
        assertTrue(run.await())
        assertEquals(false, run.completed)
        assertEquals(2, run.errors.first().first)
        run.close()
    }

    @Test
    fun pixelConditionUsesTheReader() {
        val run = Run(
            "if pixel 5 5 #FF0000\n  tap 1 1\nend\n" +
                "if not pixel 5 5 #00FF00 tol 10\n  tap 2 2\nend\n" +
                "if pixel 5 5 #FE0101 tol 2\n  tap 3 3\nend\n" +
                "if pixel 5 5 #0000FF\n  tap 4 4\nend",
            pixels = FakePixels(0xFF0000)
        )
        run.start()
        assertTrue(run.await())
        assertEquals(true, run.completed)
        assertEquals(listOf("tap 1 1", "tap 2 2", "tap 3 3"), run.injector.calls.toList())
        run.close()
    }

    @Test
    fun pixelConditionWithoutReaderIsAnError() {
        val run = Run("if pixel 5 5 #FF0000\n  tap 1 1\nend")
        run.start()
        assertTrue(run.await())
        assertEquals(false, run.completed)
        assertEquals(1, run.errors.first().first)
        run.close()
    }
}

class CurvesTest {

    @Test
    fun stepsRespectInjectorSpeed() {
        assertEquals(15, Curves.steps(600, 40))
        assertEquals(2, Curves.steps(10, 40))
    }

    @Test
    fun quadraticStartsAndEndsOnItsPoints() {
        val pts = Curves.quadratic(Point(0f, 0f), Point(50f, 100f), Point(100f, 0f), 11)
        assertEquals(11, pts.size)
        assertEquals(0f, pts.first().x, 0.01f)
        assertEquals(100f, pts.last().x, 0.01f)
        assertEquals(0f, pts.last().y, 0.01f)
    }

    @Test
    fun splinePassesThroughFirstAndLastPoint() {
        val pts = Curves.spline(listOf(Point(0f, 0f), Point(10f, 10f), Point(20f, 0f)), 11)
        assertEquals(0f, pts.first().x, 0.01f)
        assertEquals(20f, pts.last().x, 0.01f)
        assertEquals(0f, pts.last().y, 0.01f)
    }

    @Test
    fun positiveBendCurvesLeftOfTravelDirection() {
        // travelling right (+x), left on screen is up (negative y)
        val c = Curves.arcControl(Point(0f, 0f), Point(100f, 0f), 50)
        assertEquals(50f, c.x, 0.01f)
        assertEquals(-100f, c.y, 0.01f)
    }
}
