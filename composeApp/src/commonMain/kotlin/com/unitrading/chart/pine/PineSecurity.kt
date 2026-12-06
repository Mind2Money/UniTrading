package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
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

internal class PineSecurityPending(val frame: Timeframe) : RuntimeException()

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
) {
    private val results = mutableMapOf<String, Pair<List<PineSecurityWindow>, List<Any?>>>()

    fun value(script: PineScript, call: PineExpr.Call, scopeKey: String, instrument: Instrument, chartFrame: Timeframe,
        chartBars: List<Candle>, chartBar: Int, state: PineBarState, target: PineResolution, expression: PineExpr,
        gaps: PineBarMerge, lookahead: PineBarMerge, foreground: Int, background: Int, inputs: Map<String, String>,
        checkCancelled: () -> Unit): Any? {
        val source = target.sourceFrame
        requested.add(source)
        if (requested.size > MAX_SECURITY_FRAMES) throw PineException("跨周期数据最多同时请求 $MAX_SECURITY_FRAMES 个周期", call.line)
        if (replay && asOf == null) throw PineException("回放时间尚不可用，无法安全读取跨周期数据", call.line)
        unavailable[source]?.let { throw PineException(it, call.line) }
        val input = feeds[source] ?: throw PineSecurityPending(source)
        if (input.isEmpty()) throw PineSecurityPending(source)
        val key = "$scopeKey:${call.id}:${target.period}"
        val (windows, values) = results.getOrPut(key) {
            val sourceBars = input.sortedBy { it.timeMs }.distinctBy { it.timeMs }.filter { bar ->
                if (!replay || asOf == null) true else {
                    val window = pineSecurityWindow(bar, source, instrument.symbol, regular, electronic)
                    window.end <= asOf || source in replayPartialFrames && window.start < asOf
                }
            }.takeLast(MAX_PINE_BARS)
            if (sourceBars.isEmpty()) throw PineSecurityPending(source)
            val entries = if (target.aggregated) pineAggregateCalendar(sourceBars, target, instrument.symbol, regular, asOf, call.line)
                else sourceBars.map { PineCalendarBar(it, pineSecurityWindow(it, source, instrument.symbol, regular, electronic)) }
            val bars = entries.map { it.candle }
            val intervals = entries.map { it.window }
            if (bars.isEmpty()) throw PineException("跨周期历史数据不足", call.line)
            if (intervals.zipWithNext().any { (a, b) -> a.start > b.start || a.end > b.end })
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
            intervals to data
        }
        val missing = script.securityTypes["$scopeKey:${call.id}"].pineMissingValue()
        if (windows.isEmpty()) return missing
        fun chartWindow(index: Int): PineSecurityWindow {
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
        val baseWindow = chartWindow(chartBar)
        val previousEnd = chartBars.getOrNull(chartBar - 1)?.let { chartWindow(chartBar - 1).end } ?: Long.MIN_VALUE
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
                    chartWindow(chartBar - 1).start >= windows[index].start
                } == true) index = -1
        } else {
            index = lastMatching(now) { it.end }
            if (gaps == PineBarMerge.GAPS_ON && index >= 0 && previousEnd >= windows[index].end) index = -1
        }
        return values.getOrNull(index) ?: missing
    }
}

/** A target expression must not reuse the current chart's local-function or block variables. */
internal fun pineSecurityReferencesLocal(expression: PineExpr, isLocal: (String) -> Boolean): Boolean = when (expression) {
    is PineExpr.Name -> isLocal(expression.path.substringBefore('.'))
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
                if (expr.name == "request.security") throw PineException("暂不支持嵌套 request.security", expr.line)
                if (expr.name.startsWith("array.") || expr.name.startsWith("map.") || expr.name.startsWith("matrix.") ||
                    expr.name.startsWith("line.") || expr.name.startsWith("box.") || expr.name.startsWith("label.") || expr.name.startsWith("table."))
                    throw PineException("跨周期表达式暂不支持集合或绘图对象", expr.line)
                functions.add(expr.name)
                expr.arguments.forEach { visitExpression(it.value) }
            }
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
