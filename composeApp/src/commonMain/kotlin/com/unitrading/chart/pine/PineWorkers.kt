package com.unitrading.chart.pine

import com.unitrading.ui.ChartPlatform
import com.unitrading.ui.nativeChartPlatform
import com.unitrading.ui.nativeProcessorCount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal fun pineWorkerParallelism(processors: Int, platform: ChartPlatform): Int =
    (processors.coerceAtLeast(1) - 1).coerceIn(1, if (platform == ChartPlatform.DESKTOP) 6 else 4)

/** All charts share the CPU limit. Long history jobs leave room for ordinary updates. */
internal class PineWorkers(processors: Int, platform: ChartPlatform) {
    private val parallelism = pineWorkerParallelism(processors, platform)
    private val dispatcher = Dispatchers.Default.limitedParallelism(parallelism)
    private val longHistorySlots = Semaphore(maxOf(1, parallelism / 2))

    suspend fun <T> execute(work: suspend () -> T): T = withContext(dispatcher) { work() }

    suspend fun <T> withHistoryBudget(barCount: Int, hasManyDeclarations: Boolean = false, work: suspend () -> T): T =
        if (barCount > MAX_PINE_BARS || hasManyDeclarations && barCount >= MAX_PINE_BARS / 2)
            longHistorySlots.withPermit { work() } else work()
}

internal val pineWorkers = PineWorkers(nativeProcessorCount, nativeChartPlatform)
