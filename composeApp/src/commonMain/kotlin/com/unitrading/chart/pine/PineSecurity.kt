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
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

private const val MAX_SECURITY_FRAMES = 8

internal class PineSecurityPending(val frame: Timeframe, val symbol: String? = null) : RuntimeException()

private val pineFuturesExchanges = mapOf(
    "ES" to "CME", "MES" to "CME", "NQ" to "CME", "MNQ" to "CME",
    "GC" to "COMEX", "MGC" to "COMEX", "CL" to "NYMEX", "MCL" to "NYMEX",
)

private fun pineFuturesProduct(symbol: String): String? {
    val text = symbol.trim().uppercase()
    val exchange = text.substringBefore(':', "").removeSuffix("_MINI")
    val product = text.substringAfter(':').removePrefix("@").removeSuffix("1!")
    val expected = pineFuturesExchanges[product] ?: return null
    return product.takeIf { exchange.isEmpty() || exchange == expected }
}

internal fun pineResolveSymbol(symbol: String, current: Instrument, available: List<Instrument>): Instrument? {
    if (symbol.isBlank() || symbol.equals(current.symbol, ignoreCase = true)) return current
    val product = pineFuturesProduct(symbol) ?: return null
    return (listOf(current) + available).firstOrNull { candidate ->
        candidate.isContinuous && pineFuturesProduct(candidate.symbol) == product
    }
}

/** A single chart update owns the snapshots and all computed target expressions. No data is written to disk. */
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
    private val targetCache: PineTargetCache? = null,
) {
    private class TargetResult(val chartSource: List<Candle>?, val series: PineTargetSeries)

    private class PreparedBars(val candles: List<Candle>, last: () -> PineSecurityWindow, windows: () -> List<PineSecurityWindow>) {
        val lastInterval by lazy(LazyThreadSafetyMode.NONE, last)
        val intervals by lazy(LazyThreadSafetyMode.NONE, windows)
    }

    private class PreparedFeed(val input: List<Candle>, val frame: Timeframe, val symbol: String,
        val acceptPartial: Boolean, val bars: PreparedBars)

    private val results = mutableMapOf<PineTargetSite, TargetResult>()
    private val preparedFeeds = mutableListOf<PreparedFeed>()
    private val historyUsesDeveloping = mutableSetOf<Timeframe>()
    private var resultScript: PineScript? = null
    private var chartWindows: PineChartWindows? = null

    fun value(script: PineScript, call: PineExpr.Call, scopeKey: String, instrument: Instrument, chartFrame: Timeframe,
        chartBars: List<Candle>, chartBar: Int, state: PineBarState, target: PineResolution, expression: PineExpr,
        gaps: PineBarMerge, lookahead: PineBarMerge, foreground: Int, background: Int, inputs: Map<String, String>,
        checkCancelled: () -> Unit, chartInstrument: Instrument = instrument, barsCount: Int = 0,
        chartSource: List<Candle>? = null, chartIntervals: List<PineSecurityWindow>? = null): Any? {
        val cross = chartInstrument.symbol != instrument.symbol
        if (!cross && (lookahead == PineBarMerge.LOOKAHEAD_ON || target.aggregated))
            historyUsesDeveloping.add(target.sourceFrame)
        val (windows, values) = targetData(script, call, scopeKey, instrument, target, expression,
            foreground, background, inputs, checkCancelled, cross = cross,
            barsCount = barsCount, chartSource = chartSource, sourceIntervals = chartIntervals.takeIf { chartSource != null })
        fun missing() = script.securityTypes["$scopeKey:${call.id}"].pineMissingValue()
        if (windows.isEmpty()) throw PineSecurityPending(target.sourceFrame, instrument.symbol.takeIf { it != chartInstrument.symbol })
        val baseWindow = chartIntervals?.get(chartBar) ?: chartWindow(chartBars, chartBar, chartFrame, chartInstrument)
        val previous = if (chartBar > 0)
            chartIntervals?.get(chartBar - 1) ?: chartWindow(chartBars, chartBar - 1, chartFrame, chartInstrument) else null
        val previousEnd = previous?.end ?: Long.MIN_VALUE
        val realtimeBar = state.realtime || replay && chartBar == chartBars.lastIndex ||
            baseWindow.end == Long.MAX_VALUE && chartBar == chartBars.lastIndex && asOf != null
        if (baseWindow.end == Long.MAX_VALUE && !realtimeBar) return missing()
        val now = if (realtimeBar) (asOf ?: if (state.confirmed) baseWindow.end else baseWindow.start)
            .coerceIn(baseWindow.start, baseWindow.end) else baseWindow.end
        fun lastMatching(value: Long, key: (PineSecurityWindow) -> Long): Int {
            var low = 0; var high = windows.size
            while (low < high) {
                val middle = (low + high) ushr 1
                if (key(windows[middle]) <= value) low = middle + 1 else high = middle
            }
            return low - 1
        }
        var index: Int
        if (target.nominalFrame.seconds < chartFrame.seconds) {
            // security() returns one intrabar per chart bar; the developing bar always uses the latest available one.
            index = if (realtimeBar) {
                if (gaps == PineBarMerge.GAPS_ON) lastMatching(now) { it.end }
                else lastMatching(minOf(now, baseWindow.end - 1, if (replay && asOf != null) asOf - 1 else Long.MAX_VALUE)) { it.start }
            } else if (lookahead == PineBarMerge.LOOKAHEAD_ON) {
                val first = lastMatching(baseWindow.start - 1) { it.start } + 1
                if (first < windows.size && windows[first].start < baseWindow.end && windows[first].end <= baseWindow.end) first else -1
            } else lastMatching(baseWindow.end) { it.end }
            if (index >= 0 && windows[index].start < baseWindow.start && gaps == PineBarMerge.GAPS_ON) index = -1
            if (!realtimeBar && lookahead == PineBarMerge.LOOKAHEAD_ON && index < 0 && gaps == PineBarMerge.GAPS_OFF)
                index = lastMatching(baseWindow.start) { it.end }
        } else if (realtimeBar) {
            if (gaps == PineBarMerge.GAPS_OFF) {
                val limit = if (replay && asOf != null) minOf(now, asOf - 1) else now
                index = lastMatching(limit) { it.start }
            } else {
                // On a realtime bar, lookahead cannot turn an unconfirmed target into a confirmed one.
                index = lastMatching(now) { it.end }
                if (index >= 0 && previousEnd >= windows[index].end) index = -1
            }
        } else if (lookahead == PineBarMerge.LOOKAHEAD_ON) {
            index = lastMatching(baseWindow.start) { it.start }
            if (gaps == PineBarMerge.GAPS_ON && index >= 0 && previous != null && previous.start >= windows[index].start) index = -1
        } else {
            index = lastMatching(now) { it.end }
            if (gaps == PineBarMerge.GAPS_ON && index >= 0 && previousEnd >= windows[index].end) index = -1
        }
        return values.getOrNull(index) ?: missing()
    }

    fun previousBarsCanSeeDeveloping(frame: Timeframe): Boolean = frame in historyUsesDeveloping

    fun retainHistoricalRequests(previous: PineSecurityContext) {
        historyUsesDeveloping.addAll(previous.historyUsesDeveloping)
    }

    fun intrabars(
        script: PineScript, call: PineExpr.Call, scopeKey: String, instrument: Instrument, chartFrame: Timeframe,
        chartBars: List<Candle>, chartBar: Int, state: PineBarState, target: PineResolution, expression: PineExpr,
        foreground: Int, background: Int, inputs: Map<String, String>, checkCancelled: () -> Unit,
        chartInstrument: Instrument = instrument, sameContext: Boolean = false, barsCount: Int = 0,
        chartIntervals: List<PineSecurityWindow>? = null,
    ): List<Any?> {
        val (windows, values) = targetData(script, call, scopeKey, instrument, target, expression, foreground, background,
            inputs, checkCancelled, completeOnly = true, chartSource = chartBars.takeIf { sameContext },
            cross = chartInstrument.symbol != instrument.symbol, barsCount = barsCount,
            sourceIntervals = chartIntervals.takeIf { sameContext })
        val base = chartIntervals?.get(chartBar) ?: chartWindow(chartBars, chartBar, chartFrame, chartInstrument)
        // Replay uses only completed intrabars, even when a feed contains the finished future candle.
        val now = when {
            replay -> minOf(base.end, asOf ?: base.start)
            state.realtime && !state.confirmed -> minOf(base.end, asOf ?: base.start)
            else -> base.end
        }
        var first = windows.binarySearchBy(base.start) { it.start }
        if (first < 0) first = -first - 1
        val end = if (!replay && state.realtime && !state.confirmed) {
            var i = first
            while (i < windows.size && windows[i].start <= now && windows[i].start < base.end && windows[i].end <= base.end) i++
            i
        } else {
            var i = first
            while (i < windows.size && windows[i].start < base.end && windows[i].end <= now) i++
            i
        }
        return values.subList(first, end)
    }

    private fun requireFeed(source: Timeframe, symbol: String, cross: Boolean, line: Int): List<Candle> {
        val key = symbol to source
        val added = if (cross) crossRequested.add(key) else requested.add(source)
        if (added && requested.size + crossRequested.size > MAX_SECURITY_FRAMES) {
            if (cross) crossRequested.remove(key) else requested.remove(source)
            throw PineException("每个指标最多同时读取 $MAX_SECURITY_FRAMES 组品种周期数据", line)
        }
        val message = if (cross) crossUnavailable[key] else unavailable[source]
        message?.let { throw PineException(it, line) }
        val feed = if (cross) crossFeeds[key] else feeds[source]
        return feed?.takeIf { it.isNotEmpty() } ?: throw PineSecurityPending(source, symbol.takeIf { cross })
    }

    fun indicatorBars(target: PineResolution, chartBars: List<Candle>, chartFrame: Timeframe, instrument: Instrument,
        latest: Long, line: Int, checkCancelled: () -> Unit): Pair<List<Candle>, List<PineSecurityWindow>> {
        if (replay && asOf == null) throw PineException("回放时间尚不可用，无法安全读取跨周期数据", line)
        val source = target.sourceFrame
        val sameFeed = source == chartFrame
        val input = if (sameFeed) chartBars else requireFeed(source, instrument.symbol, false, line)
        val data = prepareBars(input, source, instrument.symbol, sameFeed || source in replayPartialFrames, checkCancelled)
        val end = data.intervals.indexOfFirst { it.start >= latest }.let { if (it < 0) data.candles.size else it }
        val candles = data.candles.subList(0, end)
        if (!target.aggregated) return candles to data.intervals.subList(0, end)
        val entries = pineAggregateCalendar(candles, target, instrument.symbol, regular, latest, line)
        return entries.map { it.candle } to entries.map { it.window }
    }

    private fun targetData(
        script: PineScript, call: PineExpr.Call, scopeKey: String, instrument: Instrument, target: PineResolution,
        expression: PineExpr, foreground: Int, background: Int, inputs: Map<String, String>,
        checkCancelled: () -> Unit, completeOnly: Boolean = false, chartSource: List<Candle>? = null, cross: Boolean = false,
        barsCount: Int = 0, sourceIntervals: List<PineSecurityWindow>? = null,
    ): PineTargetSeries {
        if (replay && asOf == null) throw PineException("回放时间尚不可用，无法安全读取跨周期数据", call.line)
        if (resultScript !== script) {
            results.clear()
            resultScript = script
        }
        val site = PineTargetSite(scopeKey, call.id, target, completeOnly, instrument.symbol, barsCount)
        val cached = results[site]
        if (cached != null && cached.chartSource === chartSource) return cached.series
        val source = target.sourceFrame
        val input = chartSource ?: requireFeed(source, instrument.symbol, cross, call.line)
        if (cached == null && results.size >= 32) throw PineException("跨周期表达式上下文超过限制", call.line)
        val acceptPartial = replay && !completeOnly && !cross && (chartSource != null || source in replayPartialFrames)
        val supplied = sourceIntervals?.let { intervals ->
            val first = if (replay && asOf != null) intervals.indexOfFirst {
                if (completeOnly) it.end > asOf else it.start >= asOf
            } else -1
            val end = if (first < 0) input.size else first
            val start = maxOf(0, end - MAX_PINE_BARS)
            PreparedBars(input.subList(start, end), { intervals[end - 1] }) { intervals.subList(start, end) }
        }
        val data = supplied ?: preparedFeeds.firstOrNull {
            it.input === input && it.frame == source && it.symbol == instrument.symbol && it.acceptPartial == acceptPartial
        }?.bars ?: prepareBars(input, source, instrument.symbol, acceptPartial, checkCancelled).also {
            if (preparedFeeds.size < 32) preparedFeeds.add(PreparedFeed(input, source, instrument.symbol, acceptPartial, it))
        }
        val series = when {
            data.candles.isEmpty() -> {
                if (!completeOnly) throw PineSecurityPending(source, instrument.symbol.takeIf { cross })
                emptyList<PineSecurityWindow>() to emptyList()
            }
            targetCache != null && !target.aggregated && !script.usesWallClock -> {
                val confirmed = asOf == null || data.lastInterval.end <= asOf
                val signature = PineTargetSignature(script, instrument, regular, electronic, confirmed, foreground, background, inputs)
                targetCache.series(site, signature, data.candles) {
                    evaluateTarget(script, call, instrument, target, expression, foreground, background, inputs, checkCancelled, data, barsCount, supplied != null)
                }
            }
            else -> evaluateTarget(script, call, instrument, target, expression, foreground, background, inputs, checkCancelled, data, barsCount, supplied != null)
        }
        results[site] = TargetResult(chartSource, series)
        return series
    }

    private fun evaluateTarget(script: PineScript, call: PineExpr.Call, instrument: Instrument, target: PineResolution,
        expression: PineExpr, foreground: Int, background: Int, inputs: Map<String, String>, checkCancelled: () -> Unit,
        source: PreparedBars, barsCount: Int, alreadyAggregated: Boolean,
    ): PineTargetSeries {
        val bars: List<Candle>
        val intervals: List<PineSecurityWindow>
        if (target.aggregated && !alreadyAggregated) {
            val entries = pineAggregateCalendar(source.candles, target, instrument.symbol, regular, asOf, call.line)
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
        val sample = bars.subList(first, bars.size)
        val windows = intervals.subList(first, intervals.size)
        val childScript = pineSecurityScript(script, expression, call.line)
        val runtime = PineRuntime(childScript, sample, instrument, target.nominalFrame, foreground, background, false, inputs,
            checkCancelled, frameResolution = target, frameWindows = windows, sessionRegular = regular)
        val data = sample.indices.map { index ->
            checkCancelled()
            runtime.step(index, PineBarState(last = index == sample.lastIndex,
                confirmed = index != sample.lastIndex || asOf == null || windows[index].end <= asOf))
            runtime.evaluateSecurityExpression(expression)
        }
        return windows to data
    }

    private fun prepareBars(input: List<Candle>, source: Timeframe, symbol: String, acceptPartial: Boolean,
        checkCancelled: () -> Unit): PreparedBars {
        val ordered = if ((1 until input.size).any { input[it - 1].timeMs >= input[it].timeMs })
            input.sortedBy { it.timeMs }.distinctBy { it.timeMs } else input
        val cursor = PineSecurityWindows(symbol, regular, electronic)
        if (!replay || asOf == null) {
            val bars = pineReplaySample(ordered)
            return PreparedBars(bars, { cursor.window(bars.last(), source) }) { bars.map { cursor.window(it, source) } }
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
                if (bars.size == MAX_PINE_BARS) break
            }
        }
        bars.reverse()
        intervals.reverse()
        return PreparedBars(bars, { intervals.last() }) { intervals }
    }

    fun chartWindow(chartBars: List<Candle>, index: Int, chartFrame: Timeframe, instrument: Instrument): PineSecurityWindow {
        val cached = chartWindows
        val windows = if (cached != null && cached.bars === chartBars && cached.frame == chartFrame && cached.symbol == instrument.symbol)
            cached else PineChartWindows(chartBars, chartFrame, instrument.symbol, regular, electronic).also { chartWindows = it }
        return windows.window(index)
    }
}

private class PineChartWindows(
    val bars: List<Candle>, val frame: Timeframe, val symbol: String, regular: Boolean, electronic: Boolean,
) {
    private val cursor = PineSecurityWindows(symbol, regular, electronic)
    private val indices = IntArray(2) { -1 }
    private val recent = arrayOfNulls<PineSecurityWindow>(2)

    fun window(index: Int): PineSecurityWindow {
        val slot = index % recent.size
        if (indices[slot] == index) return checkNotNull(recent[slot])
        val window = if (!frame.isDaily || frame == Timeframe.D1) cursor.window(bars[index], frame) else {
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

private class PineSecurityWindows(symbol: String, private val regular: Boolean, private val electronic: Boolean) {
    private val cme = usesCmeElectronicSession(symbol)
    private var session: CmeElectronicSession? = null

    fun window(bar: Candle, frame: Timeframe): PineSecurityWindow =
        pineSecurityWindow(bar, frame, regular, electronic, cme) { time ->
            session?.takeIf { it.contains(time) } ?: cmeElectronicSessionAt(time).also { session = it }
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
    pineSecurityWindow(bar, frame, regular, electronic,
        !regular && (frame == Timeframe.D1 || electronic && frame.seconds < Timeframe.DAY) && usesCmeElectronicSession(symbol),
        ::cmeElectronicSessionAt)

private val pineChicago = TimeZone.of("America/Chicago")

private inline fun pineSecurityWindow(bar: Candle, frame: Timeframe, regular: Boolean, electronic: Boolean,
    cme: Boolean, sessionAt: (Long) -> CmeElectronicSession?): PineSecurityWindow {
    if (frame == Timeframe.D1 && !regular && cme) {
        val date = Instant.fromEpochMilliseconds(bar.timeMs).toLocalDateTime(TimeZone.UTC).date
        val noon = LocalDateTime(date, LocalTime(12, 0)).toInstant(pineChicago).toEpochMilliseconds()
        sessionAt(noon)?.let { return PineSecurityWindow(it.openMs, it.closeMs) }
    }
    val start = bar.timeMs
    val end = if (regular && frame.seconds <= Timeframe.DAY) regularBucketEnd(start, frame)
        else if (electronic && frame.seconds < Timeframe.DAY && cme)
            sessionAt(start)?.bucketEnd(start, frame) ?: start + frame.millis
        else start + frame.millis
    return PineSecurityWindow(start, end)
}

internal fun PineSecurityType?.pineMissingValue(): Any? = when (this) {
    PineSecurityType.BooleanValue -> false
    is PineSecurityType.Tuple -> PineTuple(items.map { it.pineMissingValue() })
    else -> null
}

/** Build a target context from the expression's immutable global dependencies, not from chart outputs. */
private fun pineSecurityScript(script: PineScript, expression: PineExpr, line: Int): PineScript {
    val declarations = linkedMapOf<String, PineStmt>()
    script.program.statements.forEach { statement -> when (statement) {
        is PineStmt.Declare -> declarations[statement.name] = statement
        is PineStmt.TupleDeclare -> statement.names.filter { it != "_" }.forEach { declarations[it] = statement }
        else -> Unit
    } }
    val names = mutableSetOf<String>()
    val functions = mutableSetOf<String>()
    fun visitExpression(expr: PineExpr) {
        when (expr) {
            is PineExpr.Name -> names.add(expr.path.substringBefore('.'))
            is PineExpr.Call -> {
                if (expr.name in setOf("request.security", "request.security_lower_tf", "request.footprint"))
                    throw PineException("跨周期表达式暂不支持嵌套行情请求", expr.line)
                if (expr.isMethod) throw PineException("跨周期表达式暂不支持方法调用", expr.line)
                if (expr.name.startsWith("array.") || expr.name.startsWith("map.") || expr.name.startsWith("matrix.") ||
                    expr.name.startsWith("line.") || expr.name.startsWith("box.") || expr.name.startsWith("label.") || expr.name.startsWith("table."))
                    throw PineException("跨周期表达式暂不支持集合或绘图对象", expr.line)
                functions.add(expr.name)
                expr.arguments.forEach { visitExpression(it.value) }
            }
            is PineExpr.Field -> throw PineException("跨周期表达式暂不支持读取对象字段", expr.line)
            is PineExpr.Unary -> visitExpression(expr.value)
            is PineExpr.Binary -> { visitExpression(expr.left); visitExpression(expr.right) }
            is PineExpr.Choose -> { visitExpression(expr.condition); visitExpression(expr.yes); visitExpression(expr.no) }
            is PineExpr.History -> { visitExpression(expr.value); visitExpression(expr.offset) }
            is PineExpr.Tuple -> expr.values.forEach(::visitExpression)
            is PineExpr.IfValue, is PineExpr.SwitchValue, is PineExpr.LoopValue -> throw PineException("跨周期表达式暂不支持内嵌代码块", expr.line)
            is PineExpr.Literal, is PineExpr.ColorLiteral -> Unit
        }
    }
    fun visitStatement(stmt: PineStmt) {
        when (stmt) {
            is PineStmt.Declare -> visitExpression(stmt.initializer)
            is PineStmt.Assign -> visitExpression(stmt.value)
            is PineStmt.FieldAssign -> { names.add(stmt.path.substringBefore('.')); visitExpression(stmt.value) }
            is PineStmt.Evaluate -> visitExpression(stmt.expression)
            is PineStmt.TupleDeclare -> visitExpression(stmt.initializer)
            is PineStmt.If -> { visitExpression(stmt.condition); stmt.thenBranch.forEach(::visitStatement); stmt.elseBranch.forEach(::visitStatement) }
            is PineStmt.Switch -> { stmt.subject?.let(::visitExpression); stmt.cases.forEach { it.condition?.let(::visitExpression); it.body.forEach(::visitStatement) } }
            is PineStmt.For -> { visitExpression(stmt.from); visitExpression(stmt.to); stmt.step?.let(::visitExpression); stmt.body.forEach(::visitStatement) }
            is PineStmt.ForEach -> { visitExpression(stmt.collection); stmt.body.forEach(::visitStatement) }
            is PineStmt.While -> { visitExpression(stmt.condition); stmt.body.forEach(::visitStatement) }
            else -> Unit
        }
    }
    visitExpression(expression)
    val selected = mutableSetOf<PineStmt>()
    val visitedFunctions = mutableSetOf<String>()
    var previous = -1
    while (previous != names.size + functions.size + selected.size + visitedFunctions.size) {
        previous = names.size + functions.size + selected.size + visitedFunctions.size
        functions.toList().filter { it !in visitedFunctions }.forEach { name ->
            visitedFunctions.add(name)
            script.userFunctions[name]?.body?.forEach(::visitStatement)
        }
        names.toList().mapNotNull(declarations::get).filter { selected.add(it) }.forEach(::visitStatement)
    }
    val reassigned = mutableSetOf<String>()
    fun mutations(stmt: PineStmt) { when (stmt) {
        is PineStmt.Assign -> reassigned.add(stmt.name)
        is PineStmt.FieldAssign -> reassigned.add(stmt.path.substringBefore('.'))
        is PineStmt.If -> { stmt.thenBranch.forEach(::mutations); stmt.elseBranch.forEach(::mutations) }
        is PineStmt.Switch -> stmt.cases.forEach { it.body.forEach(::mutations) }
        is PineStmt.For -> stmt.body.forEach(::mutations)
        is PineStmt.ForEach -> stmt.body.forEach(::mutations)
        is PineStmt.While -> stmt.body.forEach(::mutations)
        else -> Unit
    } }
    script.program.statements.forEach(::mutations)
    val changed = names.intersect(reassigned)
    if (changed.isNotEmpty()) throw PineException("跨周期表达式暂不支持引用重新赋值的全局变量：${changed.first()}", line)
    return script.copy(program = script.program.copy(statements = script.program.statements.filter { it in selected }))
}
