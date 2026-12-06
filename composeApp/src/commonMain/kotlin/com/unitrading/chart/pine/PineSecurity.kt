package com.unitrading.chart.pine

import com.unitrading.broker.Candle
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
    private val results = mutableMapOf<String, PineTargetSeries>()

    fun value(script: PineScript, call: PineExpr.Call, scopeKey: String, instrument: Instrument, chartFrame: Timeframe,
        chartBars: List<Candle>, chartBar: Int, state: PineBarState, target: PineResolution, expression: PineExpr,
        gaps: PineBarMerge, lookahead: PineBarMerge, foreground: Int, background: Int, inputs: Map<String, String>,
        checkCancelled: () -> Unit, chartInstrument: Instrument = instrument): Any? {
        val (windows, values) = targetData(script, call, scopeKey, instrument, target, expression,
            foreground, background, inputs, checkCancelled, cross = chartInstrument.symbol != instrument.symbol)
        val missing = script.securityTypes["$scopeKey:${call.id}"].pineMissingValue()
        if (windows.isEmpty()) throw PineSecurityPending(target.sourceFrame, instrument.symbol.takeIf { it != chartInstrument.symbol })
        val baseWindow = chartWindow(chartBars, chartBar, chartFrame, chartInstrument)
        val previousEnd = chartBars.getOrNull(chartBar - 1)?.let { chartWindow(chartBars, chartBar - 1, chartFrame, chartInstrument).end } ?: Long.MIN_VALUE
        val realtimeBar = state.realtime || replay && chartBar == chartBars.lastIndex ||
            baseWindow.end == Long.MAX_VALUE && chartBar == chartBars.lastIndex && asOf != null
        if (baseWindow.end == Long.MAX_VALUE && !realtimeBar) return missing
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
            if (gaps == PineBarMerge.GAPS_ON && index >= 0 && chartBars.getOrNull(chartBar - 1)?.let {
                    chartWindow(chartBars, chartBar - 1, chartFrame, chartInstrument).start >= windows[index].start
                } == true) index = -1
        } else {
            index = lastMatching(now) { it.end }
            if (gaps == PineBarMerge.GAPS_ON && index >= 0 && previousEnd >= windows[index].end) index = -1
        }
        return values.getOrNull(index) ?: missing
    }

    fun intrabars(
        script: PineScript, call: PineExpr.Call, scopeKey: String, instrument: Instrument, chartFrame: Timeframe,
        chartBars: List<Candle>, chartBar: Int, state: PineBarState, target: PineResolution, expression: PineExpr,
        foreground: Int, background: Int, inputs: Map<String, String>, checkCancelled: () -> Unit,
        chartInstrument: Instrument = instrument, sameContext: Boolean = false,
    ): List<Any?> {
        val (windows, values) = targetData(script, call, scopeKey, instrument, target, expression, foreground, background,
            inputs, checkCancelled, completeOnly = true, chartSource = chartBars.takeIf { sameContext },
            cross = chartInstrument.symbol != instrument.symbol)
        val base = chartWindow(chartBars, chartBar, chartFrame, chartInstrument)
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

    private fun targetData(
        script: PineScript, call: PineExpr.Call, scopeKey: String, instrument: Instrument, target: PineResolution,
        expression: PineExpr, foreground: Int, background: Int, inputs: Map<String, String>,
        checkCancelled: () -> Unit, completeOnly: Boolean = false, chartSource: List<Candle>? = null, cross: Boolean = false,
    ): PineTargetSeries {
        if (replay && asOf == null) throw PineException("回放时间尚不可用，无法安全读取跨周期数据", call.line)
        val source = target.sourceFrame
        val input = chartSource ?: run {
            val key = instrument.symbol to source
            val added = if (cross) crossRequested.add(key) else requested.add(source)
            if (added && requested.size + crossRequested.size > MAX_SECURITY_FRAMES) {
                if (cross) crossRequested.remove(key) else requested.remove(source)
                throw PineException("每个指标最多同时读取 $MAX_SECURITY_FRAMES 组品种周期数据", call.line)
            }
            val unavailableMessage = if (cross) crossUnavailable[key] else unavailable[source]
            unavailableMessage?.let { throw PineException(it, call.line) }
            val feed = if (cross) crossFeeds[key] else feeds[source]
            feed?.takeIf { it.isNotEmpty() } ?: throw PineSecurityPending(source, instrument.symbol.takeIf { cross })
        }
        val key = "$scopeKey:${call.id}:${target.period}:$completeOnly:${instrument.symbol}"
        return results.getOrPut(key) {
            if (results.size >= 32) throw PineException("跨周期表达式上下文超过限制", call.line)
            val sourceBars = sourceBars(input, source, instrument.symbol, completeOnly || cross)
            if (sourceBars.isEmpty()) {
                if (completeOnly) return@getOrPut emptyList<PineSecurityWindow>() to emptyList()
                throw PineSecurityPending(source, instrument.symbol.takeIf { cross })
            }
            if (targetCache != null && !target.aggregated && !script.usesWallClock) {
                val last = pineSecurityWindow(sourceBars.last(), source, instrument.symbol, regular, electronic)
                val signature = PineTargetSignature(script, instrument, regular, electronic, asOf == null || last.end <= asOf, foreground, background, inputs)
                return@getOrPut targetCache.series(key, signature, sourceBars) {
                    evaluateTarget(script, call, instrument, target, expression, foreground, background, inputs, checkCancelled, sourceBars)
                }
            }
            evaluateTarget(script, call, instrument, target, expression, foreground, background, inputs, checkCancelled, sourceBars)
        }
    }

    private fun evaluateTarget(script: PineScript, call: PineExpr.Call, instrument: Instrument, target: PineResolution,
        expression: PineExpr, foreground: Int, background: Int, inputs: Map<String, String>, checkCancelled: () -> Unit,
        sourceBars: List<Candle>,
    ): PineTargetSeries {
        val bars: List<Candle>
        val intervals: List<PineSecurityWindow>
        if (target.aggregated) {
            val entries = pineAggregateCalendar(sourceBars, target, instrument.symbol, regular, asOf, call.line)
            bars = entries.map { it.candle }
            intervals = entries.map { it.window }
        } else {
            bars = sourceBars
            intervals = bars.map { pineSecurityWindow(it, target.sourceFrame, instrument.symbol, regular, electronic) }
        }
        if (bars.isEmpty()) throw PineException("跨周期历史数据不足", call.line)
        if ((1 until intervals.size).any { i -> intervals[i - 1].start > intervals[i].start || intervals[i - 1].end > intervals[i].end })
            throw PineException("跨周期 K 线时间顺序无效", call.line)
        val childScript = pineSecurityScript(script, expression, call.line)
        val runtime = PineRuntime(childScript, bars, instrument, target.nominalFrame, foreground, background, false, inputs,
            checkCancelled, frameResolution = target, frameWindows = intervals, sessionRegular = regular)
        val data = bars.indices.map { index ->
            checkCancelled()
            runtime.step(index, PineBarState(last = index == bars.lastIndex,
                confirmed = index != bars.lastIndex || asOf == null || intervals[index].end <= asOf))
            runtime.evaluateSecurityExpression(expression)
        }
        return intervals to data
    }

    private fun sourceBars(input: List<Candle>, source: Timeframe, symbol: String, completeOnly: Boolean): List<Candle> {
        val ordered = if ((1 until input.size).any { input[it - 1].timeMs >= input[it].timeMs })
            input.sortedBy { it.timeMs }.distinctBy { it.timeMs } else input
        if (!replay || asOf == null) return pineReplaySample(ordered)
        val acceptPartial = !completeOnly && source in replayPartialFrames
        val visible = ordered.filter { bar ->
            val window = pineSecurityWindow(bar, source, symbol, regular, electronic)
            window.end <= asOf || acceptPartial && window.start < asOf
        }
        return pineReplaySample(visible)
    }

    private fun chartWindow(chartBars: List<Candle>, index: Int, chartFrame: Timeframe, instrument: Instrument): PineSecurityWindow {
        val bar = chartBars[index]
        if (!chartFrame.isDaily || chartFrame == Timeframe.D1)
            return pineSecurityWindow(bar, chartFrame, instrument.symbol, regular, electronic)
        // Multi-day chart bars span trading days, including weekends and holidays. The next bar's
        // actual session opening is the reliable exclusive boundary; never assume N calendar days.
        val start = pineSecurityWindow(bar, Timeframe.D1, instrument.symbol, regular, electronic).start
        val end = chartBars.getOrNull(index + 1)?.let {
            pineSecurityWindow(it, Timeframe.D1, instrument.symbol, regular, electronic).start
        } ?: Long.MAX_VALUE
        return PineSecurityWindow(start, end)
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
internal fun pineSecurityWindow(bar: Candle, frame: Timeframe, symbol: String, regular: Boolean, electronic: Boolean): PineSecurityWindow {
    if (frame == Timeframe.D1 && !regular && usesCmeElectronicSession(symbol)) {
        val date = Instant.fromEpochMilliseconds(bar.timeMs).toLocalDateTime(TimeZone.UTC).date
        val noon = LocalDateTime(date, LocalTime(12, 0)).toInstant(TimeZone.of("America/Chicago")).toEpochMilliseconds()
        cmeElectronicSessionAt(noon)?.let { return PineSecurityWindow(it.openMs, it.closeMs) }
    }
    val start = bar.timeMs
    val end = if (regular && frame.seconds <= Timeframe.DAY) regularBucketEnd(start, frame)
        else if (electronic && frame.seconds < Timeframe.DAY && usesCmeElectronicSession(symbol))
            cmeElectronicSessionAt(start)?.bucketEnd(start, frame) ?: start + frame.millis
        else start + frame.millis
    return PineSecurityWindow(start, end)
}

private fun PineSecurityType?.pineMissingValue(): Any? = when (this) {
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
