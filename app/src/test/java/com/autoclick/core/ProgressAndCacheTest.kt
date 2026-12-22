package com.autoclick.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressAndCacheTest {
    private fun commands(s: String) = Parser.parse(s).commands

    @Test
    fun progressGrowsAlongTheSimulatedPath() = runBlocking {
        val e = Estimate.of(commands("repeat 4\n  wait 1000\nend"))!!
        assertEquals(4000L, e.totalMs)
        var time = 0L
        val tracker = ProgressTracker(1.0) { time }
        tracker.use(e)
        var last = 0f
        for (line in e.lines) {
            tracker.onLine(line)
            val f = tracker.snapshot().fraction!!
            assertTrue(f >= last && f <= 0.99f)
            last = f
            time += 1000
        }
        tracker.onLine(99)
        assertNull(tracker.snapshot().fraction)
    }

    @Test
    fun endlessScriptsHaveNoPercentage() = runBlocking {
        assertNull(Estimate.of(commands("repeat forever\n  wait 1000\nend")))
    }

    @Test
    fun identicalPreviewIsComputedOnce() {
        val node = BlockNode(BlockKind.TAP)
        node.fields[0] = "123"
        val before = GesturePreviews.computations
        GesturePreviews.ofNode(node)
        GesturePreviews.ofNode(node)
        assertEquals(before + 1, GesturePreviews.computations)
    }
}
