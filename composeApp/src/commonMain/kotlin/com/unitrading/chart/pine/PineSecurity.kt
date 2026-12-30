package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.CmeElectronicSession
import com.unitrading.broker.Instrument
import com.unitrading.broker.OrderFlowSnapshot
import com.unitrading.broker.Timeframe
import com.unitrading.broker.cmeElectronicSessionAt
import com.unitrading.broker.regularBucketEnd
import com.unitrading.broker.usesCmeElectronicSession
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlin.time.TimeSource

internal const val MAX_SECURITY_FRAMES = 16
internal const val MAX_NON_HIGHER_FRAMES = 8
internal const val MAX_PINE_REQUEST_DEPTH = 8
internal const val PINE_STRICT_REQUESTS_INPUT = "indicator.strict_dynamic_requests"

internal class PineSecurityPending(val frame: Timeframe, val symbol: String? = null) : RuntimeException()

internal data class PineSecurityCapture(
    val name: String, val owner: String, val expression: PineExpr, val scope: String,
    val locals: Set<String>, val boolean: Boolean,
)

internal data class PineSecurityCapturePlan(
    val values: List<PineSecurityCapture>, val parents: Map<String, String>, val locals: Set<String>, val unsupported: Boolean,
)

internal data class PineRequestOrigin(
    val script: PineScript,
    val instrument: Instrument,
    val resolution: PineResolution,
    val candles: List<Candle>,
    val intervals: List<PineSecurityWindow>?,
    val budget: PineWorkBudget,
)

internal class PineExecutionMetrics {
    var sharedHits = 0L
    var historyHits = 0L
    var estimatedBytes = 0L
    var delayedHits = 0L
    var resumed = 0L
    var cacheSize = 0
    var cacheMiss = ""
    var targetNanos = 0L
    var reason = "更新当前柱"
    var chartBars = 0L
    var targetBars = 0L
    var checkpoints = 0L
    var targetEvaluations = 0L
    var collections = 0L
    var reclaimedHandles = 0L
    var reclaimedElements = 0L
    var sharedArrayElements = 0L
    var copiedArrays = 0L
    var copiedArrayElements = 0L
    var intrabarRows = 0L
    var drawingUpdates = 0L
    var unchangedDrawings = 0L
}

/** A single chart update owns mutable state. Only eligible confirmed numeric targets can use the local archive. */
internal class PineSecurityContext(
    val feeds: Map<Timeframe, List<Candle>>,
    val regular: Boolean = false,
    val electronic: Boolean = false,
    val replay: Boolean = false,
    val asOf: Long? = null,
    /** Only frames built from bars already revealed by replay may include a developing bar. */
    val replayPartialFrames: Set<Timeframe> = emptySet(),
    val unavailable: Map<Timeframe, String> = emptyMap(),
    val requested: MutableSet<Timeframe> = mutableSetOf(),
    val instruments: List<Instrument> = emptyList(),
    val crossFeeds: Map<Pair<String, Timeframe>, List<Candle>> = emptyMap(),
    val crossUnavailable: Map<Pair<String, Timeframe>, String> = emptyMap(),
    val crossRequested: MutableSet<Pair<String, Timeframe>> = mutableSetOf(),
    val footprintTape: OrderFlowSnapshot? = null,
    internal val targetCache: PineTargetCache? = null,
    /** Developing candles reconstructed from revealed replay bars, keyed by broker symbol and source frame. */
    val replayCrossPartialFrames: Set<Pair<String, Timeframe>> = emptySet(),
    private val chartBarCap: Int = Int.MAX_VALUE,
    val alertCalculation: Boolean = false,
    val externalData: PineExternalData = PineExternalData.Empty,
) {
    private class TargetResult(val chartSource: List<Candle>?, val series: PineTargetSeries, val delayed: Boolean = false) {
        // This cursor belongs to one request and snapshot. Sequential chart bars usually stay
        // in the same interval or move by one. For gaps and rewinds, search the sorted boundaries.
        private var cursor = -1
        fun lastMatching(value: Long, byStart: Boolean = false): Int {
            val windows = series.first
            fun boundary(i: Int): Long = if (byStart) windows[i].start else windows[i].end
            var lo = 0
            var hi = windows.size
            if (cursor < 0 || boundary(cursor) <= value) {
                lo = cursor + 1
                if (lo == hi || boundary(lo) > value) return cursor
                lo++
                if (lo == hi || boundary(lo) > value) {
                    cursor = lo - 1
                    return cursor
                }
            } else hi = cursor
            while (lo < hi) {
                val middle = (lo + hi) ushr 1
                if (boundary(middle) <= value) lo = middle + 1 else hi = middle
            }
            cursor = lo - 1
            return cursor
        }
    }

    private class PreparedBars(val candles: List<Candle>, last: () -> PineSecurityWindow,
        val strictlyOrdered: Boolean = false, windows: () -> List<PineSecurityWindow>) {
        val lastInterval by lazy(LazyThreadSafetyMode.NONE, last)
        val intervals by lazy(LazyThreadSafetyMode.NONE, windows)
    }

    private class PreparedFeed(val input: List<Candle>, val frame: Timeframe, val instrument: Instrument,
        val regular: Boolean, val acceptPartial: Boolean, val limit: Int, val bars: PreparedBars)

    private val results = mutableMapOf<PineTargetSite, TargetResult>()
    private val plans = mutableMapOf<Pair<String, Int>, PineTargetPlan>()
    private val staticResults = mutableMapOf<Pair<String, Int>, PineTargetSeries>()
    private val staticRequestStack = mutableSetOf<Pair<String, Int>>()
    private val preparedFeeds = mutableListOf<PreparedFeed>()
    val targetWarnings = linkedSetOf<String>()
    var executionMetrics: PineExecutionMetrics? = null
    private val delayedFrames = mutableSetOf<Timeframe>()
    private val historyUsesDeveloping = mutableSetOf<Timeframe>()
    // Only pure lower-timeframe calls may reuse the chart prefix. A single unsafe site,
    // including a request.security() on this feed, rules out the optimization.
    var lowerHistoryLimit = Int.MAX_VALUE
        private set
    private var resultScript: PineScript? = null
    private var prefixSites = emptySet<PineTargetSite>()
    // The expression is identified by its compiled call and lexical scope. Two calls
    // reading the same feed may evaluate different expressions and own different state.
    private data class WarmRequest(val scope: String, val call: Int, val depth: Int, val symbol: String,
        val frame: PineResolution, val regular: Boolean, val heikin: Boolean, val priceChart: PinePriceChart?,
        val series: PineDataKey?, val currency: String?)
    private var warmRequests: MutableSet<WarmRequest>? = null
    private var realtimeParents: BooleanArray? = null

    /** Copy the last successful update's history. A rejected tick must not prime a later retry. */
    fun beginRequestHistory(previous: PineSecurityContext?) {
        warmRequests = previous?.warmRequests?.toMutableSet()
        realtimeParents = null
    }

    /** Called before lookup, including same-period shortcuts and nested expressions. */
    fun checkDynamicRequest(call: PineExpr.Call, scope: String, instrument: Instrument,
        target: PineResolution, targetRegular: Boolean, heikin: Boolean, state: PineBarState, depth: Int,
        priceChart: PinePriceChart? = null, series: PineDataKey? = null, currency: String? = null) {
        if (depth > MAX_PINE_REQUEST_DEPTH) throw PineException("跨周期请求嵌套层数超过限制", call.line)
        val parents = realtimeParents ?: BooleanArray(MAX_PINE_REQUEST_DEPTH + 1).also { realtimeParents = it }
        // A nested expression can replay a whole target timeline on a single live tick.
        // Its historical target rows do not count as historical chart executions.
        parents[depth] = state.realtime || depth > 0 && parents[depth - 1]
        val key = WarmRequest(scope, call.id, depth, instrument.symbol, target, targetRegular, heikin, priceChart, series, currency)
        val seen = warmRequests ?: mutableSetOf<WarmRequest>().also { warmRequests = it }
        if (!parents[depth]) {
            if (series != null && seen.size >= 256 && key !in seen) throw PineException("外部请求上下文超过限制", call.line)
            seen.add(key)
        } else if (key !in seen) {
            val context = if (series == null) "${instrument.symbol} 的 ${target.period} 周期及相同时段和价格类型"
                else "${series.api} ${series.subject} ${series.field} ${series.period} $currency".trimEnd()
            throw PineException("严格动态请求检查：请先在历史柱上执行此表达式，读取 $context", call.line)
        }
    }
    private var chartWindows: PineChartWindows? = null
    var usesNestedRequests = false
        private set
    var nestedRequestsUseChartSource = false
        private set
    var usesMappedRequests = false
        private set
    var targetClose: Long? = null
        private set

    fun value(script: PineScript, call: PineExpr.Call, scopeKey: String, instrument: Instrument, chartFrame: Timeframe,
        chartBars: List<Candle>, chartBar: Int, state: PineBarState, target: PineResolution, expression: PineExpr,
        gaps: PineBarMerge, lookahead: PineBarMerge, foreground: Int, background: Int, inputs: Map<String, String>,
        checkCancelled: () -> Unit, origin: PineRequestOrigin, depth: Int, chartInstrument: Instrument = instrument,
        barsCount: Int = 0, chartSource: List<Candle>? = null, chartIntervals: List<PineSecurityWindow>? = null,
        targetRegular: Boolean = regular, alternateFeed: String? = null, heikinAshi: Boolean = false,
        priceChart: PinePriceChart? = null): Any? {
        usesMappedRequests = true
        val cross = origin.instrument.symbol != instrument.symbol
        val result = targetData(script, call, scopeKey, instrument, target, expression,
            foreground, background, inputs, checkCancelled, origin, depth, cross = cross,
            barsCount = barsCount, chartSource = chartSource, sourceIntervals = chartIntervals.takeIf { chartSource != null },
            targetRegular = targetRegular, alternateFeed = alternateFeed, heikinAshi = heikinAshi, priceChart = priceChart)
        // Proof applies only to an unchanged time grid. Keep append/rollover checks
        // conservative, including when just one site reads a developing price.
        if (lookahead == PineBarMerge.LOOKAHEAD_ON || target.aggregated || depth > 0 || alternateFeed != null) {
            if (!result.delayed || depth > 0 || alternateFeed != null || cross || target.aggregated)
                historyUsesDeveloping.add(target.sourceFrame)
            else delayedFrames.add(target.sourceFrame)
        }
        val (windows, values) = result.series
        fun missing() = script.securityTypes["$scopeKey:${call.id}"].pineMissingValue()
        if (windows.isEmpty() && priceChart != null) return missing()
        if (windows.isEmpty()) throw PineSecurityPending(target.sourceFrame, alternateFeed ?: instrument.symbol.takeIf { cross })
        val baseWindow = chartIntervals?.get(chartBar) ?: chartWindow(chartBars, chartBar, chartFrame, chartInstrument)
        val previous = if (chartBar > 0)
            chartIntervals?.get(chartBar - 1) ?: chartWindow(chartBars, chartBar - 1, chartFrame, chartInstrument) else null
        val previousEnd = previous?.end ?: Long.MIN_VALUE
        val realtimeBar = state.realtime || replay && chartBar == chartBars.lastIndex &&
            (depth == 0 || (asOf ?: baseWindow.start) < baseWindow.end) ||
            baseWindow.end == Long.MAX_VALUE && chartBar == chartBars.lastIndex && asOf != null
        if (baseWindow.end == Long.MAX_VALUE && !realtimeBar) return missing()
        val now = if (realtimeBar) (asOf ?: if (state.confirmed) baseWindow.end else baseWindow.start)
            .coerceIn(baseWindow.start, baseWindow.end) else baseWindow.end
        var index: Int
        if (target.nominalFrame.seconds < chartFrame.seconds) {
            // security() returns one intrabar per chart bar; the developing bar always uses the latest available one.
            index = if (realtimeBar) {
                if (gaps == PineBarMerge.GAPS_ON) result.lastMatching(now)
                else result.lastMatching(minOf(now, baseWindow.end - 1, if (replay && asOf != null) asOf - 1 else Long.MAX_VALUE), byStart = true)
            } else if (lookahead == PineBarMerge.LOOKAHEAD_ON) {
                val first = result.lastMatching(baseWindow.start - 1, byStart = true) + 1
                if (first < windows.size && windows[first].start < baseWindow.end && windows[first].end <= baseWindow.end) first else -1
            } else result.lastMatching(baseWindow.end)
            if (index >= 0 && windows[index].start < baseWindow.start && gaps == PineBarMerge.GAPS_ON) index = -1
            if (!realtimeBar && lookahead == PineBarMerge.LOOKAHEAD_ON && index < 0 && gaps == PineBarMerge.GAPS_OFF)
                index = result.lastMatching(baseWindow.start)
        } else if (realtimeBar) {
            if (depth == 0 && !replay && asOf != null && !state.confirmed) {
                val active = windows.last().takeIf { it.start <= now }
                    ?: windows.getOrNull(result.lastMatching(now, byStart = true))
                if (active != null && active.end > now && active.end <= baseWindow.end)
                    targetClose = minOf(targetClose ?: Long.MAX_VALUE, active.end)
            }
            if (gaps == PineBarMerge.GAPS_OFF) {
                // A feed can already include the next target's first tick while the chart
                // delivers the previous closing tick. Time windows are half open.
                val limit = minOf(now, baseWindow.end - 1, if (replay && asOf != null) asOf - 1 else Long.MAX_VALUE)
                index = result.lastMatching(limit, byStart = true)
            } else {
                // On a realtime bar, lookahead cannot turn an unconfirmed target into a confirmed one.
                index = result.lastMatching(now)
                if (index >= 0 && previousEnd >= windows[index].end) index = -1
            }
        } else if (lookahead == PineBarMerge.LOOKAHEAD_ON) {
            index = result.lastMatching(baseWindow.start, byStart = true)
            if (gaps == PineBarMerge.GAPS_ON && index >= 0 && previous != null && previous.start >= windows[index].start) index = -1
        } else {
            index = result.lastMatching(now)
            if (gaps == PineBarMerge.GAPS_ON && index >= 0 && previousEnd >= windows[index].end) index = -1
        }
        return values.getOrNull(index) ?: missing()
    }

    /** Only newly confirmed Seeds rows are visible. Never forward-fill a gap or
     * allow a chart request for an identically named ticker to satisfy a seed. */
    fun seedValue(script: PineScript, call: PineExpr.Call, scopeKey: String, feed: PineSeedFeed,
        expression: PineExpr, foreground: Int, background: Int, inputs: Map<String, String>,
        checkCancelled: () -> Unit, origin: PineRequestOrigin, depth: Int, barsCount: Int,
        window: PineSecurityWindow, previousEnd: Long?, state: PineBarState): Any? {
        usesMappedRequests = true
        val result = targetData(script, call, scopeKey, feed.instrument, feed.resolution, expression,
            foreground, background, inputs, checkCancelled, origin, depth, completeOnly = true,
            cross = true, barsCount = barsCount, seedRows = feed.rows, targetRegular = false)
        val now = minOf(window.end, asOf ?: if (state.realtime && !state.confirmed) window.start else Long.MAX_VALUE)
        val index = result.lastMatching(now)
        return if (index < 0 || result.series.first[index].end <= (previousEnd ?: window.start))
            script.securityTypes["$scopeKey:${call.id}"].pineMissingValue()
        else result.series.second[index]
    }

    fun previousBarsCanSeeDeveloping(frame: Timeframe, sameGrid: Boolean = false): Boolean =
        frame in historyUsesDeveloping || !sameGrid && frame in delayedFrames

    fun retainHistoricalRequests(previous: PineSecurityContext) {
        historyUsesDeveloping.addAll(previous.historyUsesDeveloping)
        delayedFrames.addAll(previous.delayedFrames)
        lowerHistoryLimit = minOf(lowerHistoryLimit, previous.lowerHistoryLimit)
        usesMappedRequests = usesMappedRequests || previous.usesMappedRequests
        usesNestedRequests = usesNestedRequests || previous.usesNestedRequests
        nestedRequestsUseChartSource = nestedRequestsUseChartSource || previous.nestedRequestsUseChartSource
    }

    fun intrabars(
        script: PineScript, call: PineExpr.Call, scopeKey: String, instrument: Instrument, chartFrame: Timeframe,
        chartBars: List<Candle>, chartBar: Int, state: PineBarState, target: PineResolution, expression: PineExpr,
        foreground: Int, background: Int, inputs: Map<String, String>, checkCancelled: () -> Unit,
        origin: PineRequestOrigin, depth: Int, chartInstrument: Instrument = instrument, sameContext: Boolean = false, barsCount: Int = 0,
        chartIntervals: List<PineSecurityWindow>? = null, targetRegular: Boolean = regular, alternateFeed: String? = null, heikinAshi: Boolean = false,
        priceChart: PinePriceChart? = null,
    ): List<Any?> {
        usesMappedRequests = true
        val (windows, values) = targetData(script, call, scopeKey, instrument, target, expression, foreground, background,
            inputs, checkCancelled, origin, depth, completeOnly = true, chartSource = chartBars.takeIf { sameContext },
            cross = origin.instrument.symbol != instrument.symbol, barsCount = barsCount,
            sourceIntervals = chartIntervals.takeIf { sameContext }, targetRegular = targetRegular, alternateFeed = alternateFeed, heikinAshi = heikinAshi, priceChart = priceChart).series
        val base = chartIntervals?.get(chartBar) ?: chartWindow(chartBars, chartBar, chartFrame, chartInstrument)
        // Replay uses only completed intrabars, even when a feed contains the finished future candle.
        val now = when {
            replay -> minOf(base.end, asOf ?: base.start)
            state.realtime && !state.confirmed -> minOf(base.end, asOf ?: base.start)
            else -> base.end
        }
        // Multiple synthetic bars may share the opening time. Find the first
        // matching interval, not an arbitrary member of a group of equal keys.
        var first = 0
        var upper = windows.size
        while (first < upper) {
            val mid = (first + upper) ushr 1
            if (windows[mid].start < base.start) first = mid + 1 else upper = mid
        }
        // Both boundaries are monotone (checked in evaluateTarget). Repeated reads of
        // large windows need not scan the same intrabars to find the right edge.
        val developing = !replay && state.realtime && !state.confirmed
        var end = first
        var high = windows.size
        while (end < high) {
            val mid = (end + high) ushr 1
            val w = windows[mid]
            val included = w.start < base.end && if (developing) w.start <= now && w.end <= base.end else w.end <= now
            if (included) end = mid + 1 else high = mid
        }
        return if (first == end) emptyList() else values.subList(first, end)
    }

    /**
     * A static request referenced by another expression keeps its original chart context.
     * Evaluate it on the chart timeline once and align its results to the outer interval.
     */
    fun staticRequestValue(
        origin: PineRequestOrigin, call: PineExpr.Call, scopeKey: String, interval: PineSecurityWindow,
        foreground: Int, background: Int, inputs: Map<String, String>, checkCancelled: () -> Unit,
    ): Any? {
        val site = scopeKey to call.id
        val (windows, values) = staticResults.getOrPut(site) {
            if (staticResults.size >= 32 || staticRequestStack.size >= MAX_PINE_REQUEST_DEPTH || !staticRequestStack.add(site))
                throw PineException("静态跨周期请求的依赖超过限制", call.line)
            try {
                val capture = origin.script.staticRequestCaptures["$scopeKey:${call.id}"]
                if (capture?.unsupported == true) throw PineException("静态请求依赖可变的局部变量", call.line)
                val plan = pineSecurityScript(origin.script, call, scopeKey, call, capture)
                val frame = origin.resolution.nominalFrame
                val chart = origin.candles
                val chartIntervals = origin.intervals ?: chart.indices.map { chartWindow(chart, it, frame, origin.instrument) }
                val count = if (asOf == null) chart.size else chartIntervals.indexOfFirst {
                    if (replay) it.start >= asOf else it.start > asOf
                }.let { if (it < 0) chart.size else it }
                val actual = chartIntervals.subList(0, count)
                val runtime = PineRuntime(plan.script, chart.subList(0, count), origin.instrument, frame, foreground, background,
                    true, inputs, checkCancelled, this, frameResolution = origin.resolution, frameWindows = actual,
                    sessionRegular = regular, requestOrigin = origin)
                val exporter = PineSecurityExporter(call.line)
                val results = actual.indices.map { index ->
                    checkCancelled()
                    val last = index == actual.lastIndex
                    val confirmed = !last || asOf == null || actual[index].end <= asOf
                    runtime.step(index, PineBarState(last = last, confirmed = confirmed, realtime = !replay && !confirmed))
                    exporter.snapshot(runtime, runtime.evaluateSecurityExpression(call, scopeKey, capture))
                }
                actual to results
            } finally {
                staticRequestStack.remove(site)
            }
        }
        val cutoff = asOf ?: Long.MAX_VALUE
        val end = minOf(interval.end, cutoff)
        var low = 0
        var high = windows.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (minOf(windows[mid].end, cutoff) <= end) low = mid + 1 else high = mid
        }
        return values.getOrNull(low - 1) ?: origin.script.securityTypes["$scopeKey:${call.id}"].pineMissingValue()
    }

    private var indicatorChartFrame: Timeframe? = null

    /** Count physical feeds (including a restored prefix) relative to the original chart, never
     * to a nested request. Extra slots are for coarser bars only, regardless of call order. */
    internal fun trackFeed(source: Timeframe, crossSymbol: String?, frame: Timeframe, line: Int) {
        val key = crossSymbol?.let { it to source }
        if (if (key == null) source in requested else key in crossRequested) return
        val base = (indicatorChartFrame ?: frame).seconds
        if (source.seconds <= base && requested.count { it.seconds <= base } +
            crossRequested.count { it.second.seconds <= base } >= MAX_NON_HIGHER_FRAMES)
            throw PineException("同周期与低周期合计最多读取 $MAX_NON_HIGHER_FRAMES 组品种周期数据", line)
        if (requested.size + crossRequested.size >= MAX_SECURITY_FRAMES)
            throw PineException("每个指标最多同时读取 $MAX_SECURITY_FRAMES 组品种周期数据", line)
        if (key == null) requested.add(source) else crossRequested.add(key)
    }

    private fun requireFeed(source: Timeframe, symbol: String, cross: Boolean, frame: Timeframe, line: Int): List<Candle> {
        trackFeed(source, symbol.takeIf { cross }, frame, line)
        val key = symbol to source
        val message = if (cross) crossUnavailable[key] else unavailable[source]
        message?.let { throw PineException(it, line) }
        val feed = if (cross) crossFeeds[key] else feeds[source]
        return feed?.takeIf { it.isNotEmpty() } ?: throw PineSecurityPending(source, symbol.takeIf { cross })
    }

    fun indicatorBars(target: PineResolution, chartBars: List<Candle>, chartFrame: Timeframe, instrument: Instrument,
        latest: Long, line: Int, checkCancelled: () -> Unit, historyLimit: Int = MAX_PINE_BARS): Pair<List<Candle>, List<PineSecurityWindow>> {
        if (replay && asOf == null) throw PineException("回放时间尚不可用，无法安全读取跨周期数据", line)
        val source = target.sourceFrame
        val sameFeed = source == chartFrame
        indicatorChartFrame = chartFrame
        val input = if (sameFeed) chartBars else requireFeed(source, instrument.symbol, false, chartFrame, line)
        val data = prepareBars(input, source, instrument, sameFeed || source in replayPartialFrames, checkCancelled, historyLimit)
        val end = data.intervals.indexOfFirst { it.start >= latest }.let { if (it < 0) data.candles.size else it }
        val candles = data.candles.subList(0, end)
        if (!target.aggregated) return candles to data.intervals.subList(0, end)
        val entries = pineAggregateCalendar(candles, target, instrument.symbol, regular, latest, line, usesCmeElectronicSession(instrument))
        return entries.map { it.candle } to entries.map { it.window }
    }

    private fun targetData(
        script: PineScript, call: PineExpr.Call, scopeKey: String, instrument: Instrument, target: PineResolution,
        expression: PineExpr, foreground: Int, background: Int, inputs: Map<String, String>,
        checkCancelled: () -> Unit, origin: PineRequestOrigin, depth: Int,
        completeOnly: Boolean = false, chartSource: List<Candle>? = null, cross: Boolean = false,
        barsCount: Int = 0, sourceIntervals: List<PineSecurityWindow>? = null,
        targetRegular: Boolean = regular, alternateFeed: String? = null, heikinAshi: Boolean = false,
        priceChart: PinePriceChart? = null, seedRows: PinePriceBars? = null,
    ): TargetResult {
        if (replay && asOf == null) throw PineException("回放时间尚不可用，无法安全读取跨周期数据", call.line)
        if (resultScript !== origin.script) {
            if (resultScript != null) prefixSites = emptySet()
            results.clear()
            plans.clear()
            staticResults.clear()
            resultScript = origin.script
        }
        val useOrigin = priceChart == null && depth > 0 && !cross && alternateFeed == null && target == origin.resolution
        if (useOrigin) nestedRequestsUseChartSource = true
        val localSource = chartSource ?: origin.candles.takeIf { useOrigin }
        val localIntervals = sourceIntervals ?: origin.intervals.takeIf { chartSource == null && useOrigin }
        val feedSymbol = alternateFeed ?: instrument.symbol
        val routed = cross || alternateFeed != null
        val site = PineTargetSite(scopeKey, call.id, target, completeOnly, feedSymbol, barsCount, heikinAshi, priceChart)
        val cached = results[site]
        if (cached != null && cached.chartSource === localSource) return cached
        val source = target.sourceFrame
        // Sites reached only before a restored checkpoint still count against the same limit.
        if (cached == null && site !in prefixSites &&
            results.size + prefixSites.count { it !in results } >= 32)
            throw PineException("跨周期表达式上下文超过限制", call.line)
        val reconstructed = if (routed) (feedSymbol to source) in replayCrossPartialFrames else source in replayPartialFrames
        val acceptPartial = replay && !completeOnly && (localSource != null || reconstructed)
        val limit = minOf(chartBarCap, maxOf(MAX_PINE_BARS, minOf(barsCount, MAX_PINE_EXTENDED_BARS)))
        val external = seedRows ?: priceChart?.let {
            externalData.synthetic[PineSyntheticFeed(instrument.symbol, target, targetRegular, it)] ?: throw PineException(
                "当前行情源没有 ${instrument.symbol} 的 ${it.type.name} 非标准图表数据（${target.period}）", call.line)
        }
        val input = external?.candles ?: localSource ?: requireFeed(source, feedSymbol, routed, origin.resolution.nominalFrame, call.line)
        val supplied = external?.let { preparePriceBars(it, limit, origin) } ?: localIntervals?.let { intervals ->
            val first = if (replay && asOf != null) intervals.indexOfFirst {
                if (acceptPartial) it.start >= asOf else it.end > asOf
            } else -1
            val end = if (first < 0) input.size else first
            val start = maxOf(0, end - limit)
            PreparedBars(input.subList(start, end), { intervals[end - 1] }) { intervals.subList(start, end) }
        }
        val raw = supplied ?: preparedFeeds.firstOrNull {
            it.input === input && it.frame == source && it.instrument == instrument && it.regular == targetRegular &&
                it.acceptPartial == acceptPartial && it.limit == limit
        }?.bars ?: prepareBars(input, source, instrument, acceptPartial, checkCancelled, limit, targetRegular).also {
            if (preparedFeeds.size < 32) preparedFeeds.add(PreparedFeed(input, source, instrument, targetRegular, acceptPartial, limit, it))
        }
        val expressionSite = scopeKey to call.id
        fun createPlan() = pineSecurityScript(origin.script, expression, scopeKey, call)
        val plan = plans.getOrPut(expressionSite) {
            targetCache?.plan(origin.script, expressionSite, ::createPlan) ?: createPlan()
        }
        val shareCalendar = targetCache != null && !replay && supplied == null && !plan.intrabar &&
            !plan.nested && !heikinAshi && (target.unit == PineResolutionUnit.WEEK || target.unit == PineResolutionUnit.MONTH)
        val data = if (!shareCalendar) raw else {
            val (bars, intervals) = PineSharedTargets.calendar(instrument, target, targetRegular, electronic,
                raw.candles, executionMetrics) {
                pineAggregateCalendar(raw.candles, target, instrument.symbol, targetRegular, asOf, call.line,
                    usesCmeElectronicSession(instrument))
            }
            if (bars.isEmpty()) throw PineException("跨周期历史数据不足", call.line)
            PreparedBars(bars, { intervals.last() }) { intervals }
        }
        val lower = target.nominalFrame.seconds < origin.resolution.nominalFrame.seconds
        val plainLower = lower && completeOnly && !routed && !heikinAshi && !replay && asOf != null &&
            scopeKey == "root" && depth == 0 && localSource == null && targetRegular == regular &&
            target.isIntraday && origin.resolution.isIntraday && data.strictlyOrdered &&
            !script.usesWallClock && plan.lowerColumns > 0
        if (lower) {
            val effectiveLimit = if (barsCount == 0) limit else minOf(limit, barsCount)
            lowerHistoryLimit = if (plainLower) minOf(lowerHistoryLimit, effectiveLimit) else 0
        }
        if (plan.nested) usesNestedRequests = true
        val peer = cross && target == origin.resolution && target.isIntraday
        val peerResume = priceChart == null && peer && plan.peerIncremental && alternateFeed == null && !heikinAshi &&
            targetRegular == regular && !completeOnly && barsCount == 0 && depth == 0
        // One unsafe site is enough to invalidate the shared chart prefix for this frame.
        if (peer && !peerResume) historyUsesDeveloping.add(source)
        val ordinary = depth == 0 && !completeOnly && !heikinAshi && !routed && !target.aggregated &&
            supplied == null && !lower && !replay && targetRegular == regular && !script.usesWallClock
        val incremental = peerResume || (plan.incremental && barsCount == 0 && !completeOnly && scopeKey == "root") ||
            (ordinary && plan.resumeFunction && barsCount == 0)
        val delayed = ordinary && (plan.closedPrices || plan.delayedResult)
        fun evaluate(prior: PineTargetEvaluation? = null, retainTicks: Boolean = false, rows: PreparedBars = data): PineTargetEvaluation {
            // A parent evaluation already includes its nested requests.
            val start = if (depth == 0 && executionMetrics != null) TimeSource.Monotonic.markNow() else null
            val result = evaluateTarget(plan.script, call, scopeKey, instrument, target, expression, foreground,
                background, inputs, checkCancelled, rows, barsCount, supplied != null || shareCalendar, origin, depth, targetRegular,
                prior, retainTicks, incremental, heikinAshi, priceChart)
            if (start != null) executionMetrics?.let { it.targetNanos += start.elapsedNow().inWholeNanoseconds }
            return result
        }
        val series = when {
            data.candles.isEmpty() -> {
                if (!completeOnly && priceChart == null) throw PineSecurityPending(source, feedSymbol.takeIf { routed })
                emptyList<PineSecurityWindow>() to emptyList()
            }
            targetCache != null && (!target.aggregated || shareCalendar) && !script.usesWallClock && !plan.nested && supplied == null -> {
                val confirmed = asOf == null || data.lastInterval.end <= asOf
                // Nested requests and supplied feeds bypass this cache. Invalidate only targets
                // that actually read metadata, preserving unrelated requests' varip checkpoints.
                val metadataKey = if (plan.readsMetadata && metadataFor(instrument.symbol) != null) externalData.cacheKey else null
                val signature = PineTargetSignature(origin.script, instrument, targetRegular, electronic, confirmed,
                    foreground, background, inputs, replay,
                    mainTickerId = origin.instrument.symbol, mainPeriod = origin.resolution.period, alertCalculation = alertCalculation,
                    metadataKey = metadataKey, calendarWindows = if (shareCalendar) data.intervals else null)
                // Do not touch storage on a hot tick. Only the first lookup of a fixed
                // target can read a result, never a live runtime, seed or drawing.
                val history = if (depth == 0 && plan.numericHistory && !routed && !replay && !alertCalculation &&
                    localSource == null && asOf != null && barsCount == 0 && confirmed && data.strictlyOrdered)
                    targetCache.coldHistory(site) else null
                if (plainLower) {
                    val sample = if (barsCount == 0) data.candles else pineReplaySample(data.candles, barsCount)
                    targetCache.lowerSeries(site, signature, sample, checkNotNull(asOf), plan.lowerColumns) { resume ->
                        // The accepted expressions read the current row only. Reuse the regular
                        // interpreter and its work budget, with no previous runtime or array handles.
                        val rows = if (resume == 0) data else prepareBars(sample.subList(resume, sample.size),
                            source, instrument, false, checkCancelled, limit, targetRegular)
                        if (history == null || resume != 0) evaluate(rows = rows).series
                        else history.series(site, signature, data.candles, data.intervals, executionMetrics) {
                            evaluate(rows = rows)
                        }.series
                    }
                } else targetCache.series(site, signature, data.candles, asOf, peer = peerResume,
                    closedPrices = ordinary && plan.closedPrices, checkpointLost = {
                    targetWarnings.add("跨周期盘中状态超过缓存预算或已淘汰，后续更新会从可用历史重建 varip 状态。")
                }) { previous ->
                    if (history != null && previous == null && plan.projection == null)
                        history.series(site, signature, data.candles, data.intervals, executionMetrics) {
                            evaluate(retainTicks = incremental)
                        }
                    else if (ordinary && plan.projection != null && barsCount == 0 && localSource == null && previous == null)
                        PineSharedTargets.projection(instrument, target, targetRegular, electronic, data.candles,
                            plan.projection, executionMetrics) { evaluate() }
                    else evaluate(previous, retainTicks = (plan.intrabar || incremental) && !replay && asOf != null)
                }
            }
            else -> {
                if (plan.intrabar && !replay && asOf != null) targetWarnings.add(
                    "此跨周期请求使用完整重算。嵌套、周月聚合、墙钟表达式或未缓存的数据源无法保留目标 varip 的盘中连续性。")
                evaluate().series
            }
        }
        return TargetResult(localSource, series, delayed).also { results[site] = it }
    }

    private fun evaluateTarget(script: PineScript, call: PineExpr.Call, scopeKey: String, instrument: Instrument, target: PineResolution,
        expression: PineExpr, foreground: Int, background: Int, inputs: Map<String, String>, checkCancelled: () -> Unit,
        source: PreparedBars, barsCount: Int, alreadyAggregated: Boolean, origin: PineRequestOrigin, depth: Int, targetRegular: Boolean,
        prior: PineTargetEvaluation?, retainTicks: Boolean, incremental: Boolean, heikinAshi: Boolean,
        priceChart: PinePriceChart? = null,
    ): PineTargetEvaluation {
        executionMetrics?.let { it.targetEvaluations++ }
        val bars: List<Candle>
        val intervals: List<PineSecurityWindow>
        if (target.aggregated && !alreadyAggregated) {
            val entries = pineAggregateCalendar(source.candles, target, instrument.symbol, targetRegular, asOf, call.line,
                usesCmeElectronicSession(instrument))
            bars = entries.map { it.candle }
            intervals = entries.map { it.window }
        } else {
            bars = source.candles
            intervals = source.intervals
        }
        if (bars.isEmpty()) throw PineException("跨周期历史数据不足", call.line)
        if ((1 until intervals.size).any { i -> intervals[i - 1].start > intervals[i].start || intervals[i - 1].end > intervals[i].end })
            throw PineException("跨周期 K 线时间顺序无效", call.line)
        val first = if (barsCount == 0) 0 else maxOf(0, bars.size - barsCount)
        val sample = bars.subList(first, bars.size).let {
            if (retainTicks && !(it is PineBarSnapshot && it.cacheable)) it.toList() else it
        }
        val windows = intervals.subList(first, intervals.size).let { if (retainTicks) it.toList() else it }
        val checkpoint = prior?.checkpoint
        val resume = checkpoint?.nextBar ?: 0
        val oldSize = prior?.series?.first?.size ?: 0
        val data = ArrayList<Any?>(sample.size)
        prior?.series?.second?.subList(0, resume)?.let(data::addAll)
        // On another tick of the same open bar the committed state is unchanged. Fork it once
        // for the speculative calculation, leaving the original available for the next update.
        val sameOpen = incremental && checkpoint != null && resume == sample.lastIndex &&
            asOf != null && windows.last().end > asOf
        val runtime = checkpoint?.runtime?.checkpoint(sample, this, windows, origin, checkCancelled)
            ?: PineRuntime(script, sample, instrument, target.nominalFrame, foreground, background, false, inputs,
                checkCancelled, this, frameResolution = target, frameWindows = windows, sessionRegular = targetRegular,
                requestOrigin = origin, requestDepth = depth + 1, priceChart = priceChart,
                heikin = if (heikinAshi) PineHeikinPrices.start(bars, first, origin.budget, call.line, checkCancelled) else null)
        val exporter = PineSecurityExporter(call.line, data)
        var seeds = checkpoint?.seeds ?: PineIntrabarState.Empty
        var committedBars = resume
        for (index in resume until sample.size) {
            checkCancelled()
            val last = index == sample.lastIndex
            val confirmed = !last || asOf == null || windows[index].end <= asOf
            val revisiting = index == resume && resume < oldSize
            val realtime = !replay && (!confirmed || revisiting)
            val active = if (retainTicks && !confirmed && !sameOpen) runtime.checkpoint(sample, this, windows) else runtime
            active.step(index, PineBarState(last = last, new = !revisiting, confirmed = confirmed, realtime = realtime), seeds)
            val value = active.evaluateSecurityExpression(expression, scopeKey, script.securityCaptures["$scopeKey:${call.id}"])
            data.add(exporter.snapshot(active, value, allowCollection = call.name == "request.security"))
            if (retainTicks && !incremental && (realtime || seeds !== PineIntrabarState.Empty)) seeds = active.intrabarValues(seeds)
            if (confirmed) committedBars = index + 1
        }
        val saved = when {
            !retainTicks -> null
            sameOpen -> checkNotNull(checkpoint).copy(calculationFeed = sample)
            else -> PineTargetCheckpoint(runtime, committedBars, seeds, runtime.parkTargetState() + seeds.checkpointBytes(),
                calculationFeed = sample.takeIf { incremental })
        }
        return PineTargetEvaluation(windows to data, saved)
    }

    /** Seed and price-based feeds supply their own timestamps. The cutoff is
     * applied before the history limit so future rows cannot displace older data. */
    private fun preparePriceBars(rows: PinePriceBars, limit: Int, origin: PineRequestOrigin): PreparedBars {
        val chartEnd = origin.intervals?.lastOrNull()?.end ?: chartWindow(origin.candles, origin.candles.lastIndex,
            origin.resolution.nominalFrame, origin.instrument).end
        val end = rows.completedCount(minOf(chartEnd, asOf ?: Long.MAX_VALUE))
        val start = maxOf(0, end - limit)
        return PreparedBars(rows.candles.subList(start, end), { rows.windows[end - 1] }) { rows.windows.subList(start, end) }
    }

    private fun prepareBars(input: List<Candle>, source: Timeframe, instrument: Instrument, acceptPartial: Boolean,
        checkCancelled: () -> Unit, limit: Int, targetRegular: Boolean = regular): PreparedBars {
        val orderedInput = if (input is PineBarSnapshot) input.strictlyOrdered
            else (1 until input.size).all { input[it - 1].timeMs < input[it].timeMs }
        val sorted = if (orderedInput) input else input.sortedBy { it.timeMs }.distinctBy { it.timeMs }
        // ETH daily bars carry UTC trading-date labels. A broker may also send a row for
        // a skipped holiday inside the next trading day's session. Exclude it before
        // replay visibility, history offsets, calendar aggregation and cache selection.
        val skipped = if (source == Timeframe.D1 && !targetRegular && usesCmeElectronicSession(instrument))
            pineCmeSchedule(instrument.symbol)?.skippedDates.orEmpty() else emptySet()
        val ordered = if (skipped.any { date -> sorted.binarySearchBy(date) { utcPineTradingDate(it.timeMs) } >= 0 }) {
            targetWarnings.add("${instrument.symbol} · 已按交易日历忽略非交易日的额外日线。")
            sorted.filterNot { utcPineTradingDate(it.timeMs) in skipped }
        } else sorted
        val cursor = PineSecurityWindows(instrument, targetRegular, electronic)
        if (!replay || asOf == null) {
            val bars = pineReplaySample(ordered, limit)
            return PreparedBars(bars, { cursor.window(bars.last(), source) }, orderedInput) { bars.map { cursor.window(it, source) } }
        }
        // Walk backwards through the feed to retain the same last visible bars without materializing earlier history.
        val bars = mutableListOf<Candle>()
        val intervals = mutableListOf<PineSecurityWindow>()
        for (index in ordered.indices.reversed()) {
            if (index % 512 == 0) checkCancelled()
            val bar = ordered[index]
            val window = cursor.window(bar, source)
            if (window.end <= asOf || acceptPartial && window.start < asOf) {
                bars.add(bar)
                intervals.add(window)
                if (bars.size == limit) break
            }
        }
        bars.reverse()
        intervals.reverse()
        return PreparedBars(bars, { intervals.last() }) { intervals }
    }

    /**
     * Historical lookahead_off selects only targets ending at or before the parent close.
     * Compare the entire contributing prefix, including warm-up bars before the chart starts.
     * A moving target history limit, unordered feed, or out-of-range replay clock invalidates it.
     */
    fun confirmedTargetPrefix(frames: Set<Timeframe>, instrument: Instrument, cutoff: Long): Map<Timeframe, List<Candle>>? {
        if (frames.isEmpty() || externalData !== PineExternalData.Empty || alertCalculation || usesNestedRequests ||
            targetWarnings.isNotEmpty() || (if (asOf == null) replay else asOf < cutoff)) return null
        val cursor = PineSecurityWindows(instrument, regular, electronic)
        return frames.associateWith { frame ->
            if (frame in unavailable) return null
            val source = feeds[frame] ?: return null
            val cap = minOf(chartBarCap, MAX_PINE_BARS)
            if (source.isEmpty() || source.size > cap) return null
            val ordered = if (source is PineBarSnapshot) source.strictlyOrdered
                else (1 until source.size).all { source[it - 1].timeMs < source[it].timeMs }
            if (!ordered) return null
            val insertion = source.binarySearchBy(cutoff) { it.timeMs }
            var end = if (insertion >= 0) insertion else -insertion - 1
            while (end > 0 && cursor.window(source[end - 1], frame).end > cutoff) end--
            source.subList(0, end)
        }
    }

    // A limited request can shift its entire sample when another candle arrives. Only
    // external, unchanged target feeds may keep a chart prefix. Preserve subscriptions
    // and lookahead invalidation flags even when the request is conditional in the tail.
    internal class FixedFeeds(
        val sites: Set<PineTargetSite>,
        val rows: Map<Timeframe, List<Candle>>,
        val cross: Map<Pair<String, Timeframe>, List<Candle>>,
        val instruments: List<Instrument>,
        val developing: Set<Timeframe>,
        val delayed: Set<Timeframe>,
        val from: Long, val until: Long, val cap: Int,
    ) {
        val calendar = com.unitrading.broker.CmeTradingCalendars.snapshots.value
        val bytes get() = (rows.values.sumOf { it.size } + cross.values.sumOf { it.size }) * 112L
    }

    internal fun fixedFeeds(): FixedFeeds? {
        val now = asOf ?: return null
        val types = resultScript?.securityTypes ?: return null
        // A new target runtime can allocate fresh array or record identities. They cannot
        // be spliced into a prefix whose chart variables still alias the old handles.
        fun scalar(type: PineSecurityType?): Boolean = when (type) {
            is PineSecurityType.Tuple -> type.items.all(::scalar)
            is PineSecurityType.Value -> type.kind in pineIntrabarScalarTypes
            PineSecurityType.BooleanValue -> true
            null -> false
        }
        if (replay || alertCalculation || externalData !== PineExternalData.Empty || !usesMappedRequests ||
            usesNestedRequests || targetWarnings.isNotEmpty() || results.isEmpty() || lowerHistoryLimit != Int.MAX_VALUE ||
            plans.values.any { it.intrabar || it.nested || it.readsMetadata } ||
            results.any { (site, result) ->
                result.chartSource != null || site.priceChart != null || site.heikinAshi ||
                    !scalar(types["${site.scope}:${site.call}"]) ||
                    site.resolution.aggregated && site.resolution.unit == PineResolutionUnit.DAY ||
                    result.series.first.isEmpty()
            }) return null
        // Crossing a target close may change a value without changing its OHLCV.
        val until = results.values.map { it.series.first.last().end }.filter { it > now }.minOrNull() ?: Long.MAX_VALUE
        var remaining = 12L * 1024 * 1024
        fun retained(data: List<Candle>?): List<Candle>? {
            if (data.isNullOrEmpty() || data.size > MAX_PINE_EXTENDED_BARS) return null
            remaining -= data.size * 112L
            if (remaining < 0) return null
            return if (data is PineBarSnapshot && data.cacheable && data.retainedRows == data.size) data else data.toList()
        }
        return FixedFeeds(results.keys.toSet(), requested.associateWith { retained(feeds[it]) ?: return null },
            crossRequested.associateWith { retained(crossFeeds[it]) ?: return null }, instruments.toList(),
            historyUsesDeveloping.toSet(), delayedFrames.toSet(), now, until, chartBarCap)
    }

    internal fun matches(fixed: FixedFeeds): Boolean {
        val now = asOf ?: return false
        if (replay || alertCalculation || now < fixed.from || now >= fixed.until ||
            fixed.calendar !== com.unitrading.broker.CmeTradingCalendars.snapshots.value ||
            externalData !== PineExternalData.Empty || fixed.cap != chartBarCap || instruments != fixed.instruments) return false
        return fixed.rows.all { (key, rows) -> key !in unavailable && feeds[key] == rows } &&
            fixed.cross.all { (key, rows) -> key !in crossUnavailable && crossFeeds[key] == rows }
    }

    internal fun restore(fixed: FixedFeeds) {
        prefixSites = fixed.sites
        usesMappedRequests = true
        requested.addAll(fixed.rows.keys)
        crossRequested.addAll(fixed.cross.keys)
        historyUsesDeveloping.addAll(fixed.developing)
        delayedFrames.addAll(fixed.delayed)
    }

    fun restoreMappedRequests(frames: Set<Timeframe>) {
        usesMappedRequests = true
        requested.addAll(frames)
    }

    fun chartWindow(chartBars: List<Candle>, index: Int, chartFrame: Timeframe, instrument: Instrument): PineSecurityWindow {
        val cached = chartWindows
        val windows = if (cached != null && cached.bars === chartBars && cached.frame == chartFrame && cached.instrument == instrument)
            cached else PineChartWindows(chartBars, chartFrame, instrument, regular, electronic).also { chartWindows = it }
        return windows.window(index)
    }
}

private class PineChartWindows(
    val bars: List<Candle>, val frame: Timeframe, val instrument: Instrument, regular: Boolean, electronic: Boolean,
) {
    private val cursor = PineSecurityWindows(instrument, regular, electronic)
    private val indices = IntArray(2) { -1 }
    private val recent = arrayOfNulls<PineSecurityWindow>(2)

    fun window(index: Int): PineSecurityWindow {
        val slot = index % recent.size
        if (indices[slot] == index) return checkNotNull(recent[slot])
        val window = if (!frame.isDaily || frame == Timeframe.D1 || frame == Timeframe.W1) cursor.window(bars[index], frame) else {
            // A multi-day candle ends at the next candle's actual session opening.
            val start = cursor.window(bars[index], Timeframe.D1).start
            val end = bars.getOrNull(index + 1)?.let { cursor.window(it, Timeframe.D1).start } ?: Long.MAX_VALUE
            PineSecurityWindow(start, end)
        }
        indices[slot] = index
        recent[slot] = window
        return window
    }
}

private class PineSecurityWindows(instrument: Instrument, private val regular: Boolean, private val electronic: Boolean) {
    private val cme = usesCmeElectronicSession(instrument)
    private val schedule = pineCmeSchedule(instrument.symbol, regular).takeIf { cme }
    private var session: CmeElectronicSession? = null

    fun window(bar: Candle, frame: Timeframe): PineSecurityWindow =
        pineSecurityWindow(bar, frame, regular, electronic, cme, schedule) { time ->
            session?.takeIf { it.contains(time) } ?: (if (schedule == null) cmeElectronicSessionAt(time)
                else schedule.electronicSessionAt(time)).also { session = it }
        }
}

/** A target expression must not reuse the current chart's local-function or block variables. */
internal fun pineSecurityReferencesLocal(expression: PineExpr, isLocal: (String) -> Boolean): Boolean = when (expression) {
    is PineExpr.Name -> isLocal(expression.path.substringBefore('.'))
    is PineExpr.Field -> pineSecurityReferencesLocal(expression.receiver, isLocal)
    is PineExpr.Unary -> pineSecurityReferencesLocal(expression.value, isLocal)
    is PineExpr.Binary -> pineSecurityReferencesLocal(expression.left, isLocal) || pineSecurityReferencesLocal(expression.right, isLocal)
    is PineExpr.Choose -> pineSecurityReferencesLocal(expression.condition, isLocal) ||
        pineSecurityReferencesLocal(expression.yes, isLocal) || pineSecurityReferencesLocal(expression.no, isLocal)
    is PineExpr.History -> pineSecurityReferencesLocal(expression.value, isLocal) || pineSecurityReferencesLocal(expression.offset, isLocal)
    is PineExpr.Tuple -> expression.values.any { pineSecurityReferencesLocal(it, isLocal) }
    is PineExpr.Call -> expression.arguments.any { pineSecurityReferencesLocal(it.value, isLocal) }
    is PineExpr.Literal, is PineExpr.ColorLiteral -> false
    is PineExpr.IfValue, is PineExpr.SwitchValue, is PineExpr.LoopValue -> true
}

internal data class PineSecurityWindow(val start: Long, val end: Long)

/** Daily CME broker bars are stamped with the UTC trading date, not the electronic session opening time. */
internal fun pineSecurityWindow(bar: Candle, frame: Timeframe, symbol: String, regular: Boolean, electronic: Boolean): PineSecurityWindow =
    pineSecurityWindow(bar, frame, regular, electronic, usesCmeElectronicSession(symbol), pineCmeSchedule(symbol, regular)) {
        pineCmeSessionAt(symbol, it)
    }

internal fun pineSecurityWindow(bar: Candle, frame: Timeframe, instrument: Instrument, regular: Boolean, electronic: Boolean): PineSecurityWindow =
    pineSecurityWindow(bar, frame, regular, electronic, usesCmeElectronicSession(instrument), pineCmeSchedule(instrument.symbol, regular)) {
        pineCmeSessionAt(instrument.symbol, it)
    }

private val pineChicago = TimeZone.of("America/Chicago")

internal inline fun pineSecurityWindow(bar: Candle, frame: Timeframe, regular: Boolean, electronic: Boolean,
    cme: Boolean, schedule: PineCmeSchedule? = null, sessionAt: (Long) -> CmeElectronicSession?): PineSecurityWindow {
    if (frame == Timeframe.W1 && (cme || regular)) return pineTradingWeekWindow(bar.timeMs, regular, schedule)
    if (frame == Timeframe.D1 && !regular && cme) {
        val date = utcPineTradingDate(bar.timeMs)
        schedule?.date(date)?.let { return it.daily }
        val noon = LocalDateTime(date, LocalTime(12, 0)).toInstant(pineChicago).toEpochMilliseconds()
        sessionAt(noon)?.let { return PineSecurityWindow(it.openMs, it.closeMs) }
    }
    val start = bar.timeMs
    val override = schedule?.affectedAt(start)
    val end = if (regular && frame.seconds <= Timeframe.DAY) {
        val normal = regularBucketEnd(start, frame)
        minOf(normal, override?.sessionAt(start)?.closeMs ?: normal)
    } else if ((electronic || override?.sessionAt(start) != null) && frame.seconds < Timeframe.DAY && cme)
            sessionAt(start)?.bucketEnd(start, frame) ?: start + frame.millis
        else start + frame.millis
    return PineSecurityWindow(start, end)
}

internal fun PineSecurityType?.pineMissingValue(): Any? = when (this) {
    PineSecurityType.BooleanValue -> false
    is PineSecurityType.Tuple -> PineTuple(items.map { it.pineMissingValue() })
    else -> null
}

/**
 * A checkpoint is valid only when every request is accounted for, including conditional sites
 * that did not run on the last bar. Reuse the target dependency proof for numeric expressions.
 */
internal fun PineScript.fixedMappedFrames(chart: Timeframe): Set<Timeframe> {
    if (chart.isDaily || securityTypes.isEmpty() || usesRequestBarLimit || !dynamicRequests) return emptySet()
    val frames = mutableSetOf<Timeframe>()
    val sites = mutableSetOf<String>()
    fun request(call: PineExpr.Call): Boolean {
        if (call.name != "request.security" && call.name != "request.security_lower_tf") return false
        val names = arguments[call.id] ?: return false
        fun argument(name: String) = call.arguments.getOrNull(names.indexOf(name))?.value
        val symbol = argument("symbol")
        if (!(symbol is PineExpr.Literal && symbol.value == "" ||
                symbol is PineExpr.Name && symbol.isMarket && symbol.path == "syminfo.tickerid")) return false
        val text = (argument("timeframe") as? PineExpr.Literal)?.value as? String ?: return false
        val target = pineParseResolution(text)?.takeIf { it.isIntraday } ?: return false
        val lookahead = argument("lookahead")
        if (lookahead != null && (lookahead as? PineExpr.Name)?.path != "barmerge.lookahead_off") return false
        if (target.sourceFrame == chart || target.sourceFrame.isDaily) return false
        val expression = argument("expression") ?: return false
        val plan = try { pineSecurityScript(this, expression, "root", call) } catch (_: PineException) { return false }
        if (!plan.peerIncremental || plan.readsMetadata) return false
        if (call.name == "request.security_lower_tf" && (plan.lowerColumns == 0 ||
                target.sourceFrame.seconds >= chart.seconds)) return false
        sites.add("root:${call.id}")
        frames.add(target.sourceFrame)
        return true
    }

    fun safe(expr: PineExpr): Boolean = when (expr) {
        is PineExpr.Call -> when {
            expr.name.startsWith("request.") -> request(expr)
            expr.name.startsWith("log.") || expr.name == "alert" || expr.name == "math.random" -> false
            else -> expr.arguments.all { safe(it.value) }
        }
        is PineExpr.Unary -> safe(expr.value)
        is PineExpr.Binary -> safe(expr.left) && safe(expr.right)
        is PineExpr.Choose -> safe(expr.condition) && safe(expr.yes) && safe(expr.no)
        is PineExpr.History -> safe(expr.value) && safe(expr.offset)
        is PineExpr.Tuple -> expr.values.all { safe(it) }
        // Replaying a live close moves islastconfirmedhistory and resets realtime flags.
        is PineExpr.Name -> !expr.path.startsWith("barstate.") ||
            expr.path == "barstate.isfirst" || expr.path == "barstate.islast"
        is PineExpr.Literal, is PineExpr.ColorLiteral -> true
        else -> false
    }
    val eligible = program.statements.all { statement ->
        when (statement) {
            is PineStmt.Declare -> !statement.intrabar && safe(statement.initializer)
            is PineStmt.TupleDeclare -> safe(statement.initializer)
            is PineStmt.Evaluate -> safe(statement.expression)
            is PineStmt.Assign -> safe(statement.value)
            else -> false
        }
    }
    return if (eligible && sites == securityTypes.keys) frames else emptySet()
}

/** Copy the declarations required by a requested expression into its target context. */
private fun pineSecurityScript(
    script: PineScript, expression: PineExpr, scopeKey: String, call: PineExpr.Call,
    capture: PineSecurityCapturePlan? = script.securityCaptures["$scopeKey:${call.id}"],
): PineTargetPlan {
    val dependencies = PineSecurityDependencies(script)
    capture?.values?.forEach { dependencies.visit(it.expression, it.scope, it.locals) }
    dependencies.visit(expression, scopeKey, capture?.locals.orEmpty())
    // A conditional site may have its own scope but must not close over caller state.
    val isolated = capture == null || (!capture.unsupported && capture.values.isEmpty())
    val numeric = isolated && script.securityTypes["$scopeKey:${call.id}"].isNumericTarget()
    val plan = dependencies.plan(call.line, numeric, isolated, expression, scopeKey)
    return if (numeric && call.name == "request.security_lower_tf" && plan.script.program.statements.isEmpty() &&
        script.fixedLowerContext(call))
        plan.copy(lowerColumns = expression.lowerNumericColumns()) else plan
}

private fun PineSecurityType?.isNumericTarget(): Boolean = when (this) {
    is PineSecurityType.Value -> kind == "int" || kind == "float"
    is PineSecurityType.Tuple -> items.all { it.isNumericTarget() }
    PineSecurityType.BooleanValue -> true
    null -> false
}

private class PineSecurityDependencies(private val script: PineScript) {
    private val declarations = buildMap {
        for (statement in script.program.statements) when (statement) {
            is PineStmt.Declare -> put(statement.name, statement)
            is PineStmt.TupleDeclare -> statement.names.filter { it != "_" }.forEach { put(it, statement) }
            else -> Unit
        }
    }
    private val selected = mutableSetOf<PineStmt>()
    private val visitedFunctions = mutableSetOf<String>()
    private val visitedTypes = mutableSetOf<PineStmt.TypeDef>()
    private val globalNames = mutableSetOf<String>()
    private val pendingNames = mutableListOf<String>()
    private var nested = false
    private var intrabar = false
    private var readsMetadata = false
    // The original numeric TA path and the same-frame peer path share a dependency walk.
    // The latter also handles local state inside deterministic functions.
    private var incremental = true
    private var hasTa = false
    // A request may keep mutable state inside its own rollback snapshot. Only scalar
    // outputs can escape and every called function and record initializer is visited.
    private var peerSafe = true
    private var isolatedCalls = true
    private var currentPrices = false
    private var hasFunction = false

    private fun reference(path: String, locals: Set<String>) {
        val name = path.substringBefore('.')
        if (name !in locals && name in declarations && globalNames.add(name)) pendingNames.add(name)
    }

    fun visit(expr: PineExpr, scopeKey: String, locals: Set<String>) {
        when (expr) {
            is PineExpr.Name -> {
                if (expr.path in pineMetadataNumbers || expr.path in pineMetadataStrings) readsMetadata = true
                if (expr.path in prices) currentPrices = true
                if (expr.path !in stableValues && expr.path !in declarations) incremental = false
                if (expr.path !in stableValues && expr.path != "time_close" &&
                    expr.path.substringBefore('.') !in locals && expr.path.substringBefore('.') !in declarations) {
                    peerSafe = false
                    if (expr.path != "format.mintick") isolatedCalls = false
                }
                reference(expr.path, locals)
            }
            is PineExpr.Call -> {
                val binding = script.callBindings["$scopeKey:${expr.id}"]
                val name = binding?.name ?: expr.name
                if (binding?.function != null) hasFunction = true
                else if (name.startsWith("ta.") || name == "input.source" || name == "input") currentPrices = true
                if (binding?.function != null || expr.isMethod) incremental = false
                else if (name in incrementalTa) hasTa = true
                else if (name !in pineConstCalls && name !in pineInputSignatures && name != "nz" && name != "na") incremental = false
                if (binding?.function == null && name !in incrementalTa && name !in pineConstCalls &&
                    name !in pineInputSignatures && name !in peerCalls && !name.startsWith("array.new<") &&
                    !(name.endsWith(".new") && name.removeSuffix(".new") in script.userTypes)) {
                    peerSafe = false
                    if (name !in deterministicCalls) isolatedCalls = false
                }
                if (!expr.isMethod && name == "request.footprint")
                    throw PineException("跨周期表达式暂不支持足迹请求", expr.line)
                if (!expr.isMethod && (name in pineRequestSignatures || name in pineFinancialRequests)) {
                    if (script.program.legacyAt(expr.line)) throw PineException("嵌套行情请求需要 Pine v6", expr.line)
                    nested = true
                }
                if (binding?.function == null && (name in pineObjectSignatures || name in pineTableSignatures))
                    throw PineException("跨周期表达式暂不支持绘图对象", expr.line)
                script.userTypes[name.substringBeforeLast('.', "")]
                    ?.takeIf { name.endsWith(".new") && visitedTypes.add(it) }?.let { definition ->
                        intrabar = intrabar || definition.intrabarFields.isNotEmpty()
                        definition.fields.forEach { it.default?.let { value -> visit(value, "root", emptySet()) } }
                    }
                val function = binding?.function
                if (function != null) visitFunction(function, scopeKey, expr.id)
                expr.arguments.forEach { visit(it.value, scopeKey, locals) }
            }
            is PineExpr.Field -> visit(expr.receiver, scopeKey, locals)
            is PineExpr.Unary -> visit(expr.value, scopeKey, locals)
            is PineExpr.Binary -> { visit(expr.left, scopeKey, locals); visit(expr.right, scopeKey, locals) }
            is PineExpr.Choose -> {
                visit(expr.condition, scopeKey, locals)
                visit(expr.yes, scopeKey, locals)
                visit(expr.no, scopeKey, locals)
            }
            is PineExpr.History -> {
                // Mask only a direct built-in read with an unconditionally positive
                // literal offset. A history expression can still execute side effects.
                val price = (expr.value as? PineExpr.Name)?.path
                val earlier = ((expr.offset as? PineExpr.Literal)?.value as? Number)?.toDouble() ?: 0.0
                if (price !in prices || earlier < 1.0 || price in locals || price in declarations)
                    visit(expr.value, scopeKey, locals)
                visit(expr.offset, scopeKey, locals)
            }
            is PineExpr.Tuple -> expr.values.forEach { visit(it, scopeKey, locals) }
            is PineExpr.IfValue -> visitStatement(expr.conditional, scopeKey, locals)
            is PineExpr.SwitchValue -> visitStatement(expr.conditional, scopeKey, locals)
            is PineExpr.LoopValue -> visitStatement(expr.loop, scopeKey, locals)
            is PineExpr.Literal, is PineExpr.ColorLiteral -> Unit
        }
    }

    private fun visitFunction(function: PineStmt.Function, scopeKey: String, call: Int) {
        val key = "$scopeKey/call:$call"
        if (!visitedFunctions.add(key)) return
        function.parameters.forEach { it.default?.let { value -> visit(value, scopeKey, emptySet()) } }
        visitBlock(function.body, key, function.parameters.map { it.name }.toSet())
    }

    private fun visitBlock(statements: List<PineStmt>, scopeKey: String, inherited: Set<String>) {
        val locals = inherited.toMutableSet()
        for (stmt in statements) {
            visitStatement(stmt, scopeKey, locals)
            when (stmt) {
                is PineStmt.Declare -> locals.add(stmt.name)
                is PineStmt.TupleDeclare -> locals.addAll(stmt.names)
                else -> Unit
            }
        }
    }

    private fun visitStatement(stmt: PineStmt, scopeKey: String, locals: Set<String>) {
        when (stmt) {
            is PineStmt.Declare -> {
                intrabar = intrabar || stmt.intrabar
                visit(stmt.initializer, scopeKey, locals)
            }
            is PineStmt.Assign -> { reference(stmt.name, locals); visit(stmt.value, scopeKey, locals) }
            is PineStmt.FieldAssign -> { reference(stmt.path, locals); visit(stmt.value, scopeKey, locals) }
            is PineStmt.Evaluate -> visit(stmt.expression, scopeKey, locals)
            is PineStmt.TupleDeclare -> visit(stmt.initializer, scopeKey, locals)
            is PineStmt.If -> {
                visit(stmt.condition, scopeKey, locals)
                visitBlock(stmt.thenBranch, "$scopeKey/${stmt.thenKey}", locals)
                visitBlock(stmt.elseBranch, "$scopeKey/${stmt.elseKey}", locals)
            }
            is PineStmt.Once -> {
                stmt.condition?.let { visit(it, scopeKey, locals) }
                visitBlock(stmt.body, "$scopeKey/${stmt.scopeKey}", locals)
            }
            is PineStmt.Switch -> {
                stmt.subject?.let { visit(it, scopeKey, locals) }
                for ((index, case) in stmt.cases.withIndex()) {
                    case.condition?.let { visit(it, scopeKey, locals) }
                    visitBlock(case.body, "$scopeKey/${stmt.scopeKeys[index]}", locals)
                }
            }
            is PineStmt.For -> {
                visit(stmt.from, scopeKey, locals)
                visit(stmt.to, scopeKey, locals)
                stmt.step?.let { visit(it, scopeKey, locals) }
                visitBlock(stmt.body, "$scopeKey/${stmt.scopeKey}", locals + stmt.variable)
            }
            is PineStmt.ForEach -> {
                visit(stmt.collection, scopeKey, locals)
                visitBlock(stmt.body, "$scopeKey/${stmt.scopeKey}", locals + listOfNotNull(stmt.indexVariable, stmt.variable))
            }
            is PineStmt.While -> {
                visit(stmt.condition, scopeKey, locals)
                visitBlock(stmt.body, "$scopeKey/${stmt.scopeKey}", locals)
            }
            else -> Unit
        }
    }

    /** A delayed scalar/tuple returned from straight-line local calculations. We
     * still execute the open target row, since it can seed the next confirmed row. */
    private fun delayedOutput(expr: PineExpr, scope: String): Boolean {
        val function = (expr as? PineExpr.Call)?.let { script.callBindings["$scope:${it.id}"]?.function }
        val output = if (function == null) expr else {
            if (function.body.dropLast(1).any { it !is PineStmt.Declare }) return false
            (function.body.lastOrNull() as? PineStmt.Evaluate)?.expression ?: return false
        }
        fun stableOffset(value: PineExpr): Boolean = when (value) {
            is PineExpr.Literal -> true
            is PineExpr.Binary -> stableOffset(value.left) && stableOffset(value.right)
            is PineExpr.Name -> {
                val init = (declarations[value.path] as? PineStmt.Declare)?.initializer
                init is PineExpr.Call && init.name == "input.int" &&
                    function?.parameters.orEmpty().none { it.name == value.path } &&
                    function?.body.orEmpty().none { it is PineStmt.Declare && it.name == value.path }
            }
            else -> false
        }
        fun prior(value: PineExpr): Boolean = when (value) {
            is PineExpr.Tuple -> value.values.all(::prior)
            is PineExpr.History -> {
                val offset = ((value.offset as? PineExpr.Literal)?.value as? Number)?.toDouble()
                (offset != null && offset >= 1.0) || ((value.value as? PineExpr.Name)?.path == "time" &&
                    "time" !in declarations && function?.parameters.orEmpty().none { it.name == "time" } &&
                    function?.body.orEmpty().none { it is PineStmt.Declare && it.name == "time" } && stableOffset(value.offset))
            }
            else -> false
        }
        return prior(output)
    }

    fun plan(line: Int, numericPeer: Boolean, isolated: Boolean, expression: PineExpr, scope: String): PineTargetPlan {
        while (pendingNames.isNotEmpty()) {
            val statement = declarations.getValue(pendingNames.removeAt(pendingNames.lastIndex))
            if (selected.add(statement)) visitStatement(statement, "root", emptySet())
        }
        val reassigned = mutableSetOf<String>()
        fun mutations(stmt: PineStmt) { when (stmt) {
            is PineStmt.Assign -> reassigned.add(stmt.name)
            is PineStmt.FieldAssign -> reassigned.add(stmt.path.substringBefore('.'))
            is PineStmt.If -> { stmt.thenBranch.forEach(::mutations); stmt.elseBranch.forEach(::mutations) }
            is PineStmt.Switch -> stmt.cases.forEach { it.body.forEach(::mutations) }
            is PineStmt.Once -> stmt.body.forEach(::mutations)
            is PineStmt.For -> stmt.body.forEach(::mutations)
            is PineStmt.ForEach -> stmt.body.forEach(::mutations)
            is PineStmt.While -> stmt.body.forEach(::mutations)
            else -> Unit
        } }
        script.program.statements.forEach(::mutations)
        val changed = globalNames.intersect(reassigned)
        if (changed.isNotEmpty()) throw PineException("跨周期表达式暂不支持引用重新赋值的全局变量：${changed.first()}", line)
        val deterministic = isolated && isolatedCalls && !nested && !intrabar && !script.usesWallClock &&
            !script.program.usesRightEdge && !readsMetadata
        val column = (expression as? PineExpr.Name)?.path?.takeIf {
            deterministic && numericPeer && it in prices && selected.isEmpty() && scope == "root"
        }
        return PineTargetPlan(script.copy(program = script.program.copy(
            statements = script.program.statements.filter { it in selected })), nested, intrabar,
            incremental = incremental && hasTa && !nested && !intrabar && !script.program.usesRightEdge,
            peerIncremental = numericPeer && peerSafe && !nested && !intrabar &&
                !script.program.usesRightEdge && !script.usesWallClock, readsMetadata = readsMetadata,
            closedPrices = deterministic && !currentPrices,
            delayedResult = deterministic && numericPeer && delayedOutput(expression, scope),
            resumeFunction = deterministic && numericPeer && hasFunction, projection = column,
            numericHistory = deterministic && numericPeer && peerSafe && !script.usesChartType &&
                !script.usesChartViewport && !script.usesFootprint)
    }

    private companion object {
        val prices = setOf("open", "high", "low", "close", "volume", "hl2", "hlc3", "ohlc4", "hlcc4")
        val deterministicCalls = setOf("time", "time_close", "hour", "minute", "str.tostring",
            "array.new_string", "array.join")
        val stableValues = setOf("open", "high", "low", "close", "volume", "hl2", "hlc3", "ohlc4", "hlcc4",
            "time", "bar_index", "na", "syminfo.mintick")
        val peerCalls = setOf("nz", "na", "ta.pivothigh", "ta.pivotlow", "ta.cum", "ta.barssince", "ta.valuewhen",
            "array.get", "array.set", "array.push", "array.pop", "array.shift", "array.unshift", "array.remove",
            "array.size", "array.clear", "array.sum", "array.avg", "array.min", "array.max")
        val incrementalTa = setOf("ta.ema", "ta.sma", "ta.wma", "ta.rma", "ta.rsi", "ta.atr", "ta.tr", "ta.macd",
            "ta.hma", "ta.bb", "ta.bbw", "ta.kc", "ta.kcw", "ta.dmi", "ta.supertrend", "ta.stdev", "ta.variance",
            "ta.highest", "ta.lowest", "ta.change", "ta.roc", "ta.mom", "ta.crossover", "ta.crossunder", "ta.cross")
    }
}
