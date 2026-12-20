package com.unitrading.tradovate

import kotlinx.coroutines.CancellationException

/** UI labels only. Multiple keys can change in the same emission. */
enum class CapacityCause { INITIAL, ACCOUNT, SESSION, CONTRACT, PRICE, SIDE_KIND, READY, MANUAL, RESTART, POSITION, ORDER, REVISION }

internal enum class Measure {
    ENTRY, SEARCH, RESERVED, SENT, FAST_CONFIRMED, FULL, REPEAT, SEARCH_CANCEL, LOCK_CANCEL,
    PACE_CANCEL, REST_QUEUE_CANCEL, BUSINESS_REJECT, HTTP_429, HTTP_423, LOCAL_HOURLY_LIMIT, NETWORK, TIMEOUT,
    COMPLETED, SEARCH_SENDS, CONFIG_HIT, CONFIG_DENIED, CONFIG_401, CONFIG_403_UNKNOWN, CONFIG_FALLBACK, CONFIG_STALE, CAPACITY_SHARED, SINGLE_CHECK, SINGLE_SHARED
}

/** Owned by one invocation, never by an account. No request data is carried into the queue. */
internal class CapacityTrace(val meter: ApiMeter, val owner: Any, key: Long) {
    init { meter.entry(key) }
    var sent = 0
    var waitingForLock = true
    var pacing = false
    var searching = false
    fun event(metric: Measure) = meter.metric(metric)
    fun begin() {
        searching = true
        meter.intent(Intent.CAPACITY_SEARCH)
        event(Measure.SEARCH)
    }
    fun cancelled() {
        if (waitingForLock) event(Measure.LOCK_CANCEL)
        if (pacing) event(Measure.PACE_CANCEL)
        if (searching) event(Measure.SEARCH_CANCEL)
    }
    fun quota(checks: List<Long>, at: Long, blocked: Boolean) {
        // Copy only relative lifetimes under capacityLock. Reports never touch the live list.
        val lifetime = LongArray(checks.size) { WINDOW_MS - (at - checks[it]) }
        meter.quota(owner, lifetime, blocked)
    }
}

internal suspend inline fun <T> observeCapacity(trace: CapacityTrace?, block: () -> T): T {
    try { return block() }
    catch (cancel: CancellationException) { trace?.cancelled(); throw cancel }
    finally { if (trace?.searching == true) trace.meter.completed(trace.sent) }
}

/** All mutable state below belongs to the meter's single consumer. */
internal class CapacityStats {
    private class Sample(val at: Long, val key: String, val value: Int, val identity: Long?)
    private class Bucket {
        val counts = mutableMapOf<String, Long>()
        val sizes = mutableMapOf<Int, Int>()
        fun update(s: Sample, direction: Int) {
            counts[s.key] = (counts[s.key] ?: 0L) + s.value.toLong() * direction
            if (s.key == Measure.SEARCH_SENDS.name) {
                val n = (sizes[s.value] ?: 0) + direction
                if (n > 0) sizes[s.value] = n else sizes.remove(s.value)
            }
        }
    }
    private val minute = ArrayDeque<Sample>()
    private val hour = ArrayDeque<Sample>()
    private val m = Bucket()
    private val h = Bucket()
    private val totals = mutableMapOf<String, Long>()
    private var maxEver = 0
    private val recent = mutableMapOf<Long, Int>()
    private val quotas = linkedMapOf<Any, LongArray>()
    private var evicted = 0L
    var trimmed = 0L
        private set

    private fun expireMinute() {
        val old = minute.removeFirst()
        m.update(old, -1)
        old.identity?.let {
            val left = recent.getValue(it) - 1
            if (left == 0) recent.remove(it) else recent[it] = left
        }
    }
    fun advance(now: Long) {
        while (minute.isNotEmpty() && minute.first().at <= now - 60_000) expireMinute()
        while (hour.isNotEmpty() && hour.first().at <= now - WINDOW_MS) h.update(hour.removeFirst(), -1)
    }
    fun record(now: Long, key: String, value: Int = 1, identity: Long? = null) {
        if (hour.size >= 65536) {
            val old = hour.removeFirst()
            h.update(old, -1)
            if (minute.firstOrNull() === old) expireMinute()
            trimmed++
        }
        val s = Sample(now, key, value, identity)
        minute.add(s)
        hour.add(s)
        m.update(s, 1)
        h.update(s, 1)
        totals[key] = (totals[key] ?: 0L) + value
        if (key == Measure.SEARCH_SENDS.name) maxEver = maxOf(maxEver, value)
        if (identity != null) {
            val count = recent[identity] ?: 0
            recent[identity] = count + 1
            if (count > 0) record(now, Measure.REPEAT.name)
        }
    }
    fun quota(now: Long, owner: Any, lifetimes: LongArray): Long {
        if (owner !in quotas && quotas.size >= 64) { quotas.remove(quotas.keys.first()); evicted++; trimmed++ }
        quotas[owner] = lifetimes.also { for (i in it.indices) it[i] += now }
        return evicted + quotas.keys.indexOf(owner) + 1
    }
    fun report(now: Long) = buildString {
        appendLine("capacity windows=60s/3600s/session")
        fun triple(key: String) = listOf(m.counts, h.counts, totals).joinToString("/") { (it[key] ?: 0L).toString() }
        appendLine(Measure.entries.joinToString(" ") { "${it.name}=${triple(it.name)}" })
        val avg = listOf(m.counts, h.counts, totals).joinToString("/") {
            val n = it[Measure.COMPLETED.name] ?: 0L
            if (n == 0L) "-" else ((it[Measure.SEARCH_SENDS.name] ?: 0L).toDouble() / n).toString()
        }
        appendLine("sendsPerSearch=$avg maxPerSearch=${m.sizes.keys.maxOrNull() ?: 0}/${h.sizes.keys.maxOrNull() ?: 0}/$maxEver")
        appendLine("uiCauses=" + CapacityCause.entries.filter { it.name in totals }.joinToString(" ") { "${it.name}=${triple(it.name)}" })
        if (quotas.isEmpty()) appendLine("localQuota=unobserved")
        quotas.values.forEachIndexed { i, releases ->
            val used = releases.count { it > now }
            val next = releases.filter { it > now }.minOrNull()?.minus(now)
            appendLine("localQuota slot=${evicted + i + 1} limit=$DRYRUN_HOURLY_LIMIT used=$used remaining=${DRYRUN_HOURLY_LIMIT - used} nextReleaseMs=${next ?: "-"}")
        }
    }
}
