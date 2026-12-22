package com.unitrading.tradovate

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.TimeSource

enum class ApiSource { USER, ACCOUNT, CONNECT, RESYNC, ACCOUNT_EVENT, TRADE_HISTORY, CHART_RETIRE, CHART_CLEANUP, RISK, PRELOAD, REPLAY, INDICATOR, MARKET, GAP, HISTORY, MATCH, CAPACITY, AUTH, OTHER, RISK_CONFIG }
enum class HistoryLookup { REPLAY, CHART, RANGE, REGULAR, PRELOAD, DISK }

/** One measurement session per process. Enable before connecting so all subscription ACKs are observed. */
object ApiDiagnostics {
    private val session = MutableStateFlow<ApiMeter?>(null)
    internal val meter get() = session.value
    val enabled get() = meter != null
    fun enable(output: (String) -> Unit = { println(it) }) {
        val start = TimeSource.Monotonic.markNow()
        install(ApiMeter({ start.elapsedNow().inWholeMilliseconds }, output = output))
    }
    internal fun install(next: ApiMeter?) {
        do {
            val old = meter
            if (old === next) return
            if (session.compareAndSet(old, next)) { old?.close(); return }
        } while (true)
    }
    fun disable() = install(null)
    suspend fun summary(): String = meter?.summary() ?: "disabled"
    suspend fun recentLimits(): String = meter?.summary(limitsOnly = true) ?: "disabled"
    fun capacityCause(cause: CapacityCause) { meter?.cause(cause) }
    fun cache(kind: HistoryLookup, hit: Boolean) { meter?.cache(kind, hit) }
}

internal enum class Intent { CAPACITY_SEARCH, TRADE_COMMAND, HISTORY_RANGE, PRELOAD_SERIES, ACCOUNT_REFRESH }
internal enum class Outcome { OK, FAILED, TIMEOUT, CANCELLED }
internal data class Route(val transport: String, val name: String)
internal data class Tag(val route: Route, val source: ApiSource, val chart: String = "-", val retry: Boolean = false)
internal data class Subscription(val socket: Any, val kind: String, val key: Long)
internal data class Signal(val status: Int, val ticket: Boolean, val seconds: Double?, val captcha: Boolean?, val reason: String)
internal data class Change(val add: Boolean, val subscription: Subscription)

/** No producer waits for a lock, IO, report formatting or queue space. No raw payloads in events. */
internal class ApiMeter(private val clock: () -> Long, scope: CoroutineScope = CoroutineScope(Dispatchers.Default), output: (String) -> Unit) {
    private val queue = Channel<Pair<Long, Stats.() -> Unit>>(8192)
    private val lost = MutableStateFlow(0L)
    private val ticker = scope.launch {
        while (isActive) {
            delay(60_000)
            post { periodic() }
        }
    }
    init {
        scope.launch {
            val stats = Stats(output)
            for ((at, action) in queue) {
                stats.advance(at)
                stats.lost = lost.value
                stats.action()
            }
        }
    }
    private fun post(action: Stats.() -> Unit) {
        if (!queue.trySend(clock() to action).isSuccess) lost.update { it + 1 }
    }
    fun budget(owner: Any, gauge: BudgetGauge) = post {
        if (owner !in budgets && budgets.size >= 64) budgets.remove(budgets.keys.first())
        budgets[owner] = gauge
    }
    fun metric(metric: Measure) = post {
        if (metric == Measure.CAPACITY_SHARED || metric == Measure.SINGLE_SHARED) merged++
        if (metric == Measure.RESERVED) reserved++
        capacity.record(now, metric.name)
    }
    fun entry(key: Long) = post { capacity.record(now, Measure.ENTRY.name, identity = key) }
    fun completed(sent: Int) = post {
        capacity.record(now, Measure.COMPLETED.name)
        capacity.record(now, Measure.SEARCH_SENDS.name, sent)
    }
    fun cause(cause: CapacityCause) = post { capacity.record(now, cause.name) }
    fun quota(owner: Any, lifetime: LongArray, blocked: Boolean) = post {
        if (!blocked) reserved++
        val slot = capacity.quota(now, owner, lifetime)
        capacity.record(now, if (blocked) Measure.LOCAL_HOURLY_LIMIT.name else Measure.RESERVED.name)
        if (blocked) trigger("LOCAL order/dryrun ${Measure.LOCAL_HOURLY_LIMIT.name} slot=$slot")
    }
    fun queued(tag: Tag) = post { queuedCancellation(tag) }
    fun balanceCount(metric: BalanceMetric, source: ApiSource, count: Int) = post {
        if (metric == BalanceMetric.CoalescedBeforeSend || metric == BalanceMetric.CoalescedByRisk) merged += count
        balances.record(now, metric, source, count)
    }
    fun balanceGauge(owner: Any, value: BalanceGauge?) = post { balances.gauge(owner, value) }
    fun feeCount(metric: FeeMetric, count: Int) = post { fees.record(now, metric, count) }
    fun feeGauge(owner: Any, value: FeeGauge?) = post { fees.gauge(now, owner, value) }
    fun feeIssue(issue: FeeIssue) = post { feeIssues[issue] = (feeIssues[issue] ?: 0L) + 1 }
    fun history(line: String) = post { historyLine(line) }
    fun intent(kind: Intent) = post { intents[kind] = (intents[kind] ?: 0L) + 1 }
    fun start(tag: Tag, logical: Boolean, fingerprint: Long? = null) = post { count(tag, logical, fingerprint) }
    fun finish(tag: Tag, result: Outcome, signal: Signal?, changes: List<Change>, reason: String? = null) = post {
        finishRequest(tag, result, signal, changes, reason)
    }
    fun endHistory(socket: Any, key: Long) = post { subscriptions.remove(Subscription(socket, "history", key)) }
    fun disconnect(socket: Any) = post { subscriptions.removeAll { it.socket === socket } }
    fun cache(kind: HistoryLookup, hit: Boolean) = post {
        val c = cache.getOrPut(kind) { LongArray(2) }
        c[if (hit) 0 else 1]++
    }
    suspend fun summary(limitsOnly: Boolean = false): String {
        val result = CompletableDeferred<String>()
        try { queue.send(clock() to { result.complete(if (limitsOnly) recent.joinToString("\n") else report()) }) }
        catch (_: kotlinx.coroutines.channels.ClosedSendChannelException) { return "disabled" }
        return result.await()
    }
    fun close() { ticker.cancel(); queue.close() }
}

private class Row {
    var logical = 0L
    var sent = 0L
    var retries = 0L
    var duplicates = 0L
    var duplicate60 = 0
    var retry60 = 0
    var queueCancel = 0L
    val reasons = mutableMapOf<String, Long>()
    val duplicateOrigins = mutableMapOf<String, Int>()
    var flying = 0L
    var maxFlying = 0L
    var limits = 0L
    val outcomes = LongArray(Outcome.entries.size)
    val second = IntArray(2)
    val minute = IntArray(2)
    val hour = IntArray(2)
    var peak = 0
    var peakMinute = 0
    val params = mutableMapOf<Long, Int>()
    val sources = mutableMapOf<String, Int>()
    val sourceTotals = mutableMapOf<String, Long>()
}

private class Sample(val time: Long, val row: Row, val index: Int, val key: Long?, val detail: String, val retry: Boolean, var duplicate: Boolean = false)
private class Stats(private val output: (String) -> Unit) {
    private val rows = mutableMapOf<Route, Row>()
    private val seconds = ArrayDeque<Sample>()
    private val minutes = ArrayDeque<Sample>()
    private val hours = ArrayDeque<Sample>()
    var merged = 0L
    var reserved = 0L
    val budgets = linkedMapOf<Any, BudgetGauge>()
    val intents = mutableMapOf<Intent, Long>()
    val feeIssues = mutableMapOf<FeeIssue, Long>()
    val cache = mutableMapOf<HistoryLookup, LongArray>()
    val subscriptions = mutableSetOf<Subscription>()
    var lost = 0L
    private var truncated = 0L
    val capacity = CapacityStats()
    val fees = FeeStats()
    val balances = BalanceStats()
    var now = 0L
    private var peakFlying = 0L
    private var flying = 0L
    val recent = ArrayDeque<String>()
    private var lastLimit = ""
    private var lastPrinted = -1000L

    private fun <K> MutableMap<K, Int>.decrement(key: K) {
        val n = (get(key) ?: return) - 1
        if (n == 0) remove(key) else put(key, n)
    }
    private fun expireMinute(s: Sample) {
        s.row.minute[s.index]--
        if (s.index == 1) {
            if (s.retry) s.row.retry60--
            if (s.duplicate) { s.row.duplicate60--; s.row.duplicateOrigins.decrement(s.detail) }
            s.row.sources.decrement(s.detail)
            s.key?.let { s.row.params.decrement(it) }
        }
    }
    fun advance(at: Long) {
        now = maxOf(now, at)
        capacity.advance(now)
        fees.advance(now)
        balances.advance(now)
        while (seconds.isNotEmpty() && seconds.first().time <= now - 1000)
            seconds.removeFirst().let { it.row.second[it.index]-- }
        while (minutes.isNotEmpty() && minutes.first().time <= now - 60_000) expireMinute(minutes.removeFirst())
        while (hours.isNotEmpty() && hours.first().time <= now - 3_600_000)
            hours.removeFirst().let { it.row.hour[it.index]-- }
    }
    fun count(tag: Tag, logical: Boolean, fingerprint: Long?) {
        if (hours.size >= 131072) {
            val old = hours.removeFirst()
            old.row.hour[old.index]--
            if (minutes.firstOrNull() === old) expireMinute(minutes.removeFirst())
            if (seconds.firstOrNull() === old) seconds.removeFirst().let { it.row.second[it.index]-- }
            truncated++
        }
        val row = rows.getOrPut(tag.route) { Row() }
        val i = if (logical) 0 else 1
        val detail = (if (tag.retry) "RETRY/" else "") + tag.source.name + "/" + tag.chart
        val item = Sample(now, row, i, fingerprint, detail, tag.retry)
        seconds.add(item)
        minutes.add(item)
        hours.add(item)
        row.second[i]++
        row.minute[i]++
        row.hour[i]++
        if (logical) { row.logical++; return }
        row.sent++
        if (tag.route == dryrun) capacity.record(now, Measure.SENT.name)
        flying++
        row.flying++
        peakFlying = maxOf(peakFlying, flying)
        row.maxFlying = maxOf(row.maxFlying, row.flying)
        row.peak = maxOf(row.peak, row.second[i])
        row.peakMinute = maxOf(row.peakMinute, row.minute[i])
        if (tag.retry) { row.retries++; row.retry60++ }
        row.sourceTotals[detail] = (row.sourceTotals[detail] ?: 0) + 1
        row.sources[detail] = (row.sources[detail] ?: 0) + 1
        if (fingerprint != null) {
            val previous = row.params[fingerprint] ?: 0
            if (previous > 0) {
                item.duplicate = true
                row.duplicates++
                row.duplicate60++
                row.duplicateOrigins[detail] = (row.duplicateOrigins[detail] ?: 0) + 1
            }
            row.params[fingerprint] = previous + 1
        }
    }
    private val dryrun = Route("REST", "order/dryrun")
    fun queuedCancellation(tag: Tag) {
        rows.getOrPut(tag.route) { Row() }.queueCancel++
        if (tag.route == dryrun) capacity.record(now, Measure.REST_QUEUE_CANCEL.name)
    }
    fun finishRequest(tag: Tag, result: Outcome, signal: Signal?, changes: List<Change>, reason: String?) {
        val row = rows.getOrPut(tag.route) { Row() }
        if (row.flying > 0) { row.flying--; flying-- }
        row.outcomes[result.ordinal]++
        if (result == Outcome.OK) for ((add, sub) in changes) {
            if (!add) subscriptions.remove(sub)
            else if (subscriptions.size < 8192) subscriptions.add(sub) else truncated++
        }
        if (reason != null) {
            row.reasons[reason] = (row.reasons[reason] ?: 0L) + 1
            if (tag.route == dryrun) when (reason) {
                "HTTP_429", "HTTP_423", "BUSINESS_REJECT", "NETWORK", "TIMEOUT" -> capacity.record(now, reason)
            }
        }
        if (signal != null) {
            row.limits++
            trigger("$tag $reason $signal")
        }
    }
    fun trigger(description: String) {
        lastLimit = "atMs=$now trigger=$description"
        if (recent.size == 8) recent.removeFirst()
        val snapshot = report()
        recent.addLast(snapshot)
        if (now - lastPrinted >= 1000) {
            lastPrinted = now
            runCatching { output(snapshot) }
        }
    }
    fun historyLine(line: String) { runCatching { output("HISTORY $line") } }
    fun periodic() { runCatching { output("PERIODIC " + report()) } }
    fun report() = buildString {
        appendLine("Tradovate elapsedMs=$now lost=$lost truncated=${truncated + capacity.trimmed + fees.trimmed + balances.trimmed} inFlight=$flying peakInFlight=$peakFlying active=${subscriptions.size} ${subscriptions.groupingBy { it.kind }.eachCount()} $lastLimit")
        appendLine("intentTotals=$intents sent/logical=1s/60s/3600s totals=diagnostic-session")
        if (feeIssues.isNotEmpty()) appendLine("feeIssueTotals=$feeIssues")
        append(fees.report(now))
        append(balances.report())
        append(capacity.report(now))
        val counts = rows.values
        fun outcomes(kind: Outcome) = counts.sumOf { it.outcomes[kind.ordinal] }
        appendLine("diagnosticTotals LOGICAL=${counts.sumOf { it.logical }} RESERVED=$reserved SENT=${counts.sumOf { it.sent }} SUCCESS=${outcomes(Outcome.OK)} FAILED=${outcomes(Outcome.FAILED)} TIMEOUT=${outcomes(Outcome.TIMEOUT)} CANCELLED=${outcomes(Outcome.CANCELLED)} QUEUE_CANCELLED=${counts.sumOf { it.queueCancel }} RETRY=${counts.sumOf { it.retries }} MERGED=$merged")

        budgets.values.forEachIndexed { i,g ->
            val u = g.usage
            appendLine("budget slot=${i+1} GlobalRequests1s=${u.second} GlobalRequests60s=${u.minute} GlobalRequests3600s=${u.total} GlobalRestRequests=${u.rest} GlobalWsRequests=${u.ws}")
            appendLine("GlobalWarningLevel=${u.pressure} GlobalWarningCount=${g.alerts} Global429Count=${g.limits} GlobalCooldownRemainingMs=${u.cooldownMs} GlobalNextReleaseMs=${u.nextReleaseMs} Late429Count=${g.late} RecoveryCount=${g.recoveries}")
            appendLine("DryrunUsed=${u.dryrun} DryrunRemaining=${DRYRUN_HOURLY_LIMIT-u.dryrun} DryrunBlocked=${g.dryBlocked} BackgroundDeferred=${g.deferred} BackgroundSkipped=${g.skipped} BlockedBeforeSend=${g.blocked+g.skipped+g.dryBlocked}")
            appendLine("BLOCKED=${g.blocked+g.skipped+g.dryBlocked} routePauses=${u.pausedRoutes}")
            appendLine("priorityTotals=P0/P1/P2/P3/P4=${g.classes.joinToString("/")} EmergencyRequests=${g.classes[0]} TradeRequests=${g.classes[1]} RiskRequests=${g.risk} QuotaPersistenceStatus=${u.persistence}")
        }
        val hourly = rows.entries.filter { it.value.hour[1] > 0 }.sortedByDescending { it.value.hour[1] }.take(10)
        appendLine("top10_3600=" + hourly.joinToString(" ") { "${it.key.transport}/${it.key.name}=${it.value.hour[1]}" })
        val ranked = rows.entries.filter { it.value.minute[1] > 0 }.sortedByDescending { it.value.minute[1] }.take(10)
        appendLine("top10_60=" + ranked.joinToString(" ") { "${it.key.transport}/${it.key.name}=${it.value.minute[1]}" })
        for (transport in listOf("REST", "WS")) {
            val group = rows.filterKeys { it.transport == transport }
            val total = group.values.sumOf { it.minute[1] }
            val all = group.values.sumOf { it.sent }
            appendLine("$transport sent=${group.values.sumOf { it.second[1] }}/$total/${group.values.sumOf { it.hour[1] }} logical=${group.values.sumOf { it.second[0] }}/${group.values.sumOf { it.minute[0] }}/${group.values.sumOf { it.hour[0] }}")
            for ((route, r) in group.entries.sortedByDescending { it.value.minute[1] }) {
                append("${route.name} sent=${r.second[1]}/${r.minute[1]}/${r.hour[1]} share60=${pct(r.minute[1].toLong(), total.toLong())}")
                append(" logical=${r.second[0]}/${r.minute[0]}/${r.hour[0]} total=${r.sent} share=${pct(r.sent, all)} logicalTotal=${r.logical}")
                append(" peak1/60=${r.peak}/${r.peakMinute} duplicate=${r.duplicates} retry=${r.retries} flight=${r.flying}/${r.maxFlying}")
                appendLine(" ok/fail/timeout/cancel=${r.outcomes.joinToString("/")} limits=${r.limits} sources60=${r.sources} sourcesTotal=${r.sourceTotals}" +
                    " duplicate60=${r.duplicate60} retry60=${r.retry60} duplicateSources60=${r.duplicateOrigins}" +
                    " queuedCancelTotal=${r.queueCancel} reasonsTotal=${r.reasons}")
            }
        }
        for ((kind, counts) in cache) appendLine("cache $kind hits=${counts[0]}/${counts.sum()} ${pct(counts[0], counts.sum())}")
    }
    private fun pct(n: Long, total: Long) = if (total == 0L) "-" else "${10000 * n / total / 100.0}%"
}
