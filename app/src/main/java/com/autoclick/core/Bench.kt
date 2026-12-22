package com.autoclick.core

import kotlin.math.abs

enum class Grade { PASS, WARN, FAIL }

/** A measured number; smaller is better. */
data class Metric(val id: String, val name: String, val value: Double, val unit: String) {
    val grade: Grade
        get() {
            val (warn, fail) = Bench.LIMITS[id] ?: return Grade.PASS
            return if (value > fail) Grade.FAIL else if (value > warn) Grade.WARN else Grade.PASS
        }
}

/** Thresholds, statistics and plain-language findings of the built-in benchmark. */
object Bench {
    /** metric id -> (warn above, fail above) */
    val LIMITS: Map<String, Pair<Double, Double>> = mapOf(
        "t1_lost" to (0.0 to 2.0),
        "t1_latency_p95" to (16.0 to 40.0),
        "t2_lost" to (0.0 to 1.0),
        "t2_gap_p95" to (8.0 to 20.0),
        "t3_hold_p95" to (10.0 to 30.0),
        "t4_path_max" to (4.0 to 20.0),
        "t4_interval_p95" to (20.0 to 45.0),
        "t5_skew_max" to (8.0 to 20.0),
        "t6_wait_p95" to (5.0 to 15.0),
        "t7_stop_ms" to (30.0 to 100.0),
        "t8_missed" to (0.0 to 0.0),
        "t8_error_px" to (2.0 to 8.0),
        "t8_total_ms" to (120.0 to 300.0),
        "t10_error_p95" to (5.0 to 12.0),
        "t10_drift" to (10.0 to 20.0),
        "t12_command_us" to (200.0 to 1000.0)
    )

    fun percentile(values: List<Double>, p: Int): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[(sorted.size - 1) * p / 100]
    }

    fun maxAbs(values: List<Double>): Double = values.maxOfOrNull { abs(it) } ?: 0.0

    fun findings(metrics: List<Metric>, compat: Boolean): List<String> {
        val m = metrics.associateBy { it.id }
        val out = ArrayList<String>()
        fun bad(id: String) = m[id]?.let { it.grade != Grade.PASS } == true
        if ((m["t1_lost"]?.value ?: 0.0) >= 100) {
            out.add("Almost no touches arrived: check root, or a possible struct-size mismatch (kernel vs process).")
        }
        if (bad("t1_latency_p95")) out.add("Input pipeline latency is high.")
        if (compat) out.add("Compat mode: minimum step 40 ms limits curves and timing; use Touch: Auto.")
        if (bad("t2_gap_p95") || bad("t6_wait_p95")) out.add("Waits drift: close other apps and disable battery saving.")
        if (bad("t7_stop_ms")) out.add("Stop is slow.")
        if (bad("t8_total_ms")) out.add("Image search is slow: add 'area x y w h' to find.")
        if (bad("t10_error_p95") || bad("t10_drift")) out.add("Recording replay timing is off on this device.")
        if (out.isEmpty()) out.add("No problems found.")
        return out
    }

    fun report(metrics: List<Metric>, previous: Map<String, Double>, notes: List<String>, compat: Boolean): String {
        val sb = StringBuilder("# Benchmark\n\n")
        for (x in metrics) {
            val delta = previous[x.id]?.let { " (change ${"%+.1f".format(x.value - it)})" } ?: ""
            sb.append("${x.grade} ${x.name}: ${"%.1f".format(x.value)} ${x.unit}$delta\n")
        }
        sb.append("\n## Findings\n")
        findings(metrics, compat).forEach { sb.append("- ").append(it).append('\n') }
        sb.append("\n## Notes\n")
        notes.forEach { sb.append("- ").append(it).append('\n') }
        return sb.toString()
    }

    fun json(metrics: List<Metric>): String =
        "{\"schema\":1,\"metrics\":[" + metrics.joinToString(",") {
            "{\"id\":\"${it.id}\",\"value\":${it.value},\"unit\":\"${it.unit}\",\"grade\":\"${it.grade}\"}"
        } + "]}"
}
