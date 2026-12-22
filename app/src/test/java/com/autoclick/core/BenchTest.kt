package com.autoclick.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchTest {
    @Test
    fun gradesAndFindings() {
        val slow = Metric("t8_total_ms", "find", 500.0, "ms")
        assertEquals(Grade.FAIL, slow.grade)
        assertTrue(Bench.findings(listOf(slow), false).any { "area" in it })
        assertEquals(listOf("No problems found."), Bench.findings(listOf(Metric("t7_stop_ms", "s", 5.0, "ms")), false))
        assertEquals(3.0, Bench.percentile(listOf(5.0, 1.0, 3.0), 50), 0.0)
    }
}
