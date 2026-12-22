package com.unitrading.tradovate

internal enum class BalanceMetric {
    EventReceived, TargetedRefresh, FullRefresh, UnknownOwner, InvalidatedAccounts,
    RefreshRounds, RefreshFailed, StaleResponses, Http429, Http423, Http401, Http403,
    Ticket, Wait, Captcha, Timeout, Invalid, Transport, HttpError, Admitted, Sent, Unsent, Cancelled,
    LogicalRequests, CoalescedBeforeSend, SharedInFlight, CoalescedByRisk, SeparateRiskReads,
    IndependentVersionReads, WaiterCancelled, SharedRequestFailed
}

internal fun balanceCount(metric: BalanceMetric, source: ApiSource = ApiSource.ACCOUNT_EVENT, count: Int = 1) {
    if (count > 0) ApiDiagnostics.meter?.balanceCount(metric, source, count)
}

internal data class BalanceGauge(val pending: Int, val flying: Int, val shared: Int, val waiting: Int)

/** Only the meter actor owns the windows. No account identifiers or monetary values in samples. */
internal class BalanceStats {
    private class Sample(val time: Long, val metric: BalanceMetric, val source: ApiSource, val count: Int)
    private class Counts {
        val metrics = LongArray(BalanceMetric.entries.size)
        val sent = LongArray(ApiSource.entries.size)
        val logical = LongArray(ApiSource.entries.size)
        fun add(s: Sample, sign: Int) {
            val delta = s.count.toLong() * sign
            metrics[s.metric.ordinal] += delta
            if (s.metric == BalanceMetric.LogicalRequests) logical[s.source.ordinal] += delta
            if (s.metric == BalanceMetric.Sent) sent[s.source.ordinal] += delta
        }
    }
    private val minute = ArrayDeque<Sample>()
    private val hour = ArrayDeque<Sample>()
    private val m = Counts()
    private val h = Counts()
    private val totals = Counts()
    private val gauges = linkedMapOf<Any, BalanceGauge>()
    var trimmed = 0L
        private set

    fun advance(now: Long) {
        while (minute.isNotEmpty() && minute.first().time <= now - 60_000) m.add(minute.removeFirst(), -1)
        while (hour.isNotEmpty() && hour.first().time <= now - 3_600_000) h.add(hour.removeFirst(), -1)
    }

    fun record(now: Long, metric: BalanceMetric, source: ApiSource, count: Int) {
        if (hour.size >= 65536) {
            if (minute.firstOrNull() === hour.first()) m.add(minute.removeFirst(), -1)
            h.add(hour.removeFirst(), -1)
            trimmed++
        }
        val s = Sample(now, metric, source, count)
        minute.addLast(s)
        hour.addLast(s)
        m.add(s, 1)
        h.add(s, 1)
        totals.add(s, 1)
    }

    fun gauge(owner: Any, value: BalanceGauge?) {
        if (value == null) gauges.remove(owner) else gauges[owner] = value
        if (gauges.size > 128) {
            gauges.remove(gauges.keys.first())
            trimmed++
        }
    }

    fun report() = buildString {
        appendLine("balanceWindows=60s/3600s/session " + BalanceMetric.entries.joinToString(" ") {
            val i = it.ordinal
            "balance$it=${m.metrics[i]}/${h.metrics[i]}/${totals.metrics[i]}"
        })
        append("balancePendingAccounts=${gauges.values.sumOf { it.pending }} balanceInFlight=${gauges.values.sumOf { it.flying }}")
        append(" balanceActiveSharedRequests=${gauges.values.sumOf { it.shared }} balanceWaitingCallers=${gauges.values.sumOf { it.waiting }}")
        // Alias the existing transport counter. Never post a second send sample.
        val sent = BalanceMetric.Sent.ordinal
        append(" balanceActualSent=${m.metrics[sent]}/${h.metrics[sent]}/${totals.metrics[sent]}")
        for (source in listOf(ApiSource.CONNECT, ApiSource.RESYNC, ApiSource.ACCOUNT_EVENT, ApiSource.RISK)) {
            val i = source.ordinal
            append(" balanceLogical.$source=${m.logical[i]}/${h.logical[i]}/${totals.logical[i]}")
            append(" balanceSent.$source=${m.sent[i]}/${h.sent[i]}/${totals.sent[i]}")
        }
        appendLine()
    }
}
