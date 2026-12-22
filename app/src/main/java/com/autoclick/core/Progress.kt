package com.autoclick.core

/** The simulated timeline of a script, or nothing when it cannot be predicted. */
class Estimate(val lines: IntArray, val timesMs: LongArray, val totalMs: Long) {
    companion object {
        /** True for scripts whose path depends on things only known while running. */
        private fun unpredictable(list: List<Command>): Boolean = list.any { c ->
            when (c) {
                is Command.ReadNum, is Command.RandomVar, is Command.Include -> true
                is Command.Repeat -> unpredictable(c.body)
                is Command.While -> unpredictable(c.body)
                is Command.If -> unpredictable(c.thenBody) || unpredictable(c.elseBody)
                is Command.Def -> unpredictable(c.body)
                else -> false
            }
        }

        suspend fun of(commands: List<Command>): Estimate? {
            if (unpredictable(commands)) return null
            val yes = DryRun.simulate(commands, null, true)
            val no = DryRun.simulate(commands, null, false)
            if (yes.truncated || no.truncated || yes.error != null || no.error != null) return null
            if (no.totalMs <= 0 || yes.lines.map { it.first } != no.lines.map { it.first }) return null
            return Estimate(
                IntArray(no.lines.size) { no.lines[it].first },
                LongArray(no.lines.size) { no.lines[it].second },
                no.totalMs
            )
        }
    }
}

class Progress(val fraction: Float?, val etaMs: Long?, val elapsedMs: Long, val loop: Int) {
    fun text(): String {
        fun clock(ms: Long) = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)
        return if (fraction != null && etaMs != null) {
            "${(fraction * 100).toInt()}% · ~${clock(etaMs)} left"
        } else {
            (if (loop > 0) "loop $loop · " else "") + clock(elapsedMs)
        }
    }
}

/**
 * Follows a running script along its [Estimate]. [factor] is real time / simulated time of the
 * last run. Leaving the predicted path switches to the "unknown" presentation for good.
 */
class ProgressTracker(private val factor: Double, private val now: () -> Long) {
    private val started = now()
    private var estimate: Estimate? = null
    private var index = 0
    private var lastStep = started
    private var diverged = false
    @Volatile var loop = 0

    @Synchronized
    fun use(e: Estimate?) {
        estimate = e
    }

    @Synchronized
    fun onLine(line: Int) {
        val e = estimate ?: return
        if (diverged) return
        if (index >= e.lines.size || e.lines[index] != line) diverged = true
        else {
            index++
            lastStep = now()
        }
    }

    @Synchronized
    fun snapshot(): Progress {
        val t = now()
        val e = estimate
        if (e == null || diverged) return Progress(null, null, t - started, loop)
        val done = if (index == 0) 0L else e.timesMs[index - 1]
        val fraction = (done.toFloat() / e.totalMs).coerceIn(0f, 0.99f)
        val eta = (((e.totalMs - done) * factor).toLong() - (t - lastStep)).coerceAtLeast(0)
        return Progress(fraction, eta, t - started, loop)
    }

    /** The new factor after a complete run, or null if the run did not follow the estimate. */
    @Synchronized
    fun measuredFactor(): Double? {
        val e = estimate ?: return null
        if (diverged || index != e.lines.size) return null
        return ((now() - started).toDouble() / e.totalMs).coerceIn(0.5, 3.0)
    }
}
