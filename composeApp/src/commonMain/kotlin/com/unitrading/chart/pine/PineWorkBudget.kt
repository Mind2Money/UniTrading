package com.unitrading.chart.pine

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** One sequential evaluation, including requested expressions, replay forks and closing ticks. */
internal class PineWorkBudget(
    private val limit: Long = 250_000_000L,
    private val timeout: Duration = 60.seconds,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    private var deadline = clock.markNow() + timeout
    private var untilCheck = 512
    var used = 0L
        private set

    // Only the chart session starts an update. Nested runtimes and checkpoints never reset this.
    fun restart() {
        deadline = clock.markNow() + timeout
        untilCheck = 512
        used = 0L
    }

    fun charge(cost: Int, line: Int, checkCancelled: () -> Unit) {
        used += cost
        if (used > limit) throw PineException("脚本总计算量超过限制", line)
        untilCheck -= cost
        if (untilCheck <= 0) {
            checkCancelled()
            checkTime(line)
            untilCheck = 512
        }
    }

    fun checkTime(line: Int) {
        if (deadline.hasPassedNow()) throw PineException("脚本计算超时", line)
    }
}

internal const val MAX_PINE_BAR_WORK = 500_000
internal const val WORK_PER_INTRABAR = 320

/** The available history of one feed is a suffix. Count only additional rows in a deeper read. */
internal class PineIntrabarCounts {
    private data class Feed(val symbol: String, val resolution: PineResolution, val regular: Boolean)
    private val counted = mutableMapOf<Feed, Int>()

    fun clear() = counted.clear()

    fun include(symbol: String, resolution: PineResolution, regular: Boolean, rows: Int): Int {
        val source = Feed(symbol, resolution, regular)
        val previous = counted[source] ?: 0
        if (rows <= previous) return 0
        counted[source] = rows
        return rows - previous
    }
}
