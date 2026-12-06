package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.broker.cmeElectronicSessionAt
import com.unitrading.broker.regularChartBucket
import com.unitrading.broker.usesCmeElectronicSession
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow

internal fun pinePriceFactor(instrument: Instrument): Double = 10.0.pow(instrument.priceDecimals)
internal fun pineReplaySample(candles: List<Candle>, limit: Int = MAX_PINE_BARS): List<Candle> =
    if (candles.size <= limit) candles else candles.subList(candles.size - limit, candles.size)

internal fun PineScript.historyLimit(frame: Timeframe): Int =
    if (usesMatrixRows) (3_600_000L / frame.seconds).coerceIn(MAX_PINE_BARS.toLong(), 60_000L).toInt() else MAX_PINE_BARS

internal data class PineBarState(
    val realtime: Boolean = false,
    val new: Boolean = true,
    val confirmed: Boolean = true,
    val last: Boolean = false,
    val lastConfirmedHistory: Boolean = false,
)

internal sealed interface PineIntrabarValue {
    data class Scalar(val value: Any?) : PineIntrabarValue
    data class ArrayValue(val reference: PineArray, val type: String, val values: List<Any?>) : PineIntrabarValue
}
internal data class PineTuple(val values: List<Any?>)
private object PineBreak : RuntimeException()
private object PineContinue : RuntimeException()
private const val MAX_RUNTIME_SERIES = 512
private const val MAX_RUNTIME_SCOPES = 256
private const val MAX_RUNTIME_CALL_SITES = 2048
private const val MAX_HISTORICAL_WORK = 40_000_000
private const val MAX_HISTORICAL_BAR_WORK = 25_000
private const val MAX_LAST_BAR_WORK = 500_000

/** Snapshot replay makes the changing last bar deterministic: no speculative object or variable survives a replay. */
internal fun runPine(
    script: PineScript, candles: List<Candle>, instrument: Instrument, timeframe: Timeframe,
    chartForeground: Int = 0xFF363A45.toInt(), chartBackground: Int = 0xFFFFFFFF.toInt(), lastBarConfirmed: Boolean = true,
    inputOverrides: Map<String, String> = emptyMap(),
    security: PineSecurityContext? = null,
    checkCancelled: () -> Unit = {},
): PineResult = PineRuntime(script, pineReplaySample(candles, script.historyLimit(timeframe)), instrument, timeframe,
    chartForeground, chartBackground, lastBarConfirmed, inputOverrides, checkCancelled, security).run()

internal class PineRuntime(
    private val script: PineScript,
    private val candles: List<Candle>,
    private val instrument: Instrument,
    private val timeframe: Timeframe,
    private val chartForeground: Int,
    private val chartBackground: Int,
    private val lastBarConfirmed: Boolean,
    private val inputOverrides: Map<String, String>,
    private val checkCancelled: () -> Unit,
    private val security: PineSecurityContext? = null,
    private val frameResolution: PineResolution? = null,
    private val frameWindows: List<PineSecurityWindow>? = null,
    private val sessionRegular: Boolean = security?.regular == true,
) {
    private val executionTime = security?.asOf ?: Clock.System.now().toEpochMilliseconds()
    private object NoBranch
    private class Scope(val parent: Scope?, val key: String) {
        val variables = mutableMapOf<String, Series>()
        var entry = 0

        fun enter(predefined: List<Series>) { entry++; predefined.forEach(::define) }
        fun define(series: Series) { series.scopeEntry = entry }
        fun variable(name: String): Series? = variables[name]?.takeIf { it.scopeEntry == entry } ?: parent?.variable(name)
    }

    private class Series(size: Int, val carry: Boolean, val intrabar: Boolean = false, var isBoolean: Boolean = false) {
        private val values = arrayOfNulls<Any?>(minOf(size, MAX_PINE_HISTORY + 1))
        private val stamps = if (size > values.size) IntArray(values.size) { -1 } else null
        private var holdsArrays = false
        var scopeEntry = -1
        var last = -1
            private set

        fun get(index: Int): Any? {
            val position = if (carry && last >= 0) minOf(index, last) else index
            if (position < 0 || position > last) return null
            val slot = position % values.size
            return if (stamps == null || stamps[slot] == position) values[slot] else null
        }

        private fun store(index: Int, value: Any?) {
            val slot = index % values.size
            values[slot] = value
            if (stamps != null) stamps[slot] = index
        }

        fun set(bar: Int, value: Any?, charge: (Int) -> Unit) {
            if (value is Boolean) isBoolean = true
            if (value is PineArray) holdsArrays = true
            if (carry && last >= 0 && bar > last + 1) {
                val from = maxOf(last + 1, bar - MAX_PINE_HISTORY)
                val previous = get(last)
                if (previous != null) {
                    // Copying a carried value into contiguous slots is much cheaper than evaluating those bars.
                    charge(1 + (bar - from) / 16)
                    if (stamps == null) values.fill(previous, from, bar) else for (index in from until bar) store(index, previous)
                }
            }
            store(bar, value)
            last = bar
        }

        fun checkpoint(size: Int, arrays: Map<PineArray, PineArray>): Series = Series(size, carry, intrabar, isBoolean).also { copy ->
            val end = minOf(copy.values.size, values.size, last + 1)
            values.copyInto(copy.values, endIndex = end)
            if (copy.stamps != null) {
                if (stamps != null) stamps.copyInto(copy.stamps, endIndex = end)
                else for (index in 0 until end) if (values[index] != null) copy.stamps[index] = index
            }
            if (holdsArrays && arrays.isNotEmpty()) {
                for (index in 0 until end) {
                    val value = values[index]
                    if (value is PineArray) copy.values[index] = arrays[value] ?: value
                }
            }
            copy.holdsArrays = holdsArrays
            copy.scopeEntry = scopeEntry
            copy.last = last
        }
    }

    private val factor = pinePriceFactor(instrument)
    private var scope = Scope(null, "root")
    private val scopes = mutableMapOf<String, Scope>()
    private val history = mutableMapOf<String, Series>()
    private val callSites = mutableMapOf<String, Int>()
    private var functions = PineFunctions(instrument.tickSize / pinePriceFactor(instrument),
        (instrument.priceDecimals - instrument.tickSize.toString().takeLastWhile { it == '0' }.length).coerceIn(0, 10))
    private var objects = PineObjects(script.lineLimit, script.labelLimit, script.boxLimit)
    private var arrays = PineArrays(objects, script.program.version)
    private var records = PineRecords()
    private var collections = PineCollections(objects)
    private val footprints by lazy { PineFootprints(security, instrument, timeframe) }
    private val parsedInputs = buildMap<Int, Any> {
        for (spec in script.inputs) {
            val raw = inputOverrides[spec.key] ?: continue
            put(spec.callId, spec.parse(raw) ?: throw PineException("参数 ${spec.title} 的值无效", spec.line))
        }
    }
    private var tables = PineTables(script.overlay)
    private var visuals = PineVisuals(script.overlay, candles, factor)
    private val states = PineBarState().let { initial -> MutableList(candles.size) { initial } }
    private var intrabarSeeds: Map<String, PineIntrabarValue> = emptyMap()
    private val appliedSeeds = mutableSetOf<String>()
    private val restoredArrays = mutableMapOf<PineArray, PineArray>()
    private var bar = 0
    private var totalWork = 0
    private var barWork = 0
    private var untilCancellationCheck = 512
    private var activeLine = 1
    private var seriesCount = 0
    private val workLimit = if (script.usesMatrixRows)
        MAX_HISTORICAL_WORK * maxOf(1, (candles.size + MAX_PINE_BARS - 1) / MAX_PINE_BARS) else MAX_HISTORICAL_WORK
    private fun newSeries(carry: Boolean = false, intrabar: Boolean = false, isBoolean: Boolean = false): Series {
        if (++seriesCount > MAX_RUNTIME_SERIES) throw PineException("运行时序列数量超过限制", activeLine)
        return Series(candles.size, carry, intrabar, isBoolean)
    }
    private fun childScope(parent: Scope, key: String): Scope = scopes.getOrPut(key) {
        if (scopes.size >= MAX_RUNTIME_SCOPES) throw PineException("函数和代码块实例数量超过限制", activeLine)
        Scope(parent, key)
    }
    private val charge: (Int) -> Unit = { cost ->
        totalWork += cost
        barWork += cost
        untilCancellationCheck -= cost
        // Indicators such as Volume Profile build their geometry on the last bar.
        val barLimit = if (states[bar].last) MAX_LAST_BAR_WORK else MAX_HISTORICAL_BAR_WORK
        if (barWork > barLimit) throw PineException("单根 K 线的脚本计算量超过限制", activeLine)
        if (totalWork > workLimit) throw PineException("脚本累计计算量超过限制", activeLine)
        if (untilCancellationCheck <= 0) {
            checkCancelled()
            untilCancellationCheck = 512
        }
    }

    fun run(): PineResult {
        checkCancelled()
        for (index in candles.indices) {
            val last = index == candles.lastIndex
            step(index, PineBarState(realtime = last && !lastBarConfirmed, new = true,
                confirmed = !last || lastBarConfirmed, last = last,
                lastConfirmedHistory = index == candles.lastIndex - if (lastBarConfirmed) 0 else 1))
        }
        return result()
    }

    fun step(index: Int, state: PineBarState, seeds: Map<String, PineIntrabarValue> = emptyMap()) {
        bar = index
        states[index] = state
        barWork = 0
        intrabarSeeds = seeds
        appliedSeeds.clear()
        restoredArrays.clear()
        block(script.program.statements, scope)
    }

    fun result(): PineResult {
        checkCancelled()
        return visuals.result(script.title, objects.snapshot()).copy(priceTables = tables.snapshot(true), paneTables = tables.snapshot(false), valueFormat = script.valueFormat, precision = script.precision,
            explicitPlotZorder = script.explicitPlotZorder, behindChart = script.behindChart)
    }

    internal fun evaluateSecurityExpression(expression: PineExpr): Any? = eval(expression, scope)

    /** Fork the last committed execution. Mutable arrays and visual buffers are never shared. */
    fun checkpoint(nextCandles: List<Candle>, nextSecurity: PineSecurityContext? = security): PineRuntime {
        require(nextCandles.size >= candles.size)
        val copy = PineRuntime(script, nextCandles, instrument, timeframe, chartForeground, chartBackground,
            lastBarConfirmed, inputOverrides, checkCancelled, nextSecurity, frameResolution, frameWindows,
            nextSecurity?.regular ?: sessionRegular)
        copy.functions = functions.checkpoint()
        copy.objects = objects.checkpoint()
        val (newArrays, references) = arrays.checkpoint(copy.objects)
        copy.arrays = newArrays
        copy.records = records.checkpoint(references)
        copy.collections = collections.checkpoint(copy.objects, references)
        val clonedScopes = mutableMapOf<Scope, Scope>()
        fun cloneScope(original: Scope): Scope {
            clonedScopes[original]?.let { return it }
            val parent = original.parent?.let(::cloneScope)
            val result = Scope(parent, original.key)
            clonedScopes[original] = result
            result.entry = original.entry
            original.variables.forEach { (name, series) -> result.variables[name] = series.checkpoint(nextCandles.size, references) }
            return result
        }
        copy.scope = cloneScope(scope)
        scopes.forEach { (key, value) -> copy.scopes[key] = cloneScope(value) }
        history.forEach { (key, value) -> copy.history[key] = value.checkpoint(nextCandles.size, references) }
        copy.callSites.putAll(callSites)
        copy.seriesCount = seriesCount
        copy.tables = tables.checkpoint()
        copy.visuals = visuals.checkpoint(nextCandles)
        for (index in states.indices) copy.states[index] = states[index]
        copy.bar = bar
        return copy
    }

    fun intrabarValues(previous: Map<String, PineIntrabarValue>): Map<String, PineIntrabarValue> = buildMap {
        putAll(previous)
        for (local in listOf(scope) + scopes.values) for ((name, series) in local.variables) {
            if (!series.intrabar || series.last < 0) continue
            val value = series.get(bar)
            val stored = when (value) {
                is PineArray -> {
                    if (value.type !in setOf("int", "float", "bool", "string", "color"))
                        throw PineException("varip 数组暂只支持数值、布尔、文字或颜色", activeLine)
                    PineIntrabarValue.ArrayValue(value, value.type, value.values.toList())
                }
                null, is Double, is Boolean, is String, is PineColor, is PineEnumValue -> PineIntrabarValue.Scalar(value)
                else -> throw PineException("varip 暂不支持这种对象类型", activeLine)
            }
            put("${local.key}:$name", stored)
        }
    }

    private fun block(statements: List<PineStmt>, scope: Scope, predefined: List<Series> = emptyList()): Any? {
        scope.enter(predefined)
        var result: Any? = NoBranch
        for (statement in statements) {
            activeLine = statement.line
            charge(1)
            result = when (statement) {
                is PineStmt.Declare -> {
                    val series = scope.variables.getOrPut(statement.name) {
                        newSeries(statement.persistent, statement.intrabar, statement.declaredType == "bool")
                    }
                    val seedKey = "${scope.key}:${statement.name}"
                    val seed = intrabarSeeds[seedKey]
                    if (statement.intrabar && seed != null && appliedSeeds.add(seedKey)) {
                        val restored = when (seed) {
                            is PineIntrabarValue.Scalar -> seed.value
                            is PineIntrabarValue.ArrayValue -> restoredArrays.getOrPut(seed.reference) {
                                val current = if (series.last >= 0) series.get(bar) as? PineArray else null
                                arrays.restoreIntrabar(current, seed.type, seed.values, statement.line)
                            }
                        }
                        series.set(bar, restored, charge)
                    }
                    // Locals become visible only after their declaration in this execution of the block.
                    if (!statement.persistent || series.last == -1) {
                        val initializer = statement.initializer
                        val value = if (statement.persistent && initializer is PineExpr.LoopValue)
                            evaluateLoop(initializer.loop, scope, oneIteration = true) else eval(initializer, scope)
                        series.set(bar, if (value === NoBranch) null else value, charge)
                    }
                    scope.define(series)
                    series.get(bar)
                }
                is PineStmt.Assign -> {
                    val series = scope.variable(statement.name) ?: throw PineException("未声明变量 ${statement.name}", statement.line)
                    val value = eval(statement.value, scope)
                    val next = if (statement.operator == ":=") value else binary(series.get(bar), statement.operator.removeSuffix("="), value, statement.line, charge)
                    series.set(bar, next, charge)
                    next
                }
                is PineStmt.FieldAssign -> {
                    val parts = statement.path.split('.')
                    var reference = scope.variable(parts.first())?.get(bar)
                        ?: throw PineException("未声明对象 ${parts.first()}", statement.line)
                    for (field in parts.drop(1).dropLast(1)) reference = records.get(reference, field, statement.line)
                        ?: throw PineException("对象字段 $field 为 na", statement.line)
                    val ref = reference as? PineRecordRef ?: throw PineException("需要自定义对象", statement.line)
                    val field = script.userTypes[ref.typeName]?.fields?.firstOrNull { it.name == parts.last() }
                        ?: throw PineException("类型 ${ref.typeName} 没有字段 ${parts.last()}", statement.line)
                    val value = eval(statement.value, scope)
                    val next = if (statement.operator == ":=") value else binary(records.get(ref, field.name, statement.line),
                        statement.operator.removeSuffix("="), value, statement.line, charge)
                    validateParameter(PineParameter(field.name, field.type, null, null, field.line), next, statement.line)
                    records.set(ref, field.name, next, statement.line)
                    next
                }
                is PineStmt.Evaluate -> eval(statement.expression, scope)
                is PineStmt.TupleDeclare -> {
                    val tuple = eval(statement.initializer, scope) as? PineTuple
                        ?: throw PineException("元组声明需要多个返回值", statement.line)
                    if (tuple.values.size != statement.names.size) throw PineException("元组变量数量与返回值数量不一致", statement.line)
                    statement.names.forEachIndexed { index, name ->
                        if (name != "_") {
                            val variable = scope.variables.getOrPut(name) { newSeries() }
                            variable.set(bar, tuple.values[index], charge)
                            scope.define(variable)
                        }
                    }
                    tuple
                }
                is PineStmt.Function -> NoBranch
                is PineStmt.Enum -> NoBranch
                is PineStmt.TypeDef -> NoBranch
                is PineStmt.If -> conditional(statement, scope)
                is PineStmt.Switch -> conditional(statement, scope)
                is PineStmt.For -> loop(statement, scope)
                is PineStmt.ForEach -> loop(statement, scope)
                is PineStmt.While -> loop(statement, scope)
                is PineStmt.Break -> throw PineBreak
                is PineStmt.Continue -> throw PineContinue
            }
        }
        return result
    }

    private fun conditional(statement: PineStmt.If, parent: Scope): Any? {
        val yes = pineTruth(eval(statement.condition, parent), statement.line)
        val branch = if (yes) statement.thenBranch else statement.elseBranch
        return if (branch.isEmpty()) NoBranch else
            block(branch, childScope(parent, "${parent.key}/if:${statement.line}:$yes"))
    }

    private fun conditional(statement: PineStmt.Switch, parent: Scope): Any? {
        val subject = statement.subject?.let { eval(it, parent) }
        for ((index, case) in statement.cases.withIndex()) {
            activeLine = case.line
            charge(1)
            val matches = if (case.condition == null) true else {
                val value = eval(case.condition, parent)
                if (statement.subject == null) pineTruth(value, case.line)
                else binary(subject, "==", value, case.line, charge) == true
            }
            if (matches) return block(case.body, childScope(parent, "${parent.key}/switch:${statement.line}:$index"))
        }
        return NoBranch
    }

    private fun loop(statement: PineStmt.For, parent: Scope, oneIteration: Boolean = false): Any? {
        val from = pineNumber(eval(statement.from, parent), statement.line)
        var to = pineNumber(eval(statement.to, parent), statement.line)
        val step = statement.step?.let { pineNumber(eval(it, parent), statement.line) } ?: 1.0
        if (!from.isFinite() || !to.isFinite()) return NoBranch
        if (!step.isFinite() || step <= 0.0 || step % 1.0 != 0.0 || from % 1.0 != 0.0 || to % 1.0 != 0.0 ||
            maxOf(abs(from), abs(to), step) > 1e12) {
            throw PineException("for 需要有效整数起止值与正步长", statement.line)
        }
        val scope = childScope(parent, "${parent.key}/for:${statement.line}")
        val variable = scope.variables.getOrPut(statement.variable) { newSeries() }
        var index = from
        var result: Any? = NoBranch
        val ascending = to >= from
        while (if (ascending) index <= to else index >= to) {
            activeLine = statement.line
            charge(1)
            variable.set(bar, index, charge)
            try { result = block(statement.body, scope, listOf(variable)) }
            catch (_: PineBreak) { break }
            catch (_: PineContinue) { /* evaluate the next loop boundary */ }
            if (oneIteration) break
            index += if (ascending) step else -step
            to = pineNumber(eval(statement.to, parent), statement.line)
            if (to.isNaN()) break
            if (!to.isFinite() || to % 1.0 != 0.0 || abs(to) > 1e12) throw PineException("for 终点必须是有效整数", statement.line)
        }
        return result
    }

    private fun loop(statement: PineStmt.ForEach, parent: Scope, oneIteration: Boolean = false): Any? {
        val array = arrays.requireArray(eval(statement.collection, parent, temporaryArray = true), statement.line)
        val scope = childScope(parent, "${parent.key}/foreach:${statement.line}")
        val variable = scope.variables.getOrPut(statement.variable) { newSeries() }
        val indexVariable = statement.indexVariable?.takeIf { it != "_" }?.let { scope.variables.getOrPut(it) { newSeries() } }
        var index = 0
        var result: Any? = NoBranch
        // Pine rechecks the live size after every iteration, including when the body removes entries.
        while (index < array.values.size) {
            activeLine = statement.line
            charge(1)
            variable.set(bar, array.values[index], charge)
            indexVariable?.set(bar, index.toDouble(), charge)
            try { result = block(statement.body, scope, listOfNotNull(variable, indexVariable)) }
            catch (_: PineBreak) { break }
            catch (_: PineContinue) { /* continue with the current array's next element */ }
            if (oneIteration) break
            index++
        }
        return result
    }

    private fun loop(statement: PineStmt.While, parent: Scope, oneIteration: Boolean = false): Any? {
        val scope = childScope(parent, "${parent.key}/while:${statement.line}")
        var result: Any? = NoBranch
        while (pineTruth(eval(statement.condition, parent), statement.line)) {
            charge(1)
            try { result = block(statement.body, scope) }
            catch (_: PineBreak) { break }
            catch (_: PineContinue) { /* next iteration, unless this is a var initializer */ }
            if (oneIteration) break
        }
        return result
    }

    private fun evaluateLoop(statement: PineStmt, scope: Scope, oneIteration: Boolean = false): Any? = when (statement) {
        is PineStmt.For -> loop(statement, scope, oneIteration)
        is PineStmt.ForEach -> loop(statement, scope, oneIteration)
        is PineStmt.While -> loop(statement, scope, oneIteration)
        else -> NoBranch
    }

    private fun eval(expr: PineExpr, scope: Scope, temporaryArray: Boolean = false): Any? {
        activeLine = expr.line
        charge(1)
        return when (expr) {
            is PineExpr.Literal -> expr.value
            is PineExpr.ColorLiteral -> {
                val hex = expr.hex.removePrefix("#")
                val value = hex.toLong(16).toInt()
                PineColor(if (hex.length == 8) (value ushr 8) or (value shl 24) else value or 0xFF000000.toInt())
            }
            is PineExpr.Name -> name(expr, scope, bar)
            is PineExpr.Field -> records.get(eval(expr.receiver, scope), expr.name, expr.line)
            is PineExpr.Unary -> {
                val value = eval(expr.value, scope)
                when (expr.operator) {
                    "not" -> !pineTruth(value, expr.line)
                    "-" -> -pineNumber(value, expr.line)
                    "+" -> pineNumber(value, expr.line)
                    else -> throw PineException("不支持的运算符 ${expr.operator}", expr.line)
                }
            }
            is PineExpr.Binary -> {
                val left = eval(expr.left, scope)
                when (expr.operator) {
                    "and", "or" -> {
                        val first = pineTruth(left, expr.line)
                        // v5 evaluates both operands; v6 only evaluates the right when needed.
                        val evaluateRight = script.program.version < 6 || if (expr.operator == "and") first else !first
                        val second = if (evaluateRight) pineTruth(eval(expr.right, scope), expr.line) else false
                        if (expr.operator == "and") first && second else first || second
                    }
                    else -> binary(left, expr.operator, eval(expr.right, scope), expr.line, charge)
                }
            }
            is PineExpr.Choose -> if (pineTruth(eval(expr.condition, scope), expr.line)) eval(expr.yes, scope) else eval(expr.no, scope)
            is PineExpr.Tuple -> PineTuple(expr.values.map { eval(it, scope) })
            is PineExpr.LoopValue -> evaluateLoop(expr.loop, scope).let { if (it === NoBranch) null else it }
            is PineExpr.IfValue -> {
                val result = conditional(expr.conditional, scope)
                if (result !== NoBranch) result else if (script.program.version >= 6 && "${scope.key}:${expr.line}" in script.booleanConditionalSites) false else null
            }
            is PineExpr.SwitchValue -> {
                val result = conditional(expr.conditional, scope)
                if (result !== NoBranch) result else if (script.program.version >= 6 && "${scope.key}:${expr.line}" in script.booleanConditionalSites) false else null
            }
            is PineExpr.History -> history(expr, scope)
            is PineExpr.Call -> call(expr, scope, temporaryArray)
        }
    }

    private fun history(expr: PineExpr.History, scope: Scope): Any? {
        val value = expr.value
        val series = if (value is PineExpr.Name) null else history.getOrPut("${scope.key}:${expr.id}") { newSeries() }.also {
            it.set(bar, eval(value, scope), charge)
        }
        val offset = pineNumber(eval(expr.offset, scope), expr.line)
        if (offset.isNaN()) return null
        if (!offset.isFinite() || offset < 0 || offset % 1.0 != 0.0 || offset > MAX_PINE_HISTORY) {
            throw PineException("历史偏移必须是 0–$MAX_PINE_HISTORY 的整数", expr.line)
        }
        val index = bar - offset.toInt()
        if (index < 0) return if (value is PineExpr.Name &&
            (scope.variable(value.path)?.isBoolean == true || value.path.startsWith("barstate.") ||
                value.path in setOf("timeframe.isseconds", "timeframe.isminutes", "timeframe.isintraday", "timeframe.isdaily",
                    "timeframe.isweekly", "timeframe.ismonthly", "timeframe.isdwm"))) false else null
        return if (value is PineExpr.Name) name(value, scope, index) else series?.get(index)
    }

    private fun name(expr: PineExpr.Name, scope: Scope, index: Int): Any? {
        val path = expr.path
        if (path in pineDrawingEnumerations) {
            val type = path.substringBefore('.')
            return arrays.readOnly(type, objects.ids(type), charge)
        }
        if (path in pineMarketNames) return market(path, index)
        script.enumValues[path]?.let { return it }
        pineConstants[path]?.let { return it }
        if (path == "na") return null
        scope.variable(path)?.let { return it.get(index) }
        val parts = path.split('.')
        var value: Any? = scope.variable(parts.first())?.get(index) ?: return null
        for (field in parts.drop(1)) value = records.get(value, field, expr.line)
        return value
    }

    private fun market(name: String, index: Int): Any? {
        val candle = candles[index]
        return when (name) {
            "open" -> candle.open / factor
            "high" -> candle.high / factor
            "low" -> candle.low / factor
            "close" -> candle.close / factor
            "volume" -> candle.volume?.toDouble() ?: Double.NaN
            "time" -> (frameWindows?.getOrNull(index)?.start ?: candle.timeMs).toDouble()
            "time_close" -> frameWindows?.getOrNull(index)?.end?.let { if (it == Long.MAX_VALUE) Double.NaN else it.toDouble() }
                ?: (candle.timeMs.toDouble() + timeframe.millis)
            "time_tradingday" -> tradingDayTimestamp(index)
            "timenow" -> executionTime.toDouble()
            "hl2" -> (candle.high.toDouble() + candle.low) / (factor * 2)
            "hlc3" -> (candle.high.toDouble() + candle.low + candle.close) / (factor * 3)
            "ohlc4" -> (candle.open.toDouble() + candle.high + candle.low + candle.close) / (factor * 4)
            "hlcc4" -> (candle.high.toDouble() + candle.low + candle.close * 2.0) / (factor * 4)
            "bar_index" -> index.toDouble()
            "last_bar_index" -> candles.lastIndex.toDouble()
            "last_bar_time" -> candles.last().timeMs.toDouble()
            "syminfo.ticker", "syminfo.tickerid" -> instrument.symbol.take(MAX_PINE_TEXT)
            "syminfo.mintick" -> instrument.tickSize / factor
            "syminfo.currency" -> instrument.currency.take(MAX_PINE_TEXT)
            "syminfo.timezone" -> exchangeTimeZone.id
            "chart.fg_color" -> PineColor(chartForeground)
            "chart.bg_color" -> PineColor(chartBackground)
            "timeframe.period" -> (frameResolution ?: PineResolution.fromChart(timeframe)).period
            "timeframe.multiplier" -> (frameResolution ?: PineResolution.fromChart(timeframe)).count.toDouble()
            "timeframe.isseconds" -> (frameResolution ?: PineResolution.fromChart(timeframe)).unit == PineResolutionUnit.SECOND
            "timeframe.isminutes" -> (frameResolution ?: PineResolution.fromChart(timeframe)).unit == PineResolutionUnit.MINUTE
            "timeframe.isintraday" -> (frameResolution ?: PineResolution.fromChart(timeframe)).isIntraday
            "timeframe.isdaily" -> (frameResolution ?: PineResolution.fromChart(timeframe)).unit == PineResolutionUnit.DAY
            "timeframe.isweekly" -> (frameResolution ?: PineResolution.fromChart(timeframe)).unit == PineResolutionUnit.WEEK
            "timeframe.ismonthly" -> (frameResolution ?: PineResolution.fromChart(timeframe)).unit == PineResolutionUnit.MONTH
            "timeframe.isdwm" -> !(frameResolution ?: PineResolution.fromChart(timeframe)).isIntraday
            in pineDateFields -> pineDateField(name, frameWindows?.getOrNull(index)?.start ?: candle.timeMs, exchangeTimeZone)
            "barstate.isfirst" -> index == 0
            "barstate.islast" -> states[index].last
            "barstate.islastconfirmedhistory" -> states[index].lastConfirmedHistory
            "barstate.isconfirmed" -> states[index].confirmed
            "barstate.isnew" -> states[index].new
            "barstate.ishistory" -> !states[index].realtime
            "barstate.isrealtime" -> states[index].realtime
            "ta.tr" -> trueRange(index)
            else -> null
        }
    }

    private fun trueRange(index: Int): Double {
        if (index == 0) return Double.NaN
        val candle = candles[index]
        val previous = candles[index - 1].close.toDouble()
        return maxOf(candle.high.toDouble() - candle.low, abs(candle.high - previous), abs(candle.low - previous)) / factor
    }

    private fun tradingDate(index: Int): LocalDate {
        val candle = candles[index]
        val cme = usesCmeElectronicSession(instrument.symbol)
        if (cme && timeframe == Timeframe.D1 && !sessionRegular)
            return Instant.fromEpochMilliseconds(candle.timeMs).toLocalDateTime(TimeZone.UTC).date
        val zone = if (cme) TimeZone.of("America/Chicago") else TimeZone.UTC
        val moment = if (cme && !sessionRegular && timeframe.seconds < Timeframe.DAY)
            cmeElectronicSessionAt(candle.timeMs)?.closeMs ?: candle.timeMs else candle.timeMs
        return Instant.fromEpochMilliseconds(moment).toLocalDateTime(zone).date
    }

    private fun tradingDayTimestamp(index: Int): Double {
        val lastSessionEnd = frameWindows?.getOrNull(index)?.end?.takeIf {
            it != Long.MAX_VALUE && timeframe.seconds > Timeframe.DAY
        }
        val date = lastSessionEnd?.let { Instant.fromEpochMilliseconds(it - 1).toLocalDateTime(exchangeTimeZone).date }
            ?: tradingDate(index)
        return date.toEpochDays().toDouble() * 86_400_000.0
    }

    private val exchangeTimeZone = if (usesCmeElectronicSession(instrument.symbol))
        TimeZone.of("America/Chicago") else TimeZone.UTC
    private val sessions = mutableMapOf<String, PineSession>()
    private val currentResolution = frameResolution ?: PineResolution.fromChart(timeframe)
    private val currentPeriod = currentResolution.period
    private val sessionZones = mutableMapOf<String, TimeZone>()

    private fun session(text: String): PineSession? = sessions[text] ?: parsePineSession(text)?.also {
        if (sessions.size < 128) sessions[text] = it
    }

    private fun sessionTime(close: Boolean, args: PineArgs): Double {
        val text = args.text("timeframe")
        val resolution = if (text.isBlank() || text == currentPeriod) currentResolution else pineParseResolution(text)
            ?: args.error("无效的交易时段周期：$text")
        val sessionText = args.text("session").trim()
        val candle = candles[bar]
        if (sessionText.isEmpty()) {
            if (resolution == currentResolution) return market(if (close) "time_close" else "time", bar) as Double
            args.error("time 的跨周期调用目前需要自定义日内交易时段")
        }
        if (!resolution.isIntraday) args.error("time 的自定义交易时段目前仅支持日内周期")
        val session = session(sessionText) ?: args.error("无效的交易时段：$sessionText")
        val zoneText = args.text("timezone")
        val zone = sessionZones[zoneText] ?: pineTimeZone(zoneText, exchangeTimeZone, args).also {
            if (sessionZones.size < 32) sessionZones[zoneText] = it
        }
        return session.barTime(candle.timeMs, resolution.nominalFrame.millis, zone, close)
    }

    private fun timeframeChanged(periodText: String, line: Int): Boolean {
        val period = pineParseResolution(periodText) ?: throw PineException("timeframe.change 的周期无效：$periodText", line)
        if (period.unit == PineResolutionUnit.DAY && period.count != 1 || period.unit == PineResolutionUnit.WEEK && period.count != 1 ||
            period.unit == PineResolutionUnit.MONTH && 12 % period.count != 0)
            throw PineException("timeframe.change 暂不支持此多日历周期：$periodText", line)
        if (bar == 0) return false
        fun key(index: Int): Long {
            if (period.isIntraday) {
                val time = candles[index].timeMs
                val span = if (period.unit == PineResolutionUnit.SECOND) period.count * 1_000L else period.count * 60_000L
                if (sessionRegular) return regularChartBucket(instrument.symbol, period.nominalFrame, time)
                    ?: throw PineException("K 线时间不在常规交易时段内，无法计算周期边界", line)
                val session = if (usesCmeElectronicSession(instrument.symbol)) cmeElectronicSessionAt(time) else null
                val quotient = time / span - if (time < 0 && time % span != 0L) 1 else 0
                return if (session != null) session.openMs + (time - session.openMs) / span * span else quotient * span
            }
            val date = tradingDate(index)
            return when (period.unit) {
                PineResolutionUnit.DAY -> date.toEpochDays().toLong()
                PineResolutionUnit.WEEK -> (date.toEpochDays() - date.dayOfWeek.ordinal).toLong()
                PineResolutionUnit.MONTH -> (date.year.toLong() * 12 + date.month.ordinal) / period.count
                else -> 0L
            }
        }
        return key(bar) != key(bar - 1)
    }

    private fun call(call: PineExpr.Call, scope: Scope, temporaryArray: Boolean): Any? {
        if (!call.isMethod && call.name == "indicator") return null
        if (!call.isMethod && call.name in pineRequestSignatures) return security(call, scope)
        val site = "${scope.key}:${call.id}"
        val method = if (call.isMethod) script.methodCalls[site]
            ?: throw PineException("无法确定方法 ${call.name} 的接收类型", call.line) else null
        val name = method?.name ?: call.name
        val names = method?.arguments ?: script.arguments.getValue(call.id)
        val readsArray = name in pineArrayReaders || name == "array.slice" && temporaryArray
        val values = buildMap { call.arguments.forEachIndexed { index, arg ->
            val parameter = names[index]
            // An immediate read can discard its temporary row and slice at the end of this expression.
            put(parameter, eval(arg.value, scope, temporaryArray = readsArray && parameter == "id"))
        } }
        activeLine = call.line
        val args = PineArgs(call.line, values)
        val function = if (method == null) script.userFunctions[name] else method.function
        if (function != null) return userFunction(function, call, args, scope, site)
        val candle = candles[bar]
        when (name) {
            "request.footprint" -> return footprints.request(bar, candle, states[bar], args, charge)
            "max_bars_back" -> {
                // This interpreter already retains up to 5,000 prior values for every series.
                args.integer("num", MAX_PINE_HISTORY, 0, MAX_PINE_HISTORY)
                return null
            }
            "time", "time_close" -> return sessionTime(name == "time_close", args)
            in pineDateFields -> {
                val time = args.number("time")
                return if (time.isFinite() && time in -62_135_596_800_000.0..253_402_300_799_999.0)
                    pineDateField(name, time.toLong(), pineTimeZone(args.text("timezone"), exchangeTimeZone, args))
                else Double.NaN
            }
            "timestamp" -> return pineTimestamp(args, exchangeTimeZone)
            "timeframe.in_seconds" -> {
                val period = args.text("timeframe")
                val selected = if (period.isBlank()) frameResolution ?: PineResolution.fromChart(timeframe)
                    else pineParseResolution(period) ?: args.error("无效的周期：$period")
                return selected.secondsForPine.toDouble()
            }
            "timeframe.from_seconds" -> return pineFrameFromSeconds(args.integer("seconds", 1, Int.MIN_VALUE, Int.MAX_VALUE))
            "timeframe.change" -> return timeframeChanged(args.text("timeframe"), call.line)
            "runtime.error" -> throw PineException(args.text("message"), call.line)
            "request.earnings", "request.dividends", "request.splits" ->
                throw PineException("当前行情源不提供财报、分红或拆股数据，无法使用此锚点", call.line)
        }
        script.userTypes[name.substringBeforeLast('.', "")]?.let { definition ->
            when (name.substringAfterLast('.')) {
                "new" -> {
                    val fields = definition.fields.associate { field ->
                        val value = if (args.has(field.name)) args[field.name] else field.default?.let { eval(it, this.scope) }
                            ?: if (field.type == "bool") false else null
                        validateParameter(PineParameter(field.name, field.type, null, null, field.line), value, call.line)
                        field.name to value
                    }
                    return records.create(definition.name, fields, call.line)
                }
                "copy" -> return records.copy(args["id"], call.line)
            }
        }
        val runtimeSite = callSites.getOrPut(site) {
            if (callSites.size >= MAX_RUNTIME_CALL_SITES) throw PineException("函数调用实例数量超过限制", call.line)
            callSites.size
        }
        val value = when (name) {
            in pineInputSignatures -> defaultInput(name, call.id, args)
            in pineFunctionSignatures -> functions.call(name, runtimeSite, args, bar, trueRange(bar), candle.high / factor, candle.low / factor,
                candle.volume?.toDouble() ?: Double.NaN, candle.close / factor,
                sessionChanged = if (name == "ta.vwap" && !args.has("anchor")) timeframeChanged("1D", call.line) else false, charge = charge)
            in pineTableSignatures -> tables.call(name, args, charge)
            in pineObjectSignatures -> objects.call(name, args, script.overlay)
            in pineFootprintSignatures -> pineFootprintValue(name, args, arrays, charge)
            in pineCollectionSignatures -> collections.call(name, args, arrays, charge, temporaryArray)
            in pineArraySignatures -> if (name == "array.copy" && args["id"] is PineRecordRef) records.copy(args["id"], call.line)
                else if (args["id"] is PineMapRef || args["id"] is PineMatrixRef) collections.call(name, args, arrays, charge)
                else arrays.call(name, args, charge, script.arrayConstructTypes[site], temporaryArray)
            else -> when {
                name.startsWith("array.new<") -> arrays.call(name, args, charge)
                name.startsWith("map.new<") || name.startsWith("matrix.new<") -> collections.call(name, args, arrays, charge)
                else -> visuals.call(name, call.id, args, bar)
            }
        }
        return when (value) {
            is Double -> value.finiteOrNaN()
            is String -> value.take(MAX_PINE_STRING)
            else -> value
        }
    }

    private fun userFunction(fn: PineStmt.Function, call: PineExpr.Call, args: PineArgs, scope: Scope, site: String): Any? {
        val local = childScope(this.scope, "${scope.key}/call:${call.id}")
        val params = fn.parameters.map { parameter ->
            val value = if (args.has(parameter.name)) args[parameter.name]
                else eval(parameter.default ?: throw PineException("缺少参数 ${parameter.name}", call.line), scope)
            validateParameter(parameter, value, call.line)
            local.variables.getOrPut(parameter.name) { newSeries(isBoolean = parameter.type == "bool") }
                .also { it.set(bar, value, charge) }
        }
        val result = block(fn.body, local, params)
        return if (result !== NoBranch) result else {
            if (script.program.version >= 6 && site in script.booleanCallSites) false else null
        }
    }

    private fun security(call: PineExpr.Call, scope: Scope): Any? {
        val lower = call.name == "request.security_lower_tf"
        val names = script.arguments.getValue(call.id)
        val expressions = names.zip(call.arguments.map { it.value }).toMap()
        val symbol = eval(expressions.getValue("symbol"), scope) as? String
            ?: throw PineException("request.security 的品种必须是字符串", call.line)
        val requestedInstrument = pineResolveSymbol(symbol, instrument, security?.instruments.orEmpty())
            ?: throw PineException("无法匹配期货连续品种：$symbol", call.line)
        val text = eval(expressions.getValue("timeframe"), scope) as? String
            ?: throw PineException("request.security 的周期必须是字符串", call.line)
        val current = frameResolution ?: PineResolution.fromChart(timeframe)
        val target = if (text.isBlank()) current else pineParseResolution(text)
            ?: throw PineException("不支持的跨周期格式：$text", call.line)
        val expression = expressions.getValue("expression")
        val gaps = expressions["gaps"]?.let { eval(it, scope) } ?: PineBarMerge.GAPS_OFF
        val lookahead = expressions["lookahead"]?.let { eval(it, scope) } ?: PineBarMerge.LOOKAHEAD_OFF
        if (gaps !in setOf(PineBarMerge.GAPS_ON, PineBarMerge.GAPS_OFF) ||
            lookahead !in setOf(PineBarMerge.LOOKAHEAD_ON, PineBarMerge.LOOKAHEAD_OFF))
            throw PineException("request.security 的 gaps 或 lookahead 参数无效", call.line)
        val same = requestedInstrument.symbol == instrument.symbol &&
            (target == current || frameResolution == null && !target.aggregated && target.nominalFrame == timeframe)
        if (!lower && same) return eval(expression, scope)
        if (lower && target.nominalFrame.seconds > timeframe.seconds) {
            val ignore = expressions["ignore_invalid_timeframe"]?.let { pineTruth(eval(it, scope), call.line) } ?: false
            if (!ignore) throw PineException("request.security_lower_tf 的周期必须不高于图表周期", call.line)
            return intrabarArrays(call, scope, emptyList(), invalid = true)
        }
        if (scope !== this.scope && pineSecurityReferencesLocal(expression) { name ->
                scope.variable(name)?.let { it !== this.scope.variable(name) } == true
            }) throw PineException("跨周期表达式暂不支持引用局部变量", call.line)
        val data = security ?: if (same) PineSecurityContext(emptyMap()) else throw PineSecurityPending(target.sourceFrame)
        if (lower) {
            val rows = data.intrabars(script, call, scope.key, requestedInstrument, timeframe, candles, bar, states[bar],
                target, expression, chartForeground, chartBackground, inputOverrides, checkCancelled, chartInstrument = instrument, sameContext = same)
            return intrabarArrays(call, scope, rows)
        }
        return data.value(script, call, scope.key, requestedInstrument, timeframe, candles, bar, states[bar], target, expression,
            gaps as PineBarMerge, lookahead as PineBarMerge, chartForeground, chartBackground, inputOverrides, checkCancelled, chartInstrument = instrument)
    }

    private fun intrabarArrays(call: PineExpr.Call, scope: Scope, rows: List<Any?>, invalid: Boolean = false): Any? {
        fun columns(type: PineSecurityType?, data: List<Any?>): Any? = when (type) {
            is PineSecurityType.Tuple -> PineTuple(type.items.mapIndexed { index, member ->
                columns(member, data.map { (it as? PineTuple)?.values?.getOrNull(index) })
            })
            else -> if (invalid) null else arrays.create(when (type) {
                PineSecurityType.BooleanValue -> "bool"
                is PineSecurityType.Value -> type.kind
                else -> "float"
            }, data, call.line, charge, requested = true)
        }
        return columns(script.securityTypes["${scope.key}:${call.id}"], rows)
    }

    private fun validateParameter(parameter: PineParameter, value: Any?, line: Int) {
        val type = parameter.type ?: return
        val valid = if (pineNa(value)) type != "bool" else when {
            type == "float" -> value is Double
            type == "int" -> value is Double && value.isFinite() && value % 1.0 == 0.0
            type == "bool" -> value is Boolean
            type == "string" -> value is String
            type == "color" -> value is PineColor
            type.startsWith("array<") -> value is PineArray && value.type == type.substringAfter('<').substringBefore('>')
            type.startsWith("map<") -> value is PineMapRef && value.typeName == type
            type.startsWith("matrix<") -> value is PineMatrixRef && value.typeName == type
            type == "table" -> value is PineTableRef
            type == "footprint" -> value is PineFootprint
            type == "volume_row" -> value is PineVolumeRow
            type in setOf("line", "label", "box") -> objects.isReference(type, value)
            value is PineEnumValue -> value.typeName == type
            value is PineRecordRef -> value.typeName == type
            else -> false
        }
        if (!valid) throw PineException("函数参数 ${parameter.name} 需要 $type 类型", line)
    }

    private fun defaultInput(name: String, id: Int, args: PineArgs): Any? {
        parsedInputs[id]?.let { value ->
            val spec = script.inputs.firstOrNull { it.callId == id }
            return if (spec?.kind == PineInputKind.SOURCE) market(value as String, bar) else value
        }
        val kind = name.removePrefix("input.")
        return when (kind) {
            "bool" -> args.bool("defval")
            "string", "text_area", "timeframe", "symbol" -> args.text("defval")
            "session" -> args.text("defval").trim().also {
                if (session(it) == null) args.error("input.session 的默认交易时段无效")
            }
            "color" -> args.color("defval")?.let(::PineColor)
            "enum" -> args["defval"] as? PineEnumValue ?: args.error("input.enum 需要枚举默认值")
            "int", "float", "source" -> {
                val value = args.number("defval")
                if (kind == "int" && value.isFinite() && value % 1.0 != 0.0) args.error("input.int 需要整数默认值")
                if ((args.has("minval") && value < args.number("minval")) || (args.has("maxval") && value > args.number("maxval"))) {
                    args.error("输入默认值超出 minval 或 maxval")
                }
                value
            }
            else -> args["defval"].also {
                if (!pineNa(it) && it !is Double && it !is String && it !is Boolean && it !is PineColor) args.error("input 默认值类型不支持")
            }
        }
    }
}

private fun Double.finiteOrNaN() = takeIf { it.isFinite() } ?: Double.NaN

private fun binary(left: Any?, operator: String, right: Any?, line: Int, charge: (Int) -> Unit): Any? {
    if (operator == "==" || operator == "!=") {
        if (pineNa(left) || pineNa(right)) return false
        // Double comparison deliberately uses numeric equality (including +0.0 vs. -0.0).
        val equal = if (left is Double && right is Double) left.toDouble() == right.toDouble() else {
            if (left is String && right is String) charge(minOf(left.length, right.length) / 8)
            left == right
        }
        return if (operator == "==") equal else !equal
    }
    if (left is PineDisplay && right is PineDisplay) {
        if (operator == "+") return PineDisplay(left.bits or right.bits)
        if (operator == "-") return PineDisplay(left.bits and right.bits.inv())
    }
    if (operator == "+" && left is String && right is String) {
        charge((left.length + right.length) / 8)
        if (left.length >= MAX_PINE_STRING) return left
        return left + right.take(MAX_PINE_STRING - left.length)
    }
    val a = pineNumber(left, line)
    val b = pineNumber(right, line)
    return when (operator) {
        "+" -> (a + b).finiteOrNaN()
        "-" -> (a - b).finiteOrNaN()
        "*" -> (a * b).finiteOrNaN()
        "/" -> (a / b).finiteOrNaN()
        "%" -> (a - b * floor(a / b)).finiteOrNaN()
        "<" -> a < b
        "<=" -> a <= b
        ">" -> a > b
        ">=" -> a >= b
        else -> throw PineException("不支持的运算符 $operator", line)
    }
}
