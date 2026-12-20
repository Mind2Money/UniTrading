package com.unitrading.tradovate

internal enum class FeeMetric {
    CacheHit, CacheMiss, WsApplied, WsPartial, WsDuplicate, IncrementalRefresh, FullRefresh,
    BatchRequests, SingleRequests, StaleResponses, InvalidMapping, SkippedDuringCooldown, Invalidated
}

internal fun feeCount(metric: FeeMetric, count: Int = 1) {
    if (count > 0) ApiDiagnostics.meter?.feeCount(metric, count)
}

internal data class FeeGauge(val mode: FeeEndpoint, val state: String, val pending: Int, val flying: Int,
    val waitMs: Long)

/** Single meter consumer. Retain no hosts, account identifiers, fill IDs or payloads. */
internal class FeeStats {
    private class Sample(val at: Long, val metric: FeeMetric, val count: Int)
    private val minute = ArrayDeque<Sample>()
    private val hour = ArrayDeque<Sample>()
    private val m = LongArray(FeeMetric.entries.size)
    private val h = LongArray(m.size)
    private val total = LongArray(m.size)
    private val gauges = linkedMapOf<Any, Pair<Long, FeeGauge>>()
    var trimmed = 0L
        private set

    private fun expire(queue: ArrayDeque<Sample>, counts: LongArray) {
        val old = queue.removeFirst()
        counts[old.metric.ordinal] -= old.count.toLong()
    }

    fun advance(now: Long) {
        while (minute.isNotEmpty() && minute.first().at <= now - 60_000) expire(minute, m)
        while (hour.isNotEmpty() && hour.first().at <= now - 3_600_000) expire(hour, h)
    }

    fun record(now: Long, metric: FeeMetric, count: Int) {
        if (hour.size >= 65536) {
            if (minute.firstOrNull() === hour.first()) expire(minute, m)
            expire(hour, h)
            trimmed++
        }
        val sample = Sample(now, metric, count)
        minute.add(sample)
        hour.add(sample)
        m[metric.ordinal] += count.toLong()
        h[metric.ordinal] += count.toLong()
        total[metric.ordinal] += count.toLong()
    }

    fun gauge(now: Long, key: Any, value: FeeGauge?) {
        if (value == null) gauges.remove(key) else gauges[key] = now to value
        if (gauges.size > 128) {
            gauges.remove(gauges.keys.first())
            trimmed++
        }
    }

    fun report(now: Long) = buildString {
        appendLine("feeWindows=60s/3600s/session " + FeeMetric.entries.joinToString(" ") {
            val i = it.ordinal
            "fee$it=${m[i]}/${h[i]}/${total[i]}"
        })
        gauges.values.forEachIndexed { i, (at, g) ->
            val state = if (now - at >= g.waitMs) "ACTIVE" else g.state
            appendLine("feeSlot=${i+1} feeMode=${g.mode} feeBatchSize=${g.mode.size} feeReadState=$state " +
                "feePendingIds=${g.pending} feeInFlightIds=${g.flying}")
        }
    }
}
