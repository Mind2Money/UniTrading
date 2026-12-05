package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.math.abs
import kotlin.math.pow

internal fun pinePriceFactor(instrument: Instrument): Double = 10.0.pow(instrument.priceDecimals)
internal fun pineReplaySample(candles: List<Candle>): List<Candle> =
    if (candles.size <= MAX_PINE_BARS) candles else candles.subList(candles.size - MAX_PINE_BARS, candles.size)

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

/** Snapshot replay makes the changing last bar deterministic: no speculative object or variable survives a replay. */
internal fun runPine(
    script: PineScript, candles: List<Candle>, instrument: Instrument, timeframe: Timeframe,
    chartForeground: Int = 0xFF363A45.toInt(), chartBackground: Int = 0xFFFFFFFF.toInt(), lastBarConfirmed: Boolean = true,
    inputOverrides: Map<String, String> = emptyMap(),
    checkCancelled: () -> Unit = {},
): PineResult = PineRuntime(script, pineReplaySample(candles), instrument, timeframe, chartForeground, chartBackground, lastBarConfirmed, inputOverrides, checkCancelled).run()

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
) {
    private object NoBranch
    private class Scope(val parent: Scope?, val key: String) {
        val variables = mutableMapOf<String, Series>()
        var entry = 0

        fun enter(loopVariable: Series?) { entry++; loopVariable?.let(::define) }
        fun define(series: Series) { series.scopeEntry = entry }
        fun variable(name: String): Series? = variables[name]?.takeIf { it.scopeEntry == entry } ?: parent?.variable(name)
    }

    private class Series(size: Int, val carry: Boolean, val intrabar: Boolean = false, var isBoolean: Boolean = false) {
        private val values = arrayOfNulls<Any?>(size)
        var scopeEntry = -1
        var last = -1
            private set

        fun get(index: Int): Any? = if (index < 0) null else values[if (carry && last >= 0) minOf(index, last) else index]
        fun set(bar: Int, value: Any?, charge: (Int) -> Unit) {
            if (value is Boolean) isBoolean = true
            if (carry && last >= 0 && bar > last + 1) {
                charge(bar - last - 1)
                values.fill(values[last], last + 1, bar)
            }
            values[bar] = value
            last = bar
        }

        fun checkpoint(size: Int, arrays: Map<PineArray, PineArray>): Series = Series(size, carry, intrabar, isBoolean).also { copy ->
            for (index in 0 until minOf(size, values.size)) {
                val value = values[index]
                copy.values[index] = if (value is PineArray) arrays[value] ?: value else value
            }
            copy.scopeEntry = scopeEntry
            copy.last = last
        }
    }

    private val factor = pinePriceFactor(instrument)
    private var scope = Scope(null, "root")
    private val scopes = mutableMapOf<String, Scope>()
    private val history = mutableMapOf<Int, Series>()
    private var functions = PineFunctions()
    private var objects = PineObjects(script.lineLimit, script.labelLimit, script.boxLimit)
    private var arrays = PineArrays(objects, script.program.version)
    private val parsedInputs = buildMap<Int, Any> {
        for (spec in script.inputs) {
            val raw = inputOverrides[spec.key] ?: continue
            put(spec.callId, spec.parse(raw) ?: throw PineException("参数 ${spec.title} 的值无效", spec.line))
        }
    }
    private var visuals = PineVisuals(script.overlay, candles, factor)
    private val states = MutableList(candles.size) { PineBarState() }
    private var intrabarSeeds: Map<String, PineIntrabarValue> = emptyMap()
    private val appliedSeeds = mutableSetOf<String>()
    private val restoredArrays = mutableMapOf<PineArray, PineArray>()
    private var bar = 0
    private var totalWork = 0
    private var barWork = 0
    private var untilCancellationCheck = 512
    private var activeLine = 1
    private val charge: (Int) -> Unit = { cost ->
        totalWork += cost
        barWork += cost
        untilCancellationCheck -= cost
        // Array-based indicators may visit several historical objects on each candle. Keep a
        // stricter per-bar bound while allowing bounded multi-bar scripts to finish a replay.
        if (totalWork > 20_000_000 || barWork > 25_000) throw PineException("脚本计算量超过限制", activeLine)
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
        return visuals.result(script.title, objects.snapshot())
    }

    /** Fork the last committed execution. Mutable arrays and visual buffers are never shared. */
    fun checkpoint(nextCandles: List<Candle>): PineRuntime {
        require(nextCandles.size >= candles.size)
        val copy = PineRuntime(script, nextCandles, instrument, timeframe, chartForeground, chartBackground,
            lastBarConfirmed, inputOverrides, checkCancelled)
        copy.functions = functions.checkpoint()
        copy.objects = objects.checkpoint()
        val (newArrays, references) = arrays.checkpoint(copy.objects)
        copy.arrays = newArrays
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
                null, is Double, is Boolean, is String, is PineColor -> PineIntrabarValue.Scalar(value)
                else -> throw PineException("varip 暂不支持这种对象类型", activeLine)
            }
            put("${local.key}:$name", stored)
        }
    }

    private fun block(statements: List<PineStmt>, scope: Scope, loopVariable: Series? = null): Any? {
        scope.enter(loopVariable)
        var result: Any? = NoBranch
        for (statement in statements) {
            activeLine = statement.line
            charge(1)
            result = when (statement) {
                is PineStmt.Declare -> {
                    val series = scope.variables.getOrPut(statement.name) {
                        Series(candles.size, statement.persistent, statement.intrabar, statement.declaredType == "bool")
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
                    if (!statement.persistent || series.last == -1) series.set(bar, eval(statement.initializer, scope), charge)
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
                is PineStmt.Evaluate -> eval(statement.expression, scope)
                is PineStmt.If -> conditional(statement, scope)
                is PineStmt.Switch -> conditional(statement, scope)
                is PineStmt.For -> loop(statement, scope)
                is PineStmt.ForEach -> loop(statement, scope)
            }
        }
        return result
    }

    private fun conditional(statement: PineStmt.If, parent: Scope): Any? {
        val yes = pineTruth(eval(statement.condition, parent), statement.line)
        val branch = if (yes) statement.thenBranch else statement.elseBranch
        return if (branch.isEmpty()) NoBranch else
            block(branch, scopes.getOrPut("if:${statement.line}:$yes") { Scope(parent, "${parent.key}/if:${statement.line}:$yes") })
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
            if (matches) return block(case.body, scopes.getOrPut("switch:${statement.line}:$index") { Scope(parent, "${parent.key}/switch:${statement.line}:$index") })
        }
        return NoBranch
    }

    private fun loop(statement: PineStmt.For, parent: Scope): Any? {
        val from = pineNumber(eval(statement.from, parent), statement.line)
        val to = pineNumber(eval(statement.to, parent), statement.line)
        val step = statement.step?.let { pineNumber(eval(it, parent), statement.line) } ?: 1.0
        if (!from.isFinite() || !to.isFinite()) return NoBranch
        if (!step.isFinite() || step <= 0.0 || step % 1.0 != 0.0 || from % 1.0 != 0.0 || to % 1.0 != 0.0 ||
            maxOf(abs(from), abs(to), step) > 1e12) {
            throw PineException("for 需要有效整数起止值与正步长", statement.line)
        }
        val scope = scopes.getOrPut("for:${statement.line}") { Scope(parent, "${parent.key}/for:${statement.line}") }
        val variable = scope.variables.getOrPut(statement.variable) { Series(candles.size, false) }
        var index = from
        var result: Any? = NoBranch
        while (if (to >= from) index <= to else index >= to) {
            activeLine = statement.line
            charge(1)
            variable.set(bar, index, charge)
            result = block(statement.body, scope, variable)
            index += if (to >= from) step else -step
        }
        return result
    }

    private fun loop(statement: PineStmt.ForEach, parent: Scope): Any? {
        val array = arrays.requireArray(eval(statement.collection, parent), statement.line)
        val scope = scopes.getOrPut("foreach:${statement.line}") { Scope(parent, "${parent.key}/foreach:${statement.line}") }
        val variable = scope.variables.getOrPut(statement.variable) { Series(candles.size, false) }
        var index = 0
        var result: Any? = NoBranch
        // Pine rechecks the live size after every iteration, including when the body removes entries.
        while (index < array.values.size) {
            activeLine = statement.line
            charge(1)
            variable.set(bar, array.values[index], charge)
            result = block(statement.body, scope, variable)
            index++
        }
        return result
    }

    private fun eval(expr: PineExpr, scope: Scope): Any? {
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
            is PineExpr.IfValue -> {
                val result = conditional(expr.conditional, scope)
                if (result !== NoBranch) result else if (script.program.version >= 6 && expr.line in script.booleanIfLines) false else null
            }
            is PineExpr.SwitchValue -> {
                val result = conditional(expr.conditional, scope)
                if (result !== NoBranch) result else if (script.program.version >= 6 && expr.line in script.booleanIfLines) false else null
            }
            is PineExpr.History -> history(expr, scope)
            is PineExpr.Call -> call(expr, scope)
        }
    }

    private fun history(expr: PineExpr.History, scope: Scope): Any? {
        val value = expr.value
        val series = if (value is PineExpr.Name) null else history.getOrPut(expr.id) { Series(candles.size, false) }.also {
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
                value.path in setOf("timeframe.isseconds", "timeframe.isminutes", "timeframe.isintraday", "timeframe.isdaily"))) false else null
        return if (value is PineExpr.Name) name(value, scope, index) else series?.get(index)
    }

    private fun name(expr: PineExpr.Name, scope: Scope, index: Int): Any? {
        val path = expr.path
        if (path in pineMarketNames) return market(path, index)
        pineConstants[path]?.let { return it }
        if (path == "na") return null
        return scope.variable(path)?.get(index)
    }

    private fun market(name: String, index: Int): Any? {
        val candle = candles[index]
        return when (name) {
            "open" -> candle.open / factor
            "high" -> candle.high / factor
            "low" -> candle.low / factor
            "close" -> candle.close / factor
            "volume" -> candle.volume?.toDouble() ?: Double.NaN
            "time" -> candle.timeMs.toDouble()
            "time_close" -> candle.timeMs.toDouble() + timeframe.millis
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
            "chart.fg_color" -> PineColor(chartForeground)
            "chart.bg_color" -> PineColor(chartBackground)
            "timeframe.period" -> when {
                timeframe.isDaily -> "${timeframe.seconds / Timeframe.DAY}D"
                timeframe.isSeconds -> "${timeframe.seconds}S"
                else -> (timeframe.seconds / Timeframe.MINUTE).toString()
            }
            "timeframe.multiplier" -> (if (timeframe.isDaily) timeframe.seconds / Timeframe.DAY else if (timeframe.isSeconds) timeframe.seconds else timeframe.seconds / Timeframe.MINUTE).toDouble()
            "timeframe.isseconds" -> timeframe.isSeconds
            "timeframe.isminutes" -> !timeframe.isDaily && !timeframe.isSeconds
            "timeframe.isintraday" -> timeframe.seconds < Timeframe.DAY
            "timeframe.isdaily" -> timeframe.isDaily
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

    private fun call(call: PineExpr.Call, scope: Scope): Any? {
        if (call.name == "indicator") return null
        val names = script.arguments.getValue(call.id)
        val values = buildMap { call.arguments.forEachIndexed { index, arg -> put(names[index], eval(arg.value, scope)) } }
        activeLine = call.line
        val args = PineArgs(call.line, values)
        val candle = candles[bar]
        val value = when (call.name) {
            in pineInputSignatures -> defaultInput(call.name, call.id, args)
            in pineFunctionSignatures -> functions.call(call.name, call.id, args, bar, trueRange(bar), candle.high / factor, candle.low / factor, charge)
            in pineObjectSignatures -> objects.call(call.name, args, script.overlay)
            in pineArraySignatures -> arrays.call(call.name, args, charge)
            else -> visuals.call(call.name, call.id, args, bar)
        }
        return when (value) {
            is Double -> value.finiteOrNaN()
            is String -> value.take(MAX_PINE_TEXT)
            else -> value
        }
    }

    private fun defaultInput(name: String, id: Int, args: PineArgs): Any? {
        parsedInputs[id]?.let { return it }
        val kind = name.removePrefix("input.")
        return when (kind) {
            "bool" -> args.bool("defval")
            "string" -> args.text("defval")
            "color" -> args.color("defval")?.let(::PineColor)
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
    if (operator == "+" && left is String && right is String) {
        charge((left.length + right.length) / 8)
        if (left.length >= MAX_PINE_TEXT) return left
        return left + right.take(MAX_PINE_TEXT - left.length)
    }
    val a = pineNumber(left, line)
    val b = pineNumber(right, line)
    return when (operator) {
        "+" -> (a + b).finiteOrNaN()
        "-" -> (a - b).finiteOrNaN()
        "*" -> (a * b).finiteOrNaN()
        "/" -> (a / b).finiteOrNaN()
        "%" -> (a % b).finiteOrNaN()
        "<" -> a < b
        "<=" -> a <= b
        ">" -> a > b
        ">=" -> a >= b
        else -> throw PineException("不支持的运算符 $operator", line)
    }
}
