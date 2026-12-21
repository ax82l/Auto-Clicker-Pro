package com.autoclick.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TapAndPreviewTest {

    private fun lit(v: Int) = Num.Lit(v)

    @Test
    fun tapDurationParses() {
        val r = Parser.parse("tap 5 6 120")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(Command.Tap(1, lit(5), lit(6), lit(120)), r.commands[0])
    }

    @Test
    fun tapWithoutDurationStillWorks() {
        val r = Parser.parse("tap 5 6")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(Command.Tap(1, lit(5), lit(6), null), r.commands[0])
    }

    @Test
    fun tapRejectsZeroDurationAndTooManyValues() {
        assertEquals(listOf(1), Parser.parse("tap 5 6 0").errors.map { it.line })
        assertEquals(listOf(1), Parser.parse("tap 1 2 3 4").errors.map { it.line })
    }

    @Test
    fun tapWithDurationIsExecutedAsHold() {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
        val injector = object : TouchInjector {
            override val minStepMs: Int = 40
            override suspend fun tap(x: Int, y: Int) {
                calls.add("tap $x $y")
            }

            override suspend fun hold(x: Int, y: Int, durationMs: Int) {
                calls.add("hold $x $y $durationMs")
            }

            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
                calls.add("swipe")
            }

            override suspend fun stroke(points: List<Point>, durationMs: Int) {
                calls.add("stroke")
            }

            override fun close() {}
        }
        val latch = CountDownLatch(1)
        val scope = CoroutineScope(Dispatchers.Default)
        val engine = Engine(
            injector,
            object : EngineListener {
                override fun onFinished(completed: Boolean) {
                    latch.countDown()
                }
            }
        )
        engine.start(scope, Parser.parse("tap 5 6 120\ntap 7 8").commands)
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("hold 5 6 120", "tap 7 8"), calls.toList())
        scope.cancel()
    }

    @Test
    fun pixelIfBecomesItsOwnBlockAndComesBackAsText() {
        val src = "if pixel 5 5 #FF0000 tol 8\n  tap 1 1\nelse\n  wait 10\nend"
        val nodes = BlockCodec.fromCommands(Parser.parse(src).commands)
        assertEquals(BlockKind.IFPIXEL, nodes[0].kind)
        assertEquals(listOf("5", "5", "#FF0000", "8"), nodes[0].fields.toList())
        assertEquals(src + "\n", BlockCodec.toScript(nodes).text)
    }

    @Test
    fun swipePreviewMatchesTheBlock() {
        val p = GesturePreviews.ofNode(BlockNode(BlockKind.SWIPE))
        assertNotNull(p)
        p!!
        assertEquals(400, p.durationMs)
        assertEquals(1, p.strokes.size)
        assertEquals(GesturePreviews.SAMPLES, p.strokes[0].size)
        assertEquals(Point(300f, 1500f), p.strokes[0].first())
        assertEquals(Point(300f, 500f), p.strokes[0].last())
    }

    @Test
    fun tapPreviewUsesTheDefaultDurationWhenEmpty() {
        val p = GesturePreviews.ofNode(BlockNode(BlockKind.TAP))
        assertNotNull(p)
        p!!
        assertEquals(GesturePreviews.DEFAULT_TAP_MS, p.durationMs)
        assertEquals(listOf(listOf(Point(540f, 1200f))), p.strokes)
    }

    @Test
    fun multiPreviewHasOneStrokePerFinger() {
        val p = GesturePreviews.ofNode(BlockNode(BlockKind.MULTI))
        assertNotNull(p)
        p!!
        assertEquals(500, p.durationMs)
        assertEquals(2, p.strokes.size)
        assertTrue(p.strokes.all { it.size == GesturePreviews.SAMPLES })
    }

    @Test
    fun previewNeedsPlainNumbers() {
        val node = BlockNode(BlockKind.TAP)
        node.fields[0] = "\$x"
        assertNull(GesturePreviews.ofNode(node))
    }

    @Test
    fun nonGestureBlocksHaveNoPreview() {
        assertNull(GesturePreviews.ofNode(BlockNode(BlockKind.WAIT)))
    }
}
