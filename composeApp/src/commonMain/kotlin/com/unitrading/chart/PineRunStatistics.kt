package com.unitrading.chart

import com.unitrading.chart.pine.PineExecutionMetrics

internal expect fun pineAllocatedBytes(): Long?

internal data class PineRunStatistics(
    val chartBars: Long, val targetBars: Long, val waitNanos: Long, val allocatedBytes: Long?,
    val p95Nanos: Long, val samples: Int, val hits: Long, val misses: Long, val evictions: Long,
    val reason: String, val targetNanos: Long, val cacheSize: Int, val estimatedBytes: Long, val sharedHits: Long,
    val delayedHits: Long, val resumed: Long, val cacheMiss: String,
)

/** One writer per worker. Only publish scalar values, never the mutable ring or interpreter. */
internal class PineRunWindow {
    private val times = LongArray(64)
    private val sorted = LongArray(times.size)
    private var cursor = 0
    private var size = 0
    fun record(nanos: Long, waitNanos: Long, allocatedBytes: Long?, metrics: PineExecutionMetrics,
        hits: Long, misses: Long, evictions: Long): PineRunStatistics {
        times[cursor] = nanos
        cursor = (cursor + 1) % times.size
        if (size < times.size) size++
        times.copyInto(sorted, endIndex = size)
        sorted.sort(0, size)
        val index = (size * 95 + 99) / 100 - 1
        return PineRunStatistics(metrics.chartBars, metrics.targetBars, waitNanos, allocatedBytes,
            sorted[index], size, hits, misses, evictions, metrics.reason, metrics.targetNanos, metrics.cacheSize,
            metrics.estimatedBytes, metrics.sharedHits, metrics.delayedHits, metrics.resumed, metrics.cacheMiss)
    }
}
