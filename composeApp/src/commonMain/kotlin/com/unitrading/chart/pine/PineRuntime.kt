package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.CmeElectronicSession
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.broker.usesCmeElectronicSession
import com.unitrading.chart.regularChartSession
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

internal fun PineScript.initialHistoryLimit(frame: Timeframe, overrides: Map<String, String>): Int {
    val automatic = historyLimit(frame)
    val available = maxOf(automatic, MAX_PINE_EXTENDED_BARS)
    val setting = overrides[PINE_CALCULATED_BARS_INPUT]?.let { raw ->
        val spec = settingsInputs.first { it.key == PINE_CALCULATED_BARS_INPUT }
        (spec.parse(raw) as? Double)?.toInt() ?: throw PineException("参数 ${spec.title} 的值无效", spec.line)
    } ?: calculatedBars
    return if (setting == 0) automatic else minOf(available, setting)
}

internal data class PineBarState(
    val realtime: Boolean = false,
    val new: Boolean = true,
    val confirmed: Boolean = true,
    val last: Boolean = false,
    val lastConfirmedHistory: Boolean = false,
)

internal val historicalPineBar = PineBarState()
private const val BAR_STATE_PAGE_SIZE = 256

private class PineBarStates(size: Int) {
    private class Page(val values: Array<PineBarState?> = arrayOfNulls(BAR_STATE_PAGE_SIZE), var shared: Boolean = false)
    private val pages = arrayOfNulls<Page>((size + BAR_STATE_PAGE_SIZE - 1) / BAR_STATE_PAGE_SIZE)

    operator fun get(index: Int): PineBarState =
        pages[index / BAR_STATE_PAGE_SIZE]?.values?.get(index % BAR_STATE_PAGE_SIZE) ?: historicalPineBar

    operator fun set(index: Int, state: PineBarState) {
        val slot = index / BAR_STATE_PAGE_SIZE
        val previous = pages[slot]
        val value = state.takeUnless { it == historicalPineBar }
        if (previous?.values?.get(index % BAR_STATE_PAGE_SIZE) == value) return
        val page = when {
            previous == null -> Page()
            previous.shared -> Page(previous.values.copyOf())
            else -> previous
        }
        page.values[index % BAR_STATE_PAGE_SIZE] = value
        pages[slot] = page
    }

    fun checkpoint(size: Int): PineBarStates = PineBarStates(size).also { copy ->
        for (index in pages.indices) copy.pages[index] = pages[index]?.also { it.shared = true }
    }
}

internal sealed interface PineIntrabarValue {
    data class Scalar(val value: Any?) : PineIntrabarValue
    data class ArrayValue(val identity: Any, val type: String, val values: List<Any?>,
        val slice: PineArraySlice?, val readOnly: Boolean) : PineIntrabarValue
    data class MapValue(val reference: PineMapRef, val values: Map<Any, Any?>) : PineIntrabarValue
    data class MatrixValue(val reference: PineMatrixRef, val rows: Int, val columns: Int, val values: List<Any?>) : PineIntrabarValue
    data class PointValue(val reference: PineRecordRef, val time: Double, val index: Double, val price: Double) : PineIntrabarValue
    data class RecordValue(val reference: PineRecordRef, val initialFields: Map<String, Any?>,
        val intrabarFields: List<PineTypeField>) : PineIntrabarValue
}
internal data class PineIntrabarState(
    val variables: Map<String, PineIntrabarValue> = emptyMap(),
    val fields: Map<PineRecordRef, Map<String, PineIntrabarValue>> = emptyMap(),
    val randomStates: Map<String, Long> = emptyMap(),
    val initialObjects: Map<Any, PineIntrabarValue> = emptyMap(),
) {
    companion object { val Empty = PineIntrabarState() }
}
internal data class PineTuple(val values: List<Any?>)

// Amortize tracing over new allocations. Near a hard limit, trace on the next
// bar with growth even when the normal batch has not filled yet.
internal const val HANDLE_BATCH = 512
internal const val ELEMENT_BATCH = 8_192

private fun isPineReference(value: Any?) = value is PineArray || value is PineRecordRef ||
    value is PineMapRef || value is PineMatrixRef || value is PineTuple

private fun remapArrays(value: Any?, arrays: Map<PineArray, PineArray>): Any? = when (value) {
    is PineArray -> arrays[value] ?: value
    is PineTuple -> PineTuple(value.values.map { remapArrays(it, arrays) })
    else -> value
}

private object PineBreak : RuntimeException()
private object PineContinue : RuntimeException()
private const val MAX_RUNTIME_SERIES = 512
private const val MAX_RUNTIME_SCOPES = 256
private const val MAX_LONG_SCRIPT_SERIES = 1_536
private const val MAX_LONG_SCRIPT_SCOPES = 768
private const val MAX_RUNTIME_CALL_SITES = 2048
private const val MAX_EXPANDED_RUNTIME_STATE = 8_192
private const val MAX_HISTORICAL_BAR_WORK = 25_000
private const val MAX_LONG_SCRIPT_BAR_WORK = 125_000
// Up to one ordinary array read/modify/write per counted iteration may draw on
// the reserve. Count actual iterations, never the (possibly changing) loop bound.
private const val BURST_PER_ITERATION = 32

/** Snapshot replay makes the changing last bar deterministic: no speculative object or variable survives a replay. */
internal fun runPine(
    script: PineScript, candles: List<Candle>, instrument: Instrument, timeframe: Timeframe,
    chartForeground: Int = 0xFF363A45.toInt(), chartBackground: Int = 0xFFFFFFFF.toInt(), lastBarConfirmed: Boolean = true,
    inputOverrides: Map<String, String> = emptyMap(),
    security: PineSecurityContext? = null,
    chartContext: PineChartContext = PineChartContext.wholeFeed(candles),
    checkCancelled: () -> Unit = {},
): PineResult {
    if (script.declaredTimeframe != null && script.declaredTimeframe != PineResolution.fromChart(timeframe) && candles.isNotEmpty()) {
        val session = PineRealtimeSession(script, instrument, timeframe, chartForeground, chartBackground, inputOverrides, checkCancelled)
        return checkNotNull(session.update(candles, realtime = !lastBarConfirmed && security?.replay != true,
            lastBarConfirmed, security, chart = chartContext))
    }
    var limit = script.initialHistoryLimit(timeframe, inputOverrides)
    if (!lastBarConfirmed && security?.replay != true && limit < script.historyLimit(timeframe)) limit++
    return PineRuntime(script, pineReplaySample(candles, limit), instrument, timeframe,
        chartForeground, chartBackground, lastBarConfirmed, inputOverrides, checkCancelled, security,
        chartContext = chartContext).run()
}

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
    private var security: PineSecurityContext? = null,
    private val frameResolution: PineResolution? = null,
    private val frameWindows: List<PineSecurityWindow>? = null,
    private val sessionRegular: Boolean = security?.regular == true,
    private var requestOrigin: PineRequestOrigin? = null,
    private val requestDepth: Int = 0,
    private val chartContext: PineChartContext = PineChartContext.wholeFeed(candles),
    private val budget: PineWorkBudget = requestOrigin?.budget ?: PineWorkBudget(),
    private val heikin: PineHeikinPrices? = null,
    private val priceChart: PinePriceChart? = null,
    // A construction argument only. Never keep the parent runtime alive after a fork.
    fork: PineRuntime? = null,
) {
    private val executionTime = security?.asOf ?: Clock.System.now().toEpochMilliseconds()
    private val logs: PineLogs = fork?.logs ?: PineLogs()
    private var regex: PineRegex? = null
    private object NoBranch
    private class Scope(val parent: Scope?, val key: String, val numbers: Set<String>, val historyVariables: Set<String>) {
        // Keep declaration order for reference tracing and rollback without a second name index.
        val variables = ArrayList<Series>()
        // Names never leave a lexical scope. Grow on demand to keep probes short
        // even in large indicators with many colliding names. Scope entry
        // checks below still let a local initializer read a shadowed outer variable.
        private var slots = arrayOfNulls<Series>(if (parent == null) 64 else 8)

        private fun local(name: String, hash: Int): Series? {
            val table = slots
            var index = hash and table.lastIndex
            while (true) {
                val candidate = table[index] ?: return null
                if (candidate.name == name) return candidate
                index = (index + 1) and table.lastIndex
            }
        }

        private fun index(series: Series) {
            var slot = series.name.hashCode() and slots.lastIndex
            while (slots[slot] != null && slots[slot]?.name != series.name) slot = (slot + 1) and slots.lastIndex
            series.slotIndex = slot
            slots[slot] = series
        }

        fun install(name: String, series: Series) {
            series.name = name
            variables.add(series)
            if (variables.size * 2 > slots.size) {
                slots = arrayOfNulls(slots.size * 2)
                variables.forEach(::index)
            } else index(series)
        }

        inline fun copyVariables(source: Scope, copy: (Series) -> Series) {
            if (source.variables.isEmpty()) return
            if (slots.size < source.slots.size) slots = arrayOfNulls(source.slots.size)
            variables.ensureCapacity(source.variables.size)
            // A fork has exactly the same declarations and collision chains as its parent.
            // A later resize will reindex the new branch independently.
            for (series in source.variables) {
                val variable = copy(series)
                variable.name = series.name
                variable.slotIndex = series.slotIndex
                slots[series.slotIndex] = variable
                variables.add(variable)
            }
        }

        inline fun declare(name: String, create: () -> Series): Series =
            local(name, name.hashCode()) ?: create().also { install(name, it) }

        val children = mutableMapOf<String, Scope>()
        val histories = mutableMapOf<Int, Series>()
        private var tuples: MutableMap<Int, TupleBinding>? = null
        inline fun tuple(statement: PineStmt.TupleDeclare, create: () -> TupleBinding): TupleBinding {
            val cache = tuples ?: mutableMapOf<Int, TupleBinding>().also { tuples = it }
            val binding = cache[statement.line]
            if (binding?.declaration === statement) return binding
            return create().also { cache[statement.line] = it }
        }
        val calls = mutableMapOf<Int, CallBinding>()
        private var callSlots: Array<CallBinding?>? = null

        inline fun binding(id: Int, create: () -> CallBinding): CallBinding {
            val cache = callSlots ?: arrayOfNulls<CallBinding>(if (parent == null) 128 else 16).also { callSlots = it }
            val index = id and cache.lastIndex
            val found = cache[index]
            if (found != null && found.plan.id == id) return found
            return calls.getOrPut(id, create).also { cache[index] = it }
        }
        var entry = 0
        var onceFired = false

        fun enter() { entry++ }
        fun define(series: Series) { series.scopeEntry = entry }
        fun variable(name: String): Series? {
            val hash = name.hashCode()
            var owner: Scope? = this
            while (owner != null) {
                val series = owner.local(name, hash)
                if (series != null && series.scopeEntry == owner.entry) return series
                owner = owner.parent
            }
            return null
        }
        fun currentNumberOnly(name: String) = parent != null && name in numbers && name !in historyVariables
    }

    private class TupleBinding(val declaration: PineStmt.TupleDeclare, val type: PineSecurityType.Tuple?, val variables: Array<Series?>)

    private enum class Builtin { INPUT, FUNCTION, TABLE, DRAWING, FOOTPRINT, COLLECTION, ARRAY, NEW_ARRAY, NEW_COLLECTION, VISUAL }

    private class CallPlan(
        val id: Int,
        val name: String,
        val arguments: PineArgumentLayout,
        val function: PineStmt.Function?,
        val functionScopeKey: String,
        val booleanResult: Boolean,
        val record: PineStmt.TypeDef?,
        val copyRecord: Boolean,
        val arrayType: String?,
        val readsArray: Boolean,
        val builtin: Builtin,
        val integerOffsetPosition: Int,
        val ta: PineTaCallOptions?,
        val randomSite: String?,
        val literalInput: Boolean,
    ) {
        // Resolve named, positional and omitted parameters once per lexical call.
        val parameterSlots = function?.let { fn ->
            IntArray(fn.parameters.size) { index -> arguments.indexOf(fn.parameters[index].name) }
        }

        val collectionAction = if (builtin == Builtin.COLLECTION) name.substringAfter('.') else null

        // These hot paths never need the date, logging, formatting or symbol handlers.
        val special = when (builtin) {
            Builtin.INPUT, Builtin.ARRAY, Builtin.NEW_ARRAY,
            Builtin.DRAWING, Builtin.COLLECTION, Builtin.NEW_COLLECTION -> false
            Builtin.FUNCTION -> name != "na" && name != "nz" && name != "fixnan" &&
                !name.startsWith("ta.") && !name.startsWith("math.")
            else -> true
        }
    }

    private data class CallBinding(val plan: CallPlan, var runtimeSite: Int = -1, var input: Any? = NoBranch) {
        // A copied binding must resolve its own child in the fork, never the parent's mutable scope.
        var functionScope: Scope? = null
        var parameters: Array<Series?>? = null
    }

    private class Series(size: Int, val carry: Boolean, val intrabar: Boolean = false, var isBoolean: Boolean = false,
        private val localOnly: Boolean = false, val numeric: Boolean = false, private val reservePage: () -> Unit) {
        private class Page(private var objects: Array<Any?>?, private var numbers: DoubleArray?,
            val stamps: IntArray?, var holdsReferences: Boolean = false) {
            constructor(numeric: Boolean, stamps: IntArray?) : this(
                if (numeric) null else arrayOfNulls(PAGE_SIZE),
                if (numeric) DoubleArray(PAGE_SIZE) { missingNumber } else null, stamps,
            )

            var shared = false

            val hasNumbers: Boolean get() = numbers != null
            fun containsArrays() = holdsReferences && objects?.any { it is PineArray || it is PineTuple } == true
            fun get(index: Int): Any? = numbers?.let { boxedNumber(it[index]) } ?: objects?.get(index)
            fun getNumber(index: Int, line: Int): Double {
                val data = numbers
                return if (data == null) numberValue(objects?.get(index), line) else data[index]
            }
            fun isMissing(index: Int) = numbers?.let { isMissingNumber(it[index]) } ?: (objects?.get(index) == null)

            private fun objectStorage(): Array<Any?> = objects ?: Array(PAGE_SIZE) { get(it) }.also {
                // A dynamically typed value can reach an otherwise numeric history via an unresolved call.
                objects = it
                numbers = null
            }

            fun set(index: Int, value: Any?) {
                if (numbers != null && (value == null || value is Double)) {
                    setNumber(index, value ?: missingNumber)
                } else {
                    objectStorage()[index] = value
                    if (isPineReference(value)) holdsReferences = true
                }
            }

            fun setNumber(index: Int, value: Double) {
                val data = numbers
                if (data != null) data[index] = value else objectStorage()[index] = boxedNumber(value)
            }

            fun fill(value: Any, from: Int, until: Int) {
                val data = numbers
                if (data != null && value is Double) data.fill(value, from, until)
                else {
                    objectStorage().fill(value, from, until)
                    if (isPineReference(value)) holdsReferences = true
                }
            }

            fun fillNumber(value: Double, from: Int, until: Int) {
                val data = numbers
                if (data != null) data.fill(value, from, until)
                else objectStorage().fill(boxedNumber(value), from, until)
            }

            fun fork(nextStamps: IntArray? = stamps?.copyOf()) =
                Page(objects?.copyOf(), numbers?.copyOf(), nextStamps, holdsReferences)
        }

        private val capacity = if (localOnly) 0 else minOf(size, MAX_PINE_HISTORY + 1)
        private val ring = size > capacity
        private val pages = arrayOfNulls<Page>(pageCount(capacity))
        private var localValue: Any? = null
        private var localNumber = missingNumber
        var name: String? = null
        var slotIndex = -1
        // True only when every populated page is read-only and contains no mutable handles.
        private var sharedScalars = false
        var scopeEntry = -1
        var last = -1
            private set

        private fun readablePosition(index: Int): Int = if (carry && last >= 0) minOf(index, last) else index
        private fun slot(position: Int): Int = if (ring) position % capacity else position

        fun get(index: Int): Any? {
            if (localOnly) return if (index == last) localValue ?: boxedNumber(localNumber) else null
            val position = readablePosition(index)
            if (position < 0 || position > last) return null
            val slot = slot(position)
            val page = pages[slot / PAGE_SIZE] ?: return null
            val offset = slot % PAGE_SIZE
            return if (page.stamps == null || page.stamps[offset] == position) page.get(offset) else null
        }

        fun getNumber(index: Int, line: Int): Double {
            if (localOnly) return if (index == last) localValue?.let { numberValue(it, line) } ?: localNumber else missingNumber
            val position = readablePosition(index)
            if (position < 0 || position > last) return missingNumber
            val slot = slot(position)
            val page = pages[slot / PAGE_SIZE] ?: return missingNumber
            val offset = slot % PAGE_SIZE
            return if (page.stamps == null || page.stamps[offset] == position) page.getNumber(offset, line) else missingNumber
        }

        private fun writable(pageIndex: Int): Page {
            val current = pages[pageIndex]
            if (current != null && !current.shared) return current
            val next = current?.fork() ?: run {
                reservePage()
                Page(numeric, if (ring) IntArray(PAGE_SIZE) { -1 } else null)
            }
            sharedScalars = false
            pages[pageIndex] = next
            return next
        }

        private fun store(index: Int, value: Any?) {
            val slot = slot(index)
            val page = writable(slot / PAGE_SIZE)
            val offset = slot % PAGE_SIZE
            page.set(offset, value)
            if (page.stamps != null) page.stamps[offset] = index
        }

        private fun storeNumber(index: Int, value: Double) {
            val slot = slot(index)
            val page = writable(slot / PAGE_SIZE)
            val offset = slot % PAGE_SIZE
            page.setNumber(offset, value)
            if (page.stamps != null) page.stamps[offset] = index
        }

        private inline fun fillPages(from: Int, until: Int, fill: (Page, Int, Int) -> Unit) {
            var index = from
            while (index < until) {
                val page = writable(index / PAGE_SIZE)
                val start = index % PAGE_SIZE
                val count = minOf(PAGE_SIZE - start, until - index)
                fill(page, start, start + count)
                index += count
            }
        }

        fun set(bar: Int, value: Any?, charge: (Int) -> Unit) {
            if (numeric && (value == null || value is Double)) {
                setNumber(bar, value ?: missingNumber, charge)
                return
            }
            if (localOnly) {
                localValue = value
                localNumber = missingNumber
                last = bar
                return
            }
            setBoxed(bar, value, charge)
        }

        private fun setBoxed(bar: Int, value: Any?, charge: (Int) -> Unit) {
            if (value is Boolean) isBoolean = true
            if (carry && last >= 0 && bar > last + 1) {
                val from = maxOf(last + 1, bar - MAX_PINE_HISTORY)
                val previous = get(last)
                if (previous != null) {
                    // Copying a carried value into contiguous slots is much cheaper than evaluating those bars.
                    charge(1 + (bar - from) / 16)
                    if (ring) for (index in from until bar) store(index, previous)
                    else fillPages(from, bar) { page, start, end -> page.fill(previous, start, end) }
                }
            }
            store(bar, value)
            last = bar
        }

        fun setNumber(bar: Int, value: Double, charge: (Int) -> Unit) {
            if (localOnly) {
                localNumber = value
                localValue = null
                last = bar
                return
            }
            if (carry && last >= 0 && bar > last + 1) {
                if (pages[slot(last) / PAGE_SIZE]?.hasNumbers != true) {
                    setBoxed(bar, boxedNumber(value), charge)
                    return
                }
                val previous = getNumber(last, 1)
                if (!isMissingNumber(previous)) {
                    val from = maxOf(last + 1, bar - MAX_PINE_HISTORY)
                    charge(1 + (bar - from) / 16)
                    if (ring) for (index in from until bar) storeNumber(index, previous)
                    else fillPages(from, bar) { page, start, end -> page.fillNumber(previous, start, end) }
                }
            }
            storeNumber(bar, value)
            last = bar
        }

        // Only the next execution and later can observe these slots. Keep the last
        // carried value even across a skipped conditional with no explicit lookback.
        fun trace(first: Int, visit: (Any?) -> Unit) {
            if (localOnly || last < 0) return
            for (index in pages.indices) {
                var page = pages[index] ?: continue
                if (!page.holdsReferences) continue
                var retained = false
                for (offset in 0 until PAGE_SIZE) {
                    val value = page.get(offset)
                    if (!isPineReference(value)) continue
                    val position = page.stamps?.get(offset) ?: (index * PAGE_SIZE + offset)
                    if (position >= first || carry && position == last) {
                        visit(value)
                        retained = true
                    } else {
                        if (page.shared) page = writable(index)
                        page.set(offset, null)
                    }
                }
                if (!page.shared) page.holdsReferences = retained
            }
        }

        fun checkpoint(size: Int, arrays: Map<PineArray, PineArray>, reservePage: () -> Unit): Series {
            val copy = Series(size, carry, intrabar, isBoolean, localOnly, numeric, reservePage)
            // Current-bar locals are initialized anew each time their block executes.
            if (localOnly) return copy
            copy.scopeEntry = scopeEntry
            copy.last = last
            val needsStamps = copy.ring && !ring
            if (sharedScalars && !needsStamps) {
                pages.copyInto(copy.pages)
                copy.sharedScalars = true
                return copy
            }
            var scalars = !needsStamps
            for (index in pages.indices) {
                val page = pages[index] ?: continue
                if (page.holdsReferences) scalars = false
                val remap = arrays.isNotEmpty() && page.containsArrays()
                if (!needsStamps && !remap) {
                    // Realtime ticks usually write to just the newest page of each series.
                    page.shared = true
                    copy.pages[index] = page
                    continue
                }
                val next = if (needsStamps) page.fork(IntArray(PAGE_SIZE) { offset ->
                    if (page.isMissing(offset)) -1 else index * PAGE_SIZE + offset
                }) else page.fork()
                if (remap) {
                    for (slot in 0 until PAGE_SIZE) {
                        val value = next.get(slot)
                        if (value is PineArray || value is PineTuple) next.set(slot, remapArrays(value, arrays))
                    }
                }
                copy.pages[index] = next
            }
            sharedScalars = scalars
            copy.sharedScalars = scalars
            return copy
        }

        companion object {
            private const val PAGE_SIZE = 128

            fun pageCount(size: Int) = (size + PAGE_SIZE - 1) / PAGE_SIZE
        }
    }

    private val factor = pinePriceFactor(instrument)
    private val marketContext by lazy(LazyThreadSafetyMode.NONE) {
        PineMarketContext(instrument, factor, security?.metadataFor(instrument.symbol))
    }
    private val scope = createScope(null, "root")
    private val volumeSeries = mutableMapOf<String, Series>()
    private val volumeTotals = mutableMapOf<String, Double>()
    private var latestVwapDay: LocalDate? = null
    private var latestVwapWeight = 0.0
    private var latestVwapMean = 0.0
    private val argumentFrames = mutableListOf<PineArgs>()
    private var argumentDepth = 0
    private var scopeCount = 0
    private var callSiteCount = 0
    private var intrabarCount = 0
    private val functions: PineFunctions = fork?.functions?.checkpoint() ?: PineFunctions(instrument.tickSize / factor,
        (instrument.priceDecimals - instrument.tickSize.toString().takeLastWhile { it == '0' }.length).coerceIn(0, 10))
    private val objects: PineObjects = fork?.objects?.checkpoint() ?: PineObjects(script.lineLimit, script.labelLimit, script.boxLimit, script.polylineLimit)
    private var arrays = PineArrays(objects, script.program, script.userTypes)
    private var records = PineRecords()
    private var textFormats: PineTextFormats? = null
    private var collections = PineCollections(objects)
    private val footprints by lazy {
        PineFootprints(security, instrument, timeframe) { frame, count ->
            includeIntrabars(instrument.symbol, PineResolution.fromChart(frame), sessionRegular, count)
        }
    }
    private val footprintSources by lazy { mutableSetOf<PineFootprintSource>() }
    private val fallbackSecurity = lazy(LazyThreadSafetyMode.NONE) { PineSecurityContext(emptyMap()) }
    private val localSecurity by fallbackSecurity
    private val parsedInputs: Map<Int, Any> = fork?.parsedInputs ?: buildMap<Int, Any> {
        for (spec in script.inputs) {
            val raw = inputOverrides[spec.key] ?: continue
            put(spec.callId, spec.parse(raw) ?: throw PineException("参数 ${spec.title} 的值无效", spec.line))
        }
    }
    private val tables: PineTables = fork?.tables?.checkpoint() ?: PineTables(script.overlay)
    private val securityObjects = mutableMapOf<PineSecurityObject, Any>()
    private val currentRequests = mutableMapOf<PineTargetSite, Any>()
    private var retainedHandles = 0
    private var retainedElements = 0
    private var tracedBar = -1
    private val visuals: PineVisuals = fork?.visuals?.checkpoint(candles) ?: PineVisuals(script.overlay, candles, factor)
    private val states: PineBarStates = fork?.states?.checkpoint(candles.size) ?: PineBarStates(candles.size)
    private var intrabarSeeds: Map<String, PineIntrabarValue> = emptyMap()
    private val appliedSeeds = mutableSetOf<String>()
    private val restoredArrays = mutableMapOf<Any, PineArray>()
    private val intrabarInitialObjects = mutableMapOf<Any, PineIntrabarValue>()
    private var intrabarRecordBoundary = 0
    private var hasIntrabarReferenceCollections = false
    private var bar = 0
    private var functionPriceBar = -1
    private var functionOpen = Double.NaN
    private var functionHigh = Double.NaN
    private var functionLow = Double.NaN
    private var functionClose = Double.NaN
    private var functionVolume = Double.NaN
    private var functionRange = Double.NaN
    private var barWork = 0
    private var barLimit = MAX_HISTORICAL_BAR_WORK
    // A cached lower bound on the current ceiling. It only grows within a bar:
    // intrabar rows and completed iterations accumulate, and the reserve is fixed until bar end.
    private var checkedCeiling = barLimit
    private var countedIterations = 0
    // One bounded startup allowance, refilled only by unused historical work.
    // Checkpoints copy the balance so rollback cannot accumulate credit.
    private var loopReserve = MAX_PINE_BAR_WORK
    private var intrabarCounts: PineIntrabarCounts? = null
    private var activeLine = 1
    private var seriesCount = 0
    private val expandedStateLimit = if (script.hasManyDeclarations)
        script.declarationCount.coerceAtMost(MAX_EXPANDED_RUNTIME_STATE) else 0
    private val baselineSeries = if (script.hasManyDeclarations) MAX_LONG_SCRIPT_SERIES else MAX_RUNTIME_SERIES
    private val seriesLimit = maxOf(baselineSeries, expandedStateLimit)
    private val scopeLimit = if (script.hasManyDeclarations)
        maxOf(MAX_LONG_SCRIPT_SCOPES, expandedStateLimit) else MAX_RUNTIME_SCOPES
    private val callSiteLimit = maxOf(MAX_RUNTIME_CALL_SITES, expandedStateLimit)
    // Call sites can hold sparse histories. Bound the pages they actually retain.
    private val historyPageLimit = baselineSeries * Series.pageCount(MAX_PINE_HISTORY + 1)
    private var historyPageCount = 0
    private val reserveHistoryPage: () -> Unit = {
        if (historyPageCount >= historyPageLimit) throw PineException("脚本历史序列存储超过限制", activeLine)
        historyPageCount++
    }

    // Non-persistent scalar declarations with no history reads are rebound each bar.
    // The compiler records even dynamic and shadowed reads. Qualified import names
    // are conservative because their lookbacks may be recorded under the root name.
    private fun currentScalar(scope: Scope, name: String, type: String?): Boolean {
        if (name in scope.historyVariables) return false
        if (scope.parent == null && ('.' in name || name in script.referenceLookbacks)) return false
        return name in scope.numbers || type == "float" || type == "int" || type == "bool" ||
            type == "string" || type == "color"
    }

    private fun newSeries(carry: Boolean = false, intrabar: Boolean = false, isBoolean: Boolean = false,
        localOnly: Boolean = false, numeric: Boolean = false): Series {
        if (++seriesCount > seriesLimit) throw PineException("运行时序列数量超过限制", activeLine)
        if (intrabar) intrabarCount++
        return Series(candles.size, carry, intrabar, isBoolean, localOnly, numeric, reserveHistoryPage)
    }

    private fun createScope(parent: Scope?, key: String): Scope =
        Scope(parent, key, script.numericVariables[key].orEmpty(), script.localHistoryVariables[key].orEmpty())
    private fun childScope(owner: Scope, key: String, lexicalParent: Scope = owner): Scope = owner.children.getOrPut(key) {
        if (scopeCount >= scopeLimit) throw PineException("函数和代码块实例数量超过限制", activeLine)
        scopeCount++
        createScope(lexicalParent, "${owner.key}/$key")
    }

    private val charge: (Int) -> Unit = ::chargeWork
    private fun chargeWork(cost: Int) {
        if (cost < 0 || cost > checkedCeiling - barWork) {
            val extra = minOf(loopReserve, countedIterations * BURST_PER_ITERATION)
            checkedCeiling = minOf(MAX_PINE_BAR_WORK, barLimit + extra)
            if (cost < 0 || cost > checkedCeiling - barWork)
                throw PineException("单根 K 线的脚本计算量超过限制（第 ${bar + 1} 根）", activeLine)
        }
        barWork += cost
        budget.charge(cost, activeLine, checkCancelled)
    }

    private fun includeIntrabars(symbol: String, resolution: PineResolution, regular: Boolean, rows: Int) {
        if (rows == 0 || (barLimit == MAX_PINE_BAR_WORK && security?.executionMetrics == null) ||
            resolution.nominalFrame.seconds >= timeframe.seconds) return
        val counts = intrabarCounts ?: PineIntrabarCounts().also { intrabarCounts = it }
        val added = counts.include(symbol, resolution, regular, rows)
        if (added == 0) return
        // Count the aligned rows once, before materialising any tuple columns. A larger
        // local allowance never refunds work or extends the script's deadline.
        barLimit = minOf(MAX_PINE_BAR_WORK, barLimit + added * WORK_PER_INTRABAR)
        security?.executionMetrics?.let { it.intrabarRows += added }
    }

    fun run(): PineResult {
        checkCancelled()
        for (index in candles.indices) {
            val last = index == candles.lastIndex
            val lastHistory = index == candles.lastIndex - if (lastBarConfirmed) 0 else 1
            step(index, if (!last && !lastHistory) historicalPineBar else PineBarState(
                realtime = last && !lastBarConfirmed, confirmed = !last || lastBarConfirmed,
                last = last, lastConfirmedHistory = lastHistory))
        }
        return result()
    }

    // Never collect while a loop, argument frame, request export or unconfirmed
    // execution can still hold references outside the committed scopes.
    private fun collectReferences(force: Boolean = false) {
        if (tracedBar == bar || !states[bar].confirmed) return
        val handles = arrays.count + records.count + collections.count
        val elements = arrays.elementCount + collections.elementCount
        if (handles == 0) return
        if (!force && handles - retainedHandles < HANDLE_BATCH && elements - retainedElements < ELEMENT_BATCH) {
            if (handles == retainedHandles && elements <= retainedElements) return
            if (!arrays.nearLimit && !records.nearLimit && !collections.nearLimit) return
        }
        checkCancelled()
        val live = mutableSetOf<Any>()
        val pending = ArrayDeque<Any>()
        var scanned = 0
        fun visit(value: Any?) {
            if (++scanned % 512 == 0) checkCancelled()
            when (value) {
                is PineTuple -> value.values.forEach(::visit)
                is PineSecurityObject -> visit(securityObjects[value])
                is PineArray, is PineRecordRef, is PineMapRef, is PineMatrixRef ->
                    if (live.add(value)) pending.addLast(value)
            }
        }
        fun roots(local: Scope) {
            checkCancelled()
            for (series in local.variables)
                series.trace(bar + 1 - (script.referenceLookbacks[series.name] ?: 0), ::visit)
            for ((id, series) in local.histories)
                series.trace(bar + 1 - (script.referenceLookbacks[id.toString()] ?: MAX_PINE_HISTORY), ::visit)
            local.children.values.forEach(::roots)
        }
        roots(scope)
        targetScopes.values.forEach(::roots)
        currentRequests.values.forEach(::visit)
        while (pending.isNotEmpty()) {
            when (val ref = pending.removeLast()) {
                is PineArray -> {
                    val parent = ref.sliceState?.parent
                    if (parent != null) visit(parent)
                    else if (carriesMutableReferences(ref)) ref.values.forEach(::visit)
                }
                is PineRecordRef -> if (ref.typeName != "chart.point") records.references(ref).forEach(::visit)
                is PineMapRef -> if (carriesMutableReferences(ref)) collections.references(ref).forEach(::visit)
                is PineMatrixRef -> if (carriesMutableReferences(ref)) collections.references(ref).forEach(::visit)
            }
        }
        // The import table interns handles for repeated higher-timeframe values.
        // Older snapshots must not pin every object ever returned by a request.
        securityObjects.values.retainAll(live)
        arrays.retain(live)
        records.retain(live)
        collections.retain(live)
        retainedHandles = arrays.count + records.count + collections.count
        retainedElements = arrays.elementCount + collections.elementCount
        tracedBar = bar
        security?.executionMetrics?.let {
            it.collections++
            it.reclaimedHandles += handles - retainedHandles
            it.reclaimedElements += elements - retainedElements
        }
    }

    // Values from this execution only. No I/O, no callbacks and no copying into checkpoints.
    private val alertCalls = mutableListOf<PineAlertCall>()

    fun step(index: Int, state: PineBarState, seeds: PineIntrabarState = PineIntrabarState.Empty) {
        alertCalls.clear()
        if (index > 0) collectReferences()
        security?.executionMetrics?.let { if (requestDepth == 0) it.chartBars++ else it.targetBars++ }
        bar = index
        heikin?.step(index, candles[index])
        functionPriceBar = -1
        states[index] = state
        barWork = 0
        countedIterations = 0
        intrabarCounts?.clear()
        // Indicators such as Volume Profile build their geometry on the last bar.
        barLimit = when {
            state.last -> MAX_PINE_BAR_WORK
            script.hasManyDeclarations -> MAX_LONG_SCRIPT_BAR_WORK
            else -> MAX_HISTORICAL_BAR_WORK
        }
        checkedCeiling = barLimit
        intrabarSeeds = seeds.variables
        appliedSeeds.clear()
        restoredArrays.clear()
        intrabarInitialObjects.clear()
        if (state.realtime && !state.confirmed) intrabarInitialObjects.putAll(seeds.initialObjects)
        intrabarRecordBoundary = records.nextRecordId
        hasIntrabarReferenceCollections = state.realtime && !state.confirmed && seeds.fields.isEmpty() &&
            records.hasIntrabarFieldValue(::carriesMutableReferences)
        try {
            restoreIntrabarObjects(seeds)
            if (seeds.fields.isNotEmpty()) records.restoreIntrabar(seeds.fields, ::restoreIntrabarValue)
            if (seeds.randomStates.isNotEmpty()) functions.restoreRandomStates(seeds.randomStates)
            block(script.program.statements, scope)
            // Intrabar data and last-bar drawing allowances are not transferable.
            if (!state.last) {
                val ordinary = if (script.hasManyDeclarations) MAX_LONG_SCRIPT_BAR_WORK else MAX_HISTORICAL_BAR_WORK
                val unused = (ordinary - barWork).coerceAtLeast(0)
                val borrowed = (barWork - barLimit).coerceAtLeast(0)
                loopReserve = (loopReserve + unused - borrowed).coerceIn(0, MAX_PINE_BAR_WORK)
            }
        } catch (error: PineException) {
            throw script.program.locate(error)
        }
    }

    fun result(): PineResult {
        checkCancelled()
        budget.checkTime(activeLine)
        val sources = if (script.usesFootprint) footprintSources.toSet() else emptySet()
        val warnings = security?.targetWarnings ?: if (fallbackSecurity.isInitialized()) localSecurity.targetWarnings else emptySet()
        val messages = logs.snapshot().let { original ->
            if (warnings.isEmpty() || candles.isEmpty()) original else original + warnings.map {
                PineLogEntry(PineLogLevel.WARNING, candles.last().timeMs, it, states[candles.lastIndex].realtime)
            }
        }
        val note = if (sources.isEmpty()) messages else messages + PineLogEntry(
            if (sources == setOf(PineFootprintSource.CLASSIFIED_TAPE)) PineLogLevel.INFO else PineLogLevel.WARNING,
            candles.last().timeMs, "Footprint 数据来源 · " + PineFootprintSource.entries.filter { it in sources }.joinToString("、") { it.label },
            states[candles.lastIndex].realtime,
        )
        return visuals.result(script.title, objects.snapshot()).copy(priceTables = tables.snapshot(true), paneTables = tables.snapshot(false), valueFormat = script.valueFormat, precision = script.precision,
            explicitPlotZorder = script.explicitPlotZorder, behindChart = script.behindChart, logs = note, priceScale = script.priceScale,
            footprintSources = sources, alertCalls = alertCalls.toList())
    }

    private val targetScopes = mutableMapOf<String, Scope>()

    /** A parked non-nested request never needs the old chart feeds or other request results. */
    fun parkTargetState(): Long {
        require(requestDepth > 0)
        collectReferences(force = true)
        security = null
        requestOrigin = requestOrigin?.copy(candles = emptyList(), intervals = null)
        return checkpointBytes()
    }

    /** Only detached chart runtimes may drop their feed and the old worker's cache. */
    internal fun detachSecurity(): Long {
        require(requestDepth == 0)
        security = null
        return checkpointBytes()
    }

    private fun checkpointBytes(): Long =
        4096L + candles.size * 80L + historyPageCount * 4608L +
            seriesCount * (192L + 8 * Series.pageCount(minOf(candles.size, MAX_PINE_HISTORY + 1))) +
            (scopeCount + callSiteCount) * 384L + arrays.checkpointBytes() + collections.checkpointBytes() +
            records.checkpointBytes() + functions.checkpointBytes(candles.size) + (heikin?.checkpointBytes() ?: 0L)

    internal fun evaluateSecurityExpression(expression: PineExpr, scopeKey: String, capture: PineSecurityCapturePlan?): Any? {
        fun find(key: String): Scope = if (key == scope.key) scope else requireNotNull(targetScopes[key])
        if (targetScopes.isEmpty() && scopeKey != scope.key) {
            if (capture == null) targetScopes[scopeKey] = createScope(scope, scopeKey)
            else for ((key, parent) in capture.parents) targetScopes[key] = createScope(find(parent), key)
        }
        for (target in targetScopes.values) target.enter()
        if (capture != null) for (binding in capture.values) {
            val owner = find(binding.owner)
            val value = eval(binding.expression, find(binding.scope))
            val series = owner.declare(binding.name) {
                newSeries(carry = binding.name in owner.historyVariables, isBoolean = binding.boolean,
                    numeric = binding.name in owner.numbers)
            }
            series.set(bar, value, charge)
            owner.define(series)
        }
        val local = find(scopeKey)
        return eval(expression, local)
    }

    /** Fork the last committed execution. Series share pages until a write; mutable Pine arrays are remapped. */
    fun checkpoint(nextCandles: List<Candle>, nextSecurity: PineSecurityContext? = security,
        nextFrameWindows: List<PineSecurityWindow>? = frameWindows, nextRequestOrigin: PineRequestOrigin? = requestOrigin,
        nextCheckCancelled: () -> Unit = checkCancelled): PineRuntime {
        require(nextCandles.size >= candles.size)
        collectReferences(force = true)
        nextSecurity?.executionMetrics?.let {
            it.checkpoints++
            it.copiedArrays += arrays.count
        }
        val copy = PineRuntime(script, nextCandles, instrument, timeframe, chartForeground, chartBackground,
            lastBarConfirmed, inputOverrides, nextCheckCancelled, nextSecurity, frameResolution, nextFrameWindows,
            if (requestDepth > 0) sessionRegular else nextSecurity?.regular ?: sessionRegular, nextRequestOrigin, requestDepth, chartContext,
            nextRequestOrigin?.budget ?: budget, heikin?.checkpoint(nextCandles.size), priceChart, fork = this)
        copy.textFormats = textFormats
        copy.regex = regex
        val (newArrays, references) = arrays.checkpoint(copy.objects, nextSecurity?.executionMetrics)
        copy.arrays = newArrays
        copy.currentRequests.putAll(currentRequests)
        copy.retainedHandles = retainedHandles
        copy.retainedElements = retainedElements
        copy.tracedBar = tracedBar
        securityObjects.forEach { (source, result) ->
            if (result is PineArray) references[result]?.let { copy.securityObjects[source] = it }
            else copy.securityObjects[source] = result
        }
        copy.records = records.checkpoint(references)
        copy.collections = collections.checkpoint(copy.objects, references)
        fun cloneScope(original: Scope, target: Scope) {
            target.entry = original.entry
            target.onceFired = original.onceFired
            target.copyVariables(original) { it.checkpoint(nextCandles.size, references, copy.reserveHistoryPage) }
            original.histories.forEach { (id, series) ->
                target.histories[id] = series.checkpoint(nextCandles.size, references, copy.reserveHistoryPage)
            }
            original.calls.forEach { (id, binding) -> target.calls[id] = binding.copy() }
            original.children.forEach { (key, child) ->
                // Function bodies belong to their calling scope for state but see global variables lexically.
                val parent = if (child.parent === original) target else copy.scope
                val next = copy.createScope(parent, child.key)
                target.children[key] = next
                cloneScope(child, next)
            }
        }
        cloneScope(scope, copy.scope)
        for ((key, original) in targetScopes) {
            val parent = if (original.parent === scope) copy.scope else copy.targetScopes.getValue(requireNotNull(original.parent).key)
            val target = copy.createScope(parent, key)
            copy.targetScopes[key] = target
            cloneScope(original, target)
        }
        volumeSeries.forEach { (name, series) ->
            copy.volumeSeries[name] = series.checkpoint(nextCandles.size, emptyMap(), copy.reserveHistoryPage)
        }
        copy.volumeTotals.putAll(volumeTotals)
        if (script.usesFootprint) copy.footprintSources.addAll(footprintSources)
        copy.latestVwapDay = latestVwapDay
        copy.latestVwapWeight = latestVwapWeight
        copy.latestVwapMean = latestVwapMean
        copy.scopeCount = scopeCount
        copy.callSiteCount = callSiteCount
        copy.intrabarCount = intrabarCount
        copy.seriesCount = seriesCount
        copy.historyPageCount = historyPageCount
        copy.bar = bar
        copy.barLimit = barLimit
        copy.checkedCeiling = barLimit
        copy.loopReserve = loopReserve
        return copy
    }

    private fun snapshotIntrabarReference(value: Any?, line: Int): PineIntrabarValue? = when (value) {
        is PineArray -> PineIntrabarValue.ArrayValue(value.identity, value.type, value.values.toList(),
            value.sliceState, value.readOnly)
        is PineMapRef -> collections.captureIntrabar(value, line)
        is PineMatrixRef -> collections.captureIntrabar(value, line)
        is PineRecordRef -> records.captureIntrabar(value, line)
        else -> null
    }

    private fun captureIntrabarValue(value: Any?, line: Int): PineIntrabarValue {
        val collectionType = when (value) {
            is PineArray -> "array<${value.type}>"
            is PineMapRef -> value.typeName
            is PineMatrixRef -> value.typeName
            else -> null
        }
        if (collectionType != null && (value is PineArray && value.readOnly ||
                !pineIntrabarCollectionType(collectionType, script.userTypes)))
            throw PineException("varip 集合 $collectionType 的元素不可盘中保留", line)
        return snapshotIntrabarReference(value, line) ?: when (value) {
            null, is Double, is Boolean, is String, is PineColor, is PineEnumValue,
            is PineFootprint, is PineVolumeRow -> PineIntrabarValue.Scalar(value)
            else -> throw PineException("varip 暂不支持这种对象类型", line)
        }
    }

    private fun intrabarIdentity(value: Any?): Any? = when (value) {
        is PineArray -> value.identity
        is PineRecordRef, is PineMapRef, is PineMatrixRef -> value
        is PineIntrabarValue.ArrayValue -> value.identity
        is PineIntrabarValue.MapValue -> value.reference
        is PineIntrabarValue.MatrixValue -> value.reference
        is PineIntrabarValue.PointValue -> value.reference
        is PineIntrabarValue.RecordValue -> value.reference
        else -> null
    }

    private fun carriesMutableReferences(value: Any?): Boolean {
        val element = when (value) {
            is PineArray -> value.type
            is PineMapRef -> value.valueType
            is PineMatrixRef -> value.elementType
            is PineIntrabarValue.ArrayValue -> value.type
            is PineIntrabarValue.MapValue -> value.reference.valueType
            is PineIntrabarValue.MatrixValue -> value.reference.elementType
            else -> return false
        }
        return element == "chart.point" || element in script.userTypes
    }

    private fun usesIntrabarBacking(value: Any?): Boolean =
        value is PineRecordRef || (value as? PineArray)?.sliceState != null || carriesMutableReferences(value)

    private fun needsIntrabarSeeds(): Boolean = states[bar].realtime && !states[bar].confirmed

    private fun intrabarChildren(snapshot: PineIntrabarValue): Collection<Any?> = when (snapshot) {
        is PineIntrabarValue.RecordValue -> snapshot.initialFields.values
        is PineIntrabarValue.ArrayValue -> {
            val values = if (carriesMutableReferences(snapshot)) snapshot.values else emptyList()
            snapshot.slice?.let { values + it.parent } ?: values
        }
        is PineIntrabarValue.MapValue -> if (carriesMutableReferences(snapshot)) snapshot.values.values else emptyList()
        is PineIntrabarValue.MatrixValue -> if (carriesMutableReferences(snapshot)) snapshot.values else emptyList()
        else -> emptyList()
    }

    private fun rememberIntrabarBacking(value: Any?, line: Int) {
        if (!needsIntrabarSeeds() || !usesIntrabarBacking(value)) return
        if (carriesMutableReferences(value)) hasIntrabarReferenceCollections = true
        val pending = ArrayDeque<Any?>()
        pending.add(value)
        while (pending.isNotEmpty()) {
            val item = pending.removeFirst()
            // A committed record's ordinary fields already exist in the rollback snapshot.
            if (item is PineRecordRef && item.typeName != "chart.point" && item.id < intrabarRecordBoundary) continue
            val identity = intrabarIdentity(item) ?: continue
            if (identity in intrabarInitialObjects) continue
            val snapshot = snapshotIntrabarReference(item, line) ?: continue
            intrabarInitialObjects[identity] = snapshot
            val children = intrabarChildren(snapshot)
            chargeWork(1 + children.size)
            pending.addAll(children)
        }
    }

    private fun hasRetainedBacking(slice: PineArraySlice?, persisted: Set<Any>): Boolean {
        var parent = slice?.parent
        while (parent != null) {
            if (parent.identity in persisted) return true
            parent = parent.sliceState?.parent
        }
        return false
    }

    private fun closeIntrabarReferences(variables: Collection<PineIntrabarValue>,
        fields: MutableMap<PineRecordRef, Map<String, PineIntrabarValue>>): Map<Any, PineIntrabarValue> {
        val pending = ArrayDeque<Any?>()
        pending.addAll(variables)
        for (values in fields.values) pending.addAll(values.values)
        val retained = mutableMapOf<Any, PineIntrabarValue>()
        val initial = mutableMapOf<Any, PineIntrabarValue>()
        while (pending.isNotEmpty()) {
            val value = pending.removeFirst()
            val key = intrabarIdentity(value) ?: continue
            val snapshot = if (value is PineIntrabarValue) {
                if (retained.put(key, value) != null) continue
                intrabarInitialObjects[key]?.let { initial[key] = it }
                value
            } else {
                if (key in initial || key in retained) continue
                if (value is PineRecordRef && value.typeName != "chart.point" && value.id < intrabarRecordBoundary) continue
                val saved = intrabarInitialObjects[key] ?: snapshotIntrabarReference(value, activeLine) ?: continue
                initial[key] = saved
                saved
            }
            if (snapshot is PineIntrabarValue.RecordValue && snapshot.intrabarFields.isNotEmpty() &&
                snapshot.reference !in fields) {
                val values = records.recordIntrabarValues(snapshot.reference, ::captureIntrabarValue)
                fields[snapshot.reference] = values
                pending.addAll(values.values)
            }
            val children = intrabarChildren(snapshot)
            chargeWork(1 + children.size)
            pending.addAll(children)
        }
        val independentSlices = retained.values.filterIsInstance<PineIntrabarValue.ArrayValue>()
            .mapNotNull { value -> value.slice?.takeUnless { hasRetainedBacking(it, retained.keys) }?.let { it to value } }
        for (group in independentSlices.groupBy { (slice, _) -> slice.parent.backingIdentity }.values) {
            if (group.size < 2) continue
            val changed = group.firstOrNull { (slice, snapshot) ->
                val start = initial[snapshot.identity] as? PineIntrabarValue.ArrayValue
                start != null && (start.slice?.length != slice.length || start.values.size != snapshot.values.size)
            }
            if (changed != null)
                throw PineException("同一源数组的多个 varip 切片暂不支持独立修改长度，请保留源数组引用", changed.first.line)
        }
        return initial
    }

    private fun restoreIntrabarValue(value: PineIntrabarValue, line: Int): Any? = when (value) {
        is PineIntrabarValue.Scalar -> value.value
        is PineIntrabarValue.ArrayValue -> restoredArrays[value.identity]
            ?: throw PineException("无法恢复 varip 数组引用", line)
        is PineIntrabarValue.MapValue -> value.reference
        is PineIntrabarValue.MatrixValue -> value.reference
        is PineIntrabarValue.PointValue -> value.reference
        is PineIntrabarValue.RecordValue -> value.reference
    }

    private fun restoreIntrabarObjects(seeds: PineIntrabarState) {
        if (seeds.variables.isEmpty() && seeds.fields.isEmpty()) return
        // Seed objects before executing the first statement. A regular alias can
        // access an intrabar collection before the varip binding is reached.
        val persisted = mutableMapOf<Any, PineIntrabarValue>()
        fun include(values: Collection<PineIntrabarValue>) {
            for (value in values) {
                val identity = intrabarIdentity(value) ?: continue
                if (value is PineIntrabarValue.ArrayValue && needsIntrabarSeeds() &&
                    value.slice != null && identity !in intrabarInitialObjects) {
                    arrays.findByIdentity(identity)?.let { existing ->
                        snapshotIntrabarReference(existing, value.slice.line)?.let { intrabarInitialObjects[identity] = it }
                    }
                }
                persisted[identity] = value
            }
        }
        include(seeds.variables.values)
        for (fields in seeds.fields.values) include(fields.values)
        val backing = seeds.initialObjects + persisted
        val sliceLengths = mutableMapOf<Any, Int>()
        for (value in persisted.values) {
            if (value !is PineIntrabarValue.ArrayValue) continue
            val slice = value.slice ?: continue
            sliceLengths[value.identity] = slice.length
            if (!hasRetainedBacking(slice, persisted.keys)) continue
            // The retained ancestor supplies the elements. Preserve the intermediate
            // windows that were resized by edits through this retained descendant.
            var parent = slice.parent
            while (parent.identity !in persisted) {
                val window = parent.sliceState ?: break
                sliceLengths[parent.identity] = window.length
                parent = window.parent
            }
        }

        fun restoreArray(value: PineIntrabarValue.ArrayValue): PineArray = restoredArrays.getOrPut(value.identity) {
            val parent = value.slice?.parent?.let { source ->
                val saved = backing[source.identity] as? PineIntrabarValue.ArrayValue
                saved?.let(::restoreArray) ?: arrays.findByIdentity(source.identity)
                    ?: throw PineException("无法恢复 varip 数组切片的源数组", 1)
            }
            val initialLength = (seeds.initialObjects[value.identity] as? PineIntrabarValue.ArrayValue)?.slice?.length
            val restoreValues = value.identity in persisted && !hasRetainedBacking(value.slice, persisted.keys)
            arrays.restoreIntrabar(value, parent, initialLength, restoreValues, 1).also { restored ->
                sliceLengths[value.identity]?.let(restored::restoreSliceLength)
                if (value.identity in persisted && carriesMutableReferences(restored)) hasIntrabarReferenceCollections = true
            }
        }

        for ((identity, value) in backing) when (value) {
            is PineIntrabarValue.ArrayValue -> restoreArray(value)
            is PineIntrabarValue.MapValue -> {
                if (identity in persisted || !collections.hasReference(identity)) collections.restoreIntrabar(value, 1)
                if (identity in persisted && carriesMutableReferences(value.reference)) hasIntrabarReferenceCollections = true
            }
            is PineIntrabarValue.MatrixValue -> {
                if (identity in persisted || !collections.hasReference(identity)) collections.restoreIntrabar(value, 1)
                if (identity in persisted && carriesMutableReferences(value.reference)) hasIntrabarReferenceCollections = true
            }
            is PineIntrabarValue.PointValue -> if (identity in persisted || !records.hasReference(value.reference))
                records.restoreIntrabar(value, 1)
            else -> Unit
        }
        for (value in backing.values) {
            if (value !is PineIntrabarValue.RecordValue) continue
            records.restoreIntrabar(value, 1) { field ->
                when (field) {
                    is PineArray -> restoredArrays[field.identity] ?: arrays.findByIdentity(field.identity)
                    is PineTableRef -> field.takeIf(tables::hasReference)
                    // Stable handles can link to a record materialized later in this pass.
                    else -> field
                }
            }
        }
    }

    fun intrabarValues(previous: PineIntrabarState): PineIntrabarState {
        val variables = if (intrabarCount == 0 && previous.variables.isEmpty()) emptyMap() else buildMap {
            fun collect(local: Scope) {
                for (series in local.variables) {
                    if (!series.intrabar || series.last < 0) continue
                    val key = "${local.key}:${series.name}"
                    if (series.last == bar || key !in previous.variables)
                        put(key, captureIntrabarValue(series.get(bar), activeLine))
                }
                local.children.values.forEach(::collect)
            }
            collect(scope)
            targetScopes.values.forEach(::collect)
            // The skipped scope has no write this tick, but mutations through an
            // alias remain visible in any reference restored at the start.
            for ((key, saved) in previous.variables) {
                if (key !in this) put(key, captureIntrabarValue(restoreIntrabarValue(saved, activeLine), activeLine))
            }
        }
        val fields = records.intrabarValues(::captureIntrabarValue, if (needsIntrabarSeeds()) intrabarRecordBoundary else records.nextRecordId)
        val initial = if (needsIntrabarSeeds()) closeIntrabarReferences(variables.values, fields) else emptyMap()
        return PineIntrabarState(variables, fields, functions.randomSnapshot(), initial)
    }

    private fun block(statements: List<PineStmt>, scope: Scope): Any? {
        scope.enter()
        return executeBlock(statements, scope)
    }

    private fun executeBlock(statements: List<PineStmt>, scope: Scope): Any? {
        var result: Any? = NoBranch
        for (index in statements.indices) {
            val statement = statements[index]
            val returnsValue = index == statements.lastIndex
            activeLine = statement.line
            chargeWork(1)
            result = when (statement) {
                is PineStmt.Declare -> {
                    val initializer = statement.initializer
                    val temporaryArray = initializer is PineExpr.Call && initializer.id in script.temporaryArrayCalls
                    val series = scope.declare(statement.name) {
                        newSeries(statement.persistent || statement.name in scope.historyVariables, statement.intrabar,
                            statement.declaredType == "bool", localOnly = temporaryArray ||
                                !statement.persistent && !statement.intrabar &&
                                currentScalar(scope, statement.name, statement.declaredType),
                            numeric = statement.name in scope.numbers)
                    }
                    if (statement.intrabar && intrabarSeeds.isNotEmpty()) {
                        val seedKey = "${scope.key}:${statement.name}"
                        val seed = intrabarSeeds[seedKey]
                        if (seed != null && appliedSeeds.add(seedKey)) {
                            series.set(bar, restoreIntrabarValue(seed, statement.line), charge)
                        }
                    }
                    // Locals become visible only after their declaration in this execution of the block.
                    if (!statement.persistent || series.last == -1) {
                        if (series.numeric && statement.numericInitializer == true && !(statement.persistent && initializer is PineExpr.LoopValue)) {
                            series.setNumber(bar, evalNumber(initializer, scope), charge)
                        } else {
                            val value = if (statement.persistent && initializer is PineExpr.LoopValue)
                                evaluateLoop(initializer.loop, scope, oneIteration = true) else eval(initializer, scope, temporaryArray = temporaryArray)
                            if (series.intrabar) rememberIntrabarBacking(value, statement.line)
                            val initial = if (value === NoBranch) null else value
                            series.set(bar, legacyBoolean(series.isBoolean, initial, statement.line), charge)
                        }
                    }
                    if (statement.intrabar && !series.numeric && !hasIntrabarReferenceCollections && needsIntrabarSeeds()) {
                        // A fresh realtime session starts without seeds for historical varip bindings.
                        hasIntrabarReferenceCollections = carriesMutableReferences(series.get(bar))
                    }
                    scope.define(series)
                    if (returnsValue) series.get(bar) else NoBranch
                }
                is PineStmt.Assign -> {
                    val series = scope.variable(statement.name) ?: throw PineException("未声明变量 ${statement.name}", statement.line)
                    if (series.numeric && statement.numericOperand == true) {
                        val value = evalNumber(statement.value, scope)
                        val next = if (statement.operator == ":=") value else
                            numericArithmetic(series.getNumber(bar, statement.line), statement.operation, value, statement.line)
                        series.setNumber(bar, next, charge)
                        if (returnsValue) boxedNumber(next) else NoBranch
                    } else {
                        val value = eval(statement.value, scope)
                        val next = if (statement.operator == ":=") legacyBoolean(series.isBoolean, value, statement.line) else pineBinary(series.get(bar), statement.operation, value, statement.line, charge)
                        if (series.intrabar) rememberIntrabarBacking(next, statement.line)
                        series.set(bar, next, charge)
                        next
                    }
                }
                is PineStmt.FieldAssign -> {
                    val parts = statement.parts
                    var reference = scope.variable(parts.first())?.get(bar)
                        ?: throw PineException("未声明对象 ${parts.first()}", statement.line)
                    for (index in 1 until parts.lastIndex) {
                        val field = parts[index]
                        reference = records.get(reference, field, statement.line)
                            ?: throw PineException("对象字段 $field 为 na", statement.line)
                    }
                    val ref = reference as? PineRecordRef ?: throw PineException("需要自定义对象", statement.line)
                    val field = (script.userTypes[ref.typeName]?.fields ?: pineChartPointFields.takeIf { ref.typeName == "chart.point" })
                        ?.firstOrNull { it.name == parts.last() }
                        ?: throw PineException("类型 ${ref.typeName} 没有字段 ${parts.last()}", statement.line)
                    val value = eval(statement.value, scope)
                    val next = if (statement.operator == ":=") value else pineBinary(records.get(ref, field.name, statement.line),
                        statement.operator.removeSuffix("="), value, statement.line, charge)
                    validateParameter(field.name, field.type, next, statement.line)
                    if (field.intrabar) rememberIntrabarBacking(next, statement.line)
                    records.set(ref, field.name, next, statement.line)
                    next
                }
                is PineStmt.Evaluate -> eval(statement.expression, scope)
                is PineStmt.TupleDeclare -> {
                    val value = eval(statement.initializer, scope)
                    val binding = scope.tuple(statement) {
                        TupleBinding(statement, script.tupleTypes["${scope.key}:${statement.line}"], arrayOfNulls(statement.names.size))
                    }
                    val tuple = (if (value == null || value === NoBranch) binding.type.pineMissingValue() else value) as? PineTuple
                        ?: throw PineException("元组声明需要多个返回值", statement.line)
                    if (tuple.values.size != statement.names.size) throw PineException("元组变量数量与返回值数量不一致", statement.line)
                    statement.names.forEachIndexed { index, name ->
                        if (name != "_") {
                            val variable = binding.variables[index] ?: scope.declare(name) {
                                newSeries(carry = name in scope.historyVariables,
                                    isBoolean = binding.type?.items?.getOrNull(index) == PineSecurityType.BooleanValue,
                                    localOnly = currentScalar(scope, name, null), numeric = name in scope.numbers)
                            }.also { binding.variables[index] = it }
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
                is PineStmt.Once -> {
                    once(statement, scope)
                    NoBranch
                }
                is PineStmt.For -> loop(statement, scope)
                is PineStmt.ForEach -> loop(statement, scope)
                is PineStmt.While -> loop(statement, scope)
                is PineStmt.Break -> throw PineBreak
                is PineStmt.Continue -> throw PineContinue
            }
        }
        return result
    }

    private fun legacyBoolean(boolean: Boolean, value: Any?, line: Int): Any? =
        if (boolean && value is Double && script.program.legacyAt(line))
            if (value.isNaN()) null else value != 0.0
        else value

    private fun condition(value: Any?, line: Int): Boolean {
        if (value is Boolean) return value
        if (!script.program.legacyAt(line)) throw PineException("需要 bool 条件", line)
        return pineTruth(value, line)
    }

    private fun conditional(statement: PineStmt.If, parent: Scope): Any? {
        val yes = condition(eval(statement.condition, parent), statement.line)
        val branch = if (yes) statement.thenBranch else statement.elseBranch
        return if (branch.isEmpty()) NoBranch else
            block(branch, childScope(parent, if (yes) statement.thenKey else statement.elseKey))
    }

    private fun once(statement: PineStmt.Once, parent: Scope) {
        if (parent.children[statement.scopeKey]?.onceFired == true) return
        val eligible = statement.condition?.let { condition(eval(it, parent), statement.line) } ?: true
        if (!eligible) return
        val local = childScope(parent, statement.scopeKey)
        // An unconfirmed candidate is forked from the last closed runtime on the next tick.
        local.onceFired = true
        block(statement.body, local)
    }

    private fun conditional(statement: PineStmt.Switch, parent: Scope): Any? {
        val subject = statement.subject?.let { eval(it, parent) }
        for ((index, case) in statement.cases.withIndex()) {
            activeLine = case.line
            chargeWork(1)
            val matches = if (case.condition == null) true else {
                val value = eval(case.condition, parent)
                if (statement.subject == null) condition(value, case.line)
                else pineBinary(subject, "==", value, case.line, charge) == true
            }
            if (matches) return block(case.body, childScope(parent, statement.scopeKeys[index]))
        }
        return NoBranch
    }

    private class ArrayLoopBound(val arrayName: PineExpr.Name, val offset: Double, val line: Int)

    /** The first evaluation has already bound the call, including any user method that shadows size(). */
    private fun arrayLoopBound(expr: PineExpr, scope: Scope): ArrayLoopBound? {
        val binary = expr as? PineExpr.Binary
        val call = (binary?.left ?: expr) as? PineExpr.Call ?: return null
        val plan = scope.calls[call.id]?.plan ?: return null
        if (plan.name != "array.size" || plan.function != null) return null
        val name = call.arguments.singleOrNull()?.value as? PineExpr.Name ?: return null
        if (name.parts != null) return null
        val offset = if (binary == null) 0.0 else {
            val literal = (binary.right as? PineExpr.Literal)?.value as? Double ?: return null
            when (binary.operator) {
                "+" -> literal
                "-" -> -literal
                else -> return null
            }
        }
        return ArrayLoopBound(name, offset, call.line)
    }

    /**
     * A numeric array search whose only effect is setting a flag to a constant.
     * The first iteration binds the actual built-in. Leave the last iteration to the interpreter
     * for the final counter, branch result (including NoBranch) and v6 end check.
     */
    private fun scanFlag(statement: PineStmt.For, scope: Scope, first: Int, last: Int): Boolean {
        val branch = statement.body.singleOrNull() as? PineStmt.If ?: return false
        if (branch.elseBranch.isNotEmpty()) return false
        val assign = branch.thenBranch.singleOrNull() as? PineStmt.Assign ?: return false
        if (assign.operator != ":=" || (assign.value as? PineExpr.Literal)?.value !is Boolean ||
            assign.name == statement.variable || scope.variable(assign.name)?.get(bar) !is Boolean) return false
        fun fixedName(expr: PineExpr): Boolean = expr is PineExpr.Name && expr.parts == null &&
            !expr.isMarket && expr.path != statement.variable && expr.path != assign.name
        // Re-evaluating a dynamic bound could be observable even when the array never changes.
        val end = statement.to
        if (!(fixedName(end) || end is PineExpr.Literal ||
                end is PineExpr.Binary && end.operator == "-" && fixedName(end.left) &&
                (end.right as? PineExpr.Literal)?.value is Double)) return false
        val test = branch.condition as? PineExpr.Binary ?: return false
        if (test.operator != ">" && test.operator != "<") return false
        val get = test.left as? PineExpr.Call ?: return false
        val plan = scope.calls[get.id]?.plan ?: return false
        if (plan.name != "array.get" || plan.function != null || get.arguments.size != 2 ||
            get.arguments.any { it.name != null }) return false
        val id = get.arguments[0].value as? PineExpr.Name ?: return false
        val index = get.arguments[1].value as? PineExpr.Name ?: return false
        val limit = test.right as? PineExpr.Name ?: return false
        if (index.path != statement.variable || index.isMarket || !fixedName(id) || !fixedName(limit)) return false
        val array = scope.variable(id.path)?.get(bar) as? PineArray ?: return false
        if ((array.type != "float" && array.type != "int") || array.sliceState != null || last >= array.values.size) return false
        val threshold = scope.variable(limit.path)?.get(bar) as? Double ?: return false
        activeLine = test.line
        for (i in first until last) {
            chargeWork(1)
            countedIterations++
            val value = pineNumber(array.values[i], test.line)
            if (numericComparison(value, test.operator, threshold, test.line)) {
                block(branch.thenBranch, childScope(scope, branch.thenKey))
                break
            }
        }
        return true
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
        val scope = childScope(parent, statement.scopeKey)
        val variable = scope.declare(statement.variable) {
            val keepHistory = statement.variable in scope.historyVariables
            newSeries(carry = keepHistory, localOnly = !keepHistory, numeric = true)
        }
        val arrayBound = arrayLoopBound(statement.to, parent)
        var index = from
        var result: Any? = NoBranch
        val ascending = to >= from
        while (if (ascending) index <= to else index >= to) {
            activeLine = statement.line
            chargeWork(1)
            countedIterations++
            variable.setNumber(bar, index, charge)
            scope.enter()
            scope.define(variable)
            try { result = executeBlock(statement.body, scope) }
            catch (_: PineBreak) { break }
            catch (_: PineContinue) { /* evaluate the next loop boundary */ }
            if (oneIteration) break
            if (index == from && from >= 0 && step == 1.0 && to - from >= 3 && to <= Int.MAX_VALUE &&
                scanFlag(statement, scope, from.toInt() + 1, to.toInt())) {
                index = to
            } else index += if (ascending) step else -step
            // v5 captured the inclusive end once, even if the body resized its source array.
            if (script.program.legacyAt(statement.line)) continue
            to = if (arrayBound == null) pineNumber(eval(statement.to, parent), statement.line) else {
                // Read the variable again because the body can resize or replace the array.
                activeLine = arrayBound.line
                chargeWork(1)
                val array = arrays.requireArray(name(arrayBound.arrayName, parent, bar), arrayBound.line)
                array.values.size + arrayBound.offset
            }
            if (to.isNaN()) break
            if (!to.isFinite() || to % 1.0 != 0.0 || abs(to) > 1e12) throw PineException("for 终点必须是有效整数", statement.line)
        }
        return result
    }

    private fun loop(statement: PineStmt.ForEach, parent: Scope, oneIteration: Boolean = false): Any? {
        val collection = eval(statement.collection, parent, temporaryArray = true)
        val array = collection as? PineArray
        val matrix = collection as? PineMatrixRef
        val map = collection as? PineMapRef
        if (array == null && matrix == null && map == null)
            throw PineException("for … in 需要有效的数组、矩阵或映射", statement.line)
        val keys = map?.let { collections.loopKeys(it, statement.line, charge) }
        val scope = childScope(parent, statement.scopeKey)
        val variable = scope.declare(statement.variable) { newSeries(carry = statement.variable in scope.historyVariables) }
        val indexVariable = statement.indexVariable?.takeIf { it != "_" }?.let {
            scope.declare(it) { newSeries(carry = it in scope.historyVariables) }
        }
        var index = 0
        var result: Any? = NoBranch
        // Arrays and matrices can change size inside the loop.
        while (index < (array?.values?.size ?: matrix?.let { collections.loopRows(it, statement.line) } ?: keys!!.size)) {
            activeLine = statement.line
            chargeWork(1)
            countedIterations++
            val key = keys?.get(index)
            val element = when {
                array != null -> array.values[index]
                matrix != null -> collections.loopRow(matrix, index, statement.line, arrays, charge)
                else -> collections.loopValue(checkNotNull(map), checkNotNull(key), statement.line)
            }
            variable.set(bar, element, charge)
            indexVariable?.set(bar, key ?: index.toDouble(), charge)
            scope.enter()
            scope.define(variable)
            if (indexVariable != null) scope.define(indexVariable)
            try { result = executeBlock(statement.body, scope) }
            catch (_: PineBreak) { break }
            catch (_: PineContinue) { /* continue with the current array's next element */ }
            if (oneIteration) break
            index++
        }
        return result
    }

    private fun loop(statement: PineStmt.While, parent: Scope, oneIteration: Boolean = false): Any? {
        val scope = childScope(parent, statement.scopeKey)
        var result: Any? = NoBranch
        while (condition(eval(statement.condition, parent), statement.line)) {
            chargeWork(1)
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

    // Obtain the source line after dispatch. A polymorphic line getter in the
    // innermost evaluator otherwise runs for every node in every bar.
    private inline fun charged(line: Int, evaluate: () -> Any?): Any? {
        activeLine = line
        chargeWork(1)
        return evaluate()
    }

    private fun eval(expr: PineExpr, scope: Scope, temporaryArray: Boolean = false): Any? {
        return when (expr) {
            is PineExpr.Name -> charged(expr.line) { name(expr, scope, bar) }
            is PineExpr.Call -> charged(expr.line) { call(expr, scope, temporaryArray) }
            is PineExpr.Literal -> charged(expr.line) { expr.value }
            is PineExpr.Binary -> charged(expr.line) { binary(expr, scope) }
            else -> evalOther(expr, scope)
        }
    }

    private fun evalOther(expr: PineExpr, scope: Scope): Any? {
        return when (expr) {
            is PineExpr.ColorLiteral -> charged(expr.line) { expr.color }
            is PineExpr.Field -> charged(expr.line) { records.get(eval(expr.receiver, scope), expr.name, expr.line) }
            is PineExpr.Unary -> charged(expr.line) {
                val value = eval(expr.value, scope)
                when (expr.operator) {
                    "not" -> !condition(value, expr.line)
                    "-" -> -pineNumber(value, expr.line)
                    "+" -> pineNumber(value, expr.line)
                    else -> throw PineException("不支持的运算符 ${expr.operator}", expr.line)
                }
            }
            is PineExpr.Choose -> charged(expr.line) { if (condition(eval(expr.condition, scope), expr.line)) eval(expr.yes, scope) else eval(expr.no, scope) }
            is PineExpr.Tuple -> charged(expr.line) { PineTuple(expr.values.map { eval(it, scope) }) }
            is PineExpr.LoopValue -> charged(expr.line) { evaluateLoop(expr.loop, scope).let { if (it === NoBranch) null else it } }
            is PineExpr.IfValue -> charged(expr.line) {
                val result = conditional(expr.conditional, scope)
                if (result !== NoBranch) result else if (!script.program.legacyAt(expr.line) && "${scope.key}:${expr.line}" in script.booleanConditionalSites) false else null
            }
            is PineExpr.SwitchValue -> charged(expr.line) {
                val result = conditional(expr.conditional, scope)
                if (result !== NoBranch) result else if (!script.program.legacyAt(expr.line) && "${scope.key}:${expr.line}" in script.booleanConditionalSites) false else null
            }
            is PineExpr.History -> charged(expr.line) { history(expr, scope) }
            else -> error("Unexpected hot Pine expression")
        }
    }

    private fun binary(expr: PineExpr.Binary, scope: Scope): Any? {
        if (expr.numericOperands == true) {
            // Compare local numeric operands in a single instruction. Read through the scope
            // on each visit: loop counters and shadowed locals are not stable between iterations.
            val a = expr.left
            val b = expr.right
            if (expr.arithmetic) return expr.arithmeticResult(evalNumber(a, scope), evalNumber(b, scope))
            val direct = a is PineExpr.Name && a.parts == null && !a.isMarket &&
                (b is PineExpr.Name && b.parts == null && !b.isMarket || b is PineExpr.Literal && b.value is Double)
            val left = if (direct) numberName(a, scope, bar) else evalNumber(a, scope)
            val right = when {
                direct && b is PineExpr.Name -> numberName(b, scope, bar)
                direct && b is PineExpr.Literal && b.value is Double -> b.value
                else -> evalNumber(b, scope)
            }
            if (script.program.legacyAt(expr.line) && (left.isNaN() || right.isNaN())) return null
            return numericComparison(left, expr.operator, right, expr.line)
        }
        val left = eval(expr.left, scope)
        return when (expr.operator) {
            "and", "or" -> {
                val first = condition(left, expr.line)
                // v5 evaluates both operands; v6 only evaluates the right when needed.
                val evaluateRight = script.program.legacyAt(expr.line) || if (expr.operator == "and") first else !first
                val second = if (evaluateRight) condition(eval(expr.right, scope), expr.line) else false
                if (expr.operator == "and") first && second else first || second
            }
            else -> pineBinary(left, expr.operator, eval(expr.right, scope), expr.line, charge)
        }
    }

    private fun evalNumber(expr: PineExpr, scope: Scope): Double = when {
        expr is PineExpr.Name -> {
            activeLine = expr.line
            chargeWork(1)
            numberName(expr, scope, bar)
        }
        expr is PineExpr.Literal && expr.value is Double -> {
            activeLine = expr.line
            chargeWork(1)
            expr.value
        }
        expr is PineExpr.History && expr.value is PineExpr.Name -> {
            activeLine = expr.line
            chargeWork(1)
            val index = historyIndex(expr, scope)
            if (index == Int.MIN_VALUE) missingNumber
            else if (index < 0) numberValue(unavailableHistory(expr.value, scope), expr.line)
            else numberName(expr.value, scope, index)
        }
        expr is PineExpr.Binary && expr.arithmetic && expr.numericOperands == true -> {
            activeLine = expr.line
            chargeWork(1)
            expr.arithmeticResult(evalNumber(expr.left, scope), evalNumber(expr.right, scope))
        }
        expr is PineExpr.Choose -> {
            activeLine = expr.line
            chargeWork(1)
            evalNumber(if (condition(eval(expr.condition, scope), expr.line)) expr.yes else expr.no, scope)
        }
        expr is PineExpr.Unary && expr.operator != "not" -> {
            activeLine = expr.line
            chargeWork(1)
            val value = evalNumber(expr.value, scope)
            val operand = if (isMissingNumber(value)) Double.NaN else value
            if (expr.operator == "-") -operand else operand
        }
        else -> numberValue(eval(expr, scope), expr.line)
    }

    private fun history(expr: PineExpr.History, scope: Scope): Any? {
        val value = expr.value
        val series = if (value is PineExpr.Name) null else scope.histories.getOrPut(expr.id) { newSeries(carry = true) }.also {
            it.set(bar, eval(value, scope), charge)
        }
        val index = historyIndex(expr, scope)
        val previous = if (index < 0) null else if (value is PineExpr.Name) name(value, scope, index) else series?.get(index)
        return previous ?: if (series?.isBoolean == true && !script.program.legacyAt(expr.line)) false else unavailableHistory(value, scope)
    }

    private fun historyIndex(expr: PineExpr.History, scope: Scope): Int {
        val offset = evalNumber(expr.offset, scope)
        if (offset.isNaN()) return Int.MIN_VALUE
        if (!offset.isFinite() || offset < 0 || offset > MAX_PINE_HISTORY ||
            offset % 1.0 != 0.0 && "${scope.key}:${expr.id}" !in script.integerHistoryOffsets) {
            throw PineException("历史偏移必须是 0–$MAX_PINE_HISTORY 的整数", expr.line)
        }
        return bar - offset.toInt()
    }

    private fun unavailableHistory(value: PineExpr, scope: Scope): Any? =
        if (!script.program.legacyAt(value.line) && value is PineExpr.Name &&
            (scope.variable(value.path)?.isBoolean == true || value.path in pineSeriesBooleanMarkets ||
                value.path in pineSimpleBooleanMarkets)) false else null

    private fun numberName(expr: PineExpr.Name, scope: Scope, index: Int): Double = when {
        expr.isNumericMarket -> marketNumber(expr.path, index)
        expr.path == "na" -> missingNumber
        expr.parts == null && !expr.isMarket -> {
            val series = scope.variable(expr.path)
            if (series == null) missingNumber else series.getNumber(index, expr.line)
        }
        else -> numberValue(name(expr, scope, index), expr.line)
    }

    private fun name(expr: PineExpr.Name, scope: Scope, index: Int): Any? {
        val path = expr.path
        expr.drawingEnumeration?.let { type ->
            return arrays.readOnly(type, if (type == "table") tables.ids() else objects.ids(type), charge)
        }
        if (expr.isMarket) return market(path, index)
        if (path == "na") return null
        val parts = expr.parts ?: return scope.variable(path)?.get(index)
        expr.constant?.let { return it }
        if (!expr.recordPath) {
            // Synthesized expressions can also enter through the request API.
            script.enumValues[path]?.let { return it }
            pineConstants[path]?.let { return it }
            scope.variable(path)?.let { return it.get(index) }
        }
        var value: Any? = scope.variable(parts.first())?.get(index) ?: return null
        for (part in 1..parts.lastIndex) value = records.get(value, parts[part], expr.line)
        return value
    }

    private fun market(name: String, index: Int): Any? = when (name) {
        "runtime.calculation.mode" -> if (security?.alertCalculation == true) "alert" else "chart"
        "syminfo.ticker" -> instrument.symbol.take(MAX_PINE_TEXT)
        "syminfo.tickerid" -> if (heikin == null && priceChart == null) instrument.symbol.take(MAX_PINE_TEXT) else syntheticTickerId
        "syminfo.main_tickerid" -> (requestOrigin?.instrument ?: instrument).symbol.take(MAX_PINE_TEXT)
        "syminfo.root" -> marketContext.root.take(MAX_PINE_TEXT)
        "syminfo.prefix" -> marketContext.prefix.take(MAX_PINE_TEXT)
        "syminfo.type" -> marketContext.type
        "syminfo.description" -> marketContext.description.take(MAX_PINE_TEXT)
        "syminfo.current_contract" -> marketContext.currentContract
        "syminfo.expiration_date" -> marketContext.expirationDate?.toDouble() ?: Double.NaN
        "syminfo.volumetype" -> "n/a"
        "syminfo.basecurrency" -> marketContext.baseCurrency
        "syminfo.country" -> marketContext.country
        "syminfo.industry" -> marketContext.metadata?.industry?.take(MAX_PINE_TEXT)
        "syminfo.sector" -> marketContext.metadata?.sector?.take(MAX_PINE_TEXT)
        "syminfo.isin" -> marketContext.metadata?.isin.orEmpty().take(MAX_PINE_TEXT)
        "syminfo.session" -> pineNamedSession()
        "session.ismarket" -> pineSessionMarket(index)
        "session.ispremarket", "session.ispostmarket" -> false
        "session.isfirstbar" -> pineSessionFirst(index, defaultSession = false)
        "session.islastbar" -> pineSessionLast(index, defaultSession = false)
        "session.isfirstbar_regular" -> pineSessionFirst(index, defaultSession = true)
        "session.islastbar_regular" -> pineSessionLast(index, defaultSession = true)
        "syminfo.currency" -> instrument.currency.take(MAX_PINE_TEXT)
        "syminfo.timezone" -> exchangeTimeZone.id
        "chart.fg_color" -> PineColor(chartForeground)
        "chart.bg_color" -> PineColor(chartBackground)
        in pineChartTypeNames -> if (heikin != null) name == "chart.is_heikinashi" else (priceChart?.type ?: chartContext.type).pineName == name
        "timeframe.period" -> currentPeriod
        "timeframe.main_period" -> requestOrigin?.resolution?.period ?: currentPeriod
        "timeframe.isticks" -> false // Only time-based chart resolutions currently exist.
        "timeframe.isseconds" -> currentResolution.unit == PineResolutionUnit.SECOND
        "timeframe.isminutes" -> currentResolution.unit == PineResolutionUnit.MINUTE
        "timeframe.isintraday" -> currentResolution.isIntraday
        "timeframe.isdaily" -> currentResolution.unit == PineResolutionUnit.DAY
        "timeframe.isweekly" -> currentResolution.unit == PineResolutionUnit.WEEK
        "timeframe.ismonthly" -> currentResolution.unit == PineResolutionUnit.MONTH
        "timeframe.isdwm" -> !currentResolution.isIntraday
        "barstate.isfirst" -> index == 0
        "barstate.islast" -> states[index].last
        "barstate.islastconfirmedhistory" -> states[index].lastConfirmedHistory
        "barstate.isconfirmed" -> states[index].confirmed
        "barstate.isnew" -> states[index].new
        "barstate.ishistory" -> !states[index].realtime
        "barstate.isrealtime" -> states[index].realtime
        else -> boxedNumber(marketNumber(name, index))
    }

    private val syntheticTickerId by lazy(LazyThreadSafetyMode.NONE) {
        PineTicker(instrument.symbol, session = pineNamedSession(), heikinAshi = heikin != null, priceChart = priceChart).id()
    }

    private fun openAt(i: Int) = heikin?.open(i) ?: candles[i].open.toDouble()
    private fun closeAt(i: Int) = if (heikin == null) candles[i].close.toDouble() else PineHeikinPrices.close(candles[i])
    private fun highAt(i: Int): Double {
        val high = candles[i].high.toDouble()
        return if (heikin == null) high else maxOf(high, heikin.open(i), closeAt(i))
    }
    private fun lowAt(i: Int): Double {
        val low = candles[i].low.toDouble()
        return if (heikin == null) low else minOf(low, heikin.open(i), closeAt(i))
    }

    private fun marketNumber(name: String, index: Int): Double {
        val candle = candles[index]
        return when (name) {
            "open" -> openAt(index) / factor
            "high" -> highAt(index) / factor
            "low" -> lowAt(index) / factor
            "close" -> closeAt(index) / factor
            "bid", "ask", "aggressor_side" -> missingNumber // Tick fields require a 1T resolution, which is unavailable.
            "volume" -> candle.volume?.toDouble() ?: Double.NaN
            "time" -> (frameWindows?.getOrNull(index)?.start ?: candle.timeMs).toDouble()
            "time_close" -> chartTimeWindow(index).timeValue(close = true)
            "time_tradingday" -> tradingDayTimestamp(index)
            "timenow" -> executionTime.toDouble()
            "chart.left_visible_bar_time" -> chartContext.leftTime?.toDouble() ?: Double.NaN
            "chart.right_visible_bar_time" -> chartContext.rightTime?.toDouble() ?: Double.NaN
            "hl2" -> (highAt(index) + lowAt(index)) / (factor * 2)
            "hlc3" -> (highAt(index) + lowAt(index) + closeAt(index)) / (factor * 3)
            "ohlc4" -> (openAt(index) + highAt(index) + lowAt(index) + closeAt(index)) / (factor * 4)
            "hlcc4" -> (highAt(index) + lowAt(index) + closeAt(index) * 2.0) / (factor * 4)
            "bar_index" -> index.toDouble()
            "last_bar_index" -> candles.lastIndex.toDouble()
            "last_bar_time" -> (frameWindows?.lastOrNull()?.start ?: candles.last().timeMs).toDouble()
            "syminfo.mintick" -> instrument.tickSize / factor
            "syminfo.pointvalue" -> marketContext.pointValue
            "syminfo.mincontract" -> marketContext.minContract
            "syminfo.minmove" -> instrument.tickSize.toDouble()
            "syminfo.pricescale" -> factor
            "timeframe.multiplier" -> currentResolution.count.toDouble()
            in pineDateFields -> pineDateField(name, frameWindows?.getOrNull(index)?.start ?: candle.timeMs, exchangeTimeZone)
            "ta.tr" -> trueRange(index)
            "ta.iii", "ta.wvad" -> {
                val volume = candle.volume?.toDouble() ?: Double.NaN
                val range = highAt(index) - lowAt(index)
                val position = if (name == "ta.iii") 2 * closeAt(index) - highAt(index) - lowAt(index)
                    else closeAt(index) - openAt(index)
                if (range == 0.0) Double.NaN else position / range * volume
            }
            "ta.vwap" -> vwapVariable(index)
            "ta.accdist", "ta.nvi", "ta.pvi", "ta.obv", "ta.pvt", "ta.wad" -> volumeIndicator(name, index)
            else -> marketContext.metadata?.let { pineMetadataNumbers[name]?.read?.invoke(it)?.toDouble() } ?: missingNumber
        }
    }

    private fun volumeIndicator(name: String, index: Int): Double {
        val series = volumeSeries.getOrPut(name) { newSeries(numeric = true) }
        if (index <= series.last) return series.getNumber(index, activeLine)
        val indexSeries = name == "ta.nvi" || name == "ta.pvi"
        var total = volumeTotals[name] ?: if (indexSeries) 1.0 else 0.0
        var result = total
        chargeWork(1 + (index - series.last) / 4)
        for (i in series.last + 1..index) {
            if (i % 256 == 0) checkCancelled()
            val current = candles[i]
            val previous = candles.getOrNull(i - 1)
            val volume = current.volume?.toDouble() ?: Double.NaN
            val price = closeAt(i)
            val prior = if (previous == null) Double.NaN else closeAt(i - 1)
            val difference = price - prior
            val increment = when (name) {
                "ta.accdist" -> if (volume.isFinite() && highAt(i) != lowAt(i)) {
                    (2.0 * price - lowAt(i) - highAt(i)) / (highAt(i) - lowAt(i)) * volume
                } else 0.0
                "ta.obv" -> kotlin.math.sign(difference) * volume
                "ta.pvt" -> if (previous == null || prior == 0.0) Double.NaN else difference / prior * volume
                "ta.wad" -> when {
                    difference > 0 -> (price - minOf(lowAt(i), prior)) / factor
                    difference < 0 -> (price - maxOf(highAt(i), prior)) / factor
                    else -> 0.0
                }
                else -> {
                    if (total == 0.0 || !total.isFinite()) total = 1.0
                    val previousVolume = previous?.volume ?: 0L
                    val changed = if (name == "ta.pvi") volume > previousVolume else volume < previousVolume
                    if (changed && price != 0.0 && previous != null && prior != 0.0)
                        total * (difference / prior)
                    else 0.0
                }
            }
            if (increment.isFinite()) total += increment
            result = if (increment.isFinite()) total else Double.NaN
            series.setNumber(i, result, charge)
        }
        volumeTotals[name] = total
        return result
    }

    private fun vwapVariable(index: Int): Double {
        val series = volumeSeries.getOrPut("ta.vwap") { newSeries(numeric = true) }
        if (index <= series.last) return series.getNumber(index, activeLine)
        chargeWork(1 + (index - series.last) / 4)
        var result = Double.NaN
        for (i in series.last + 1..index) {
            if (i % 256 == 0) checkCancelled()
            val day = tradingDate(i)
            if (day != latestVwapDay) {
                latestVwapDay = day
                latestVwapMean = 0.0
                latestVwapWeight = 0.0
            }
            val candle = candles[i]
            val weight = candle.volume ?: 0L
            if (weight > 0) {
                val source = marketNumber("hlc3", i)
                latestVwapWeight += weight
                latestVwapMean += (source - latestVwapMean) * weight / latestVwapWeight
            }
            result = if (latestVwapWeight == 0.0) Double.NaN else latestVwapMean
            series.setNumber(i, result, charge)
        }
        return result
    }

    private fun trueRange(index: Int): Double {
        if (index == 0) return Double.NaN
        val previous = closeAt(index - 1)
        val high = highAt(index)
        val low = lowAt(index)
        return maxOf(high - low, abs(high - previous), abs(low - previous)) / factor
    }

    // TradingView's default CME futures "regular" is ETH.
    // UniTrading's sessionRegular flag refers to the RTH subsession.
    private fun pineNamedSession(): String =
        if (currentResolution.isIntraday && cmeSession && sessionRegular) "us_regular" else "regular"

    private fun sessionBarStart(index: Int): Long =
        frameWindows?.getOrNull(index)?.start ?: candles[index].timeMs

    private var knownMarketSession: PineSecurityWindow? = null
    private fun activeMarketSession(start: Long): PineSecurityWindow? {
        knownMarketSession?.takeIf { start in it.start until it.end }?.let { return it }
        val session = if (sessionRegular && cmeSession) regularChartSession(instrument.symbol, start)
            else electronicSession(start)
        if (session == null) return null
        val window = PineSecurityWindow(session.openMs, session.closeMs)
        knownMarketSession = window
        return window
    }

    private fun pineSessionFirst(index: Int, defaultSession: Boolean): Boolean {
        if (!currentResolution.isIntraday)
            return currentResolution.unit == PineResolutionUnit.DAY && currentResolution.count == 1
        if (defaultSession && cmeSession && sessionRegular) return false
        val start = sessionBarStart(index)
        val window = activeMarketSession(start)
        if (window != null) {
            // Do not invent an opening signal in truncated history.
            if (index == 0) return start == window.start
            return sessionBarStart(index - 1) < window.start
        }
        if (cmeSession) return false
        // Conservative fallback when the provider does not expose a calendar.
        return index > 0 && tradingDate(index) != tradingDate(index - 1)
    }

    private fun pineSessionLast(index: Int, defaultSession: Boolean): Boolean {
        if (!currentResolution.isIntraday)
            return currentResolution.unit == PineResolutionUnit.DAY && currentResolution.count == 1
        if (defaultSession && cmeSession && sessionRegular) return false
        val session = activeMarketSession(sessionBarStart(index)) ?: return false
        val window = chartTimeWindow(index) ?: return false
        // Scheduled session close, never candles.lastIndex or the next candle.
        return window.start >= session.start && window.start < session.end &&
            window.end >= session.end && window.end != Long.MAX_VALUE
    }

    private fun pineSessionMarket(index: Int): Boolean =
        !currentResolution.isIntraday || !cmeSession ||
            activeMarketSession(sessionBarStart(index)) != null

    private fun tradingDate(index: Int): LocalDate {
        val candle = candles[index]
        if (cmeSession && timeframe == Timeframe.D1 && !sessionRegular)
            return Instant.fromEpochMilliseconds(candle.timeMs).toLocalDateTime(TimeZone.UTC).date
        if (cmeSession && !sessionRegular) cmeSchedule?.tradeDateAt(candle.timeMs)?.let { return it }
        val moment = if (cmeSession && !sessionRegular && timeframe.seconds < Timeframe.DAY)
            electronicSession(candle.timeMs)?.closeMs ?: candle.timeMs else candle.timeMs
        return Instant.fromEpochMilliseconds(moment).toLocalDateTime(exchangeTimeZone).date
    }

    private fun tradingDayTimestamp(index: Int): Double {
        val lastSessionEnd = frameWindows?.getOrNull(index)?.end?.takeIf {
            it != Long.MAX_VALUE && timeframe.seconds > Timeframe.DAY
        }
        val date = lastSessionEnd?.let { Instant.fromEpochMilliseconds(it - 1).toLocalDateTime(exchangeTimeZone).date }
            ?: tradingDate(index)
        return date.toEpochDays().toDouble() * 86_400_000.0
    }

    private val cmeSession = usesCmeElectronicSession(instrument)
    private val cmeSchedule = pineCmeSchedule(instrument.symbol, sessionRegular).takeIf { cmeSession }
    private val exchangeTimeZone = if (cmeSession)
        TimeZone.of("America/Chicago") else TimeZone.UTC
    private var knownElectronicSession: CmeElectronicSession? = null
    private fun electronicSession(timeMs: Long) = if (!cmeSession) null else
        knownElectronicSession?.takeIf { it.contains(timeMs) }
            ?: pineCmeSessionAt(instrument.symbol, timeMs).also { knownElectronicSession = it }
    private val sessions = mutableMapOf<String, PineSession>()
    private val currentResolution = frameResolution ?: PineResolution.fromChart(timeframe)
    private val currentPeriod = currentResolution.period
    private val resolutions = mutableMapOf<String, PineResolution>()
    private val symbols = mutableMapOf<String, Instrument>()
    private val tickers = mutableMapOf<String, PineTicker>()
    private val sessionZones = mutableMapOf<String, TimeZone>()
    private val timeClock by lazy { PineTimeClock(instrument.symbol, sessionRegular, cmeSession, ::electronicSession, charge) }

    private fun session(text: String): PineSession? = sessions[text] ?: parsePineSession(text)?.also {
        if (sessions.size < 128) sessions[text] = it
    }

    private fun parseResolution(text: String): PineResolution? =
        resolutions[text] ?: pineParseResolution(text)?.also { if (resolutions.size < 128) resolutions[text] = it }

    private fun timeZone(text: String, args: PineArgs): TimeZone =
        sessionZones[text] ?: pineTimeZone(text, exchangeTimeZone, args).also {
            if (sessionZones.size < 32) sessionZones[text] = it
        }

    private val recentWindowIndices = IntArray(8) { -1 }
    private val recentWindows = arrayOfNulls<PineSecurityWindow>(recentWindowIndices.size)

    private fun chartTimeWindow(index: Int): PineSecurityWindow? {
        val candle = candles.getOrNull(index) ?: return null
        frameWindows?.getOrNull(index)?.let { return it }
        val slot = index % recentWindows.size
        if (recentWindowIndices[slot] == index) return recentWindows[slot]
        val window = pineSecurityWindow(candle, timeframe, sessionRegular, cmeSession, cmeSession, cmeSchedule, ::electronicSession)
        recentWindowIndices[slot] = index
        recentWindows[slot] = window
        return window
    }

    private fun sessionTime(close: Boolean, args: PineArgs): Double {
        val text = args.text("timeframe")
        val resolution = if (text.isBlank() || text == currentPeriod) currentResolution else parseResolution(text)
            ?: args.error("无效的交易时段周期：$text")
        val sessionText = args.text("session").trim()
        val barsBack = if (args.has("bars_back")) args.integer("bars_back", 0, -500, 5_000) else 0
        val timeframeBack = if (args.has("timeframe_bars_back")) args.integer("timeframe_bars_back", 0, -500, 5_000) else 0
        if (sessionText.isEmpty() && resolution == currentResolution && barsBack >= 0 && timeframeBack >= 0) {
            return chartTimeWindow(bar - barsBack - timeframeBack).timeValue(close)
        }
        val anchor = if (barsBack >= 0) chartTimeWindow(bar - barsBack)
            else chartTimeWindow(bar)?.let { timeClock.window(it.start, currentResolution, -barsBack) }
        val time = anchor?.start ?: return Double.NaN
        val window = if (sessionText.isEmpty()) {
            timeClock.window(time, resolution, -timeframeBack)
        } else {
            if (!resolution.isIntraday) args.error("time 的自定义交易时段目前仅支持日内周期")
            val session = session(sessionText) ?: args.error("无效的交易时段：$sessionText")
            val zone = timeZone(args.text("timezone"), args)
            session.barWindow(time, resolution.nominalFrame.millis, zone, -timeframeBack, charge)
        }
        return window.timeValue(close)
    }

    private fun PineSecurityWindow?.timeValue(close: Boolean): Double {
        val time = this?.let { if (close) it.end else it.start } ?: return Double.NaN
        return if (time == Long.MAX_VALUE) Double.NaN else time.toDouble()
    }

    private fun timeframeChanged(periodText: String, line: Int): Boolean {
        val period = if (periodText.isEmpty()) currentResolution else parseResolution(periodText)
            ?: throw PineException("timeframe.change 的周期无效：$periodText", line)
        if (period.unit == PineResolutionUnit.DAY && period.count != 1 || period.unit == PineResolutionUnit.WEEK && period.count != 1 ||
            period.unit == PineResolutionUnit.MONTH && 12 % period.count != 0)
            throw PineException("timeframe.change 暂不支持此多日历周期：$periodText", line)
        if (bar == 0) return false
        fun key(index: Int): Long {
            if (period.isIntraday) {
                val time = candles[index].timeMs
                val span = if (period.unit == PineResolutionUnit.SECOND) period.count * 1_000L else period.count * 60_000L
                if (sessionRegular) return regularChartSession(instrument.symbol, time)?.bucketStart(time, period.nominalFrame)
                    ?: throw PineException("K 线时间不在常规交易时段内，无法计算周期边界", line)
                val session = electronicSession(time)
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

    private fun bindCall(call: PineExpr.Call, scope: Scope): CallBinding {
        val site = "${scope.key}:${call.id}"
        val resolved = script.callBindings[site]
        val name = resolved?.name ?: call.name
        val names = resolved?.arguments ?: script.arguments[call.id]
            ?: throw PineException("无法确定调用 ${call.name} 的参数类型", call.line)
        val function = resolved?.function
        val builtin = when (name) {
            in pineInputSignatures -> Builtin.INPUT
            in pineFunctionSignatures -> Builtin.FUNCTION
            in pineTableSignatures -> Builtin.TABLE
            in pineObjectSignatures -> Builtin.DRAWING
            in pineFootprintSignatures -> Builtin.FOOTPRINT
            in pineCollectionSignatures -> Builtin.COLLECTION
            in pineArraySignatures -> Builtin.ARRAY
            else -> when {
                name.startsWith("array.new<") -> Builtin.NEW_ARRAY
                name.startsWith("map.new<") || name.startsWith("matrix.new<") -> Builtin.NEW_COLLECTION
                else -> Builtin.VISUAL
            }
        }
        return CallBinding(CallPlan(call.id, name, PineArgumentLayout(names), function, if (function == null) "" else "call:${call.id}",
            (!script.program.legacyAt(call.line) || name == "nz") && site in script.booleanCallSites,
            script.userTypes[name.substringBeforeLast('.', "")], name.endsWith(".copy"),
            script.arrayConstructTypes[site], name in pineArrayReaders, builtin,
            if (site in script.integerPlotOffsets) names.indexOf("offset") else -1, script.taCalls[site],
            site.takeIf { name == "math.random" },
            function == null && builtin == Builtin.INPUT && name != "input.source" &&
                script.inputs.none { it.callId == call.id && it.kind == PineInputKind.SOURCE } &&
                call.arguments.all { it.value is PineExpr.Literal || it.value is PineExpr.ColorLiteral }))
    }

    private fun call(call: PineExpr.Call, scope: Scope, temporaryArray: Boolean): Any? {
        if (!call.isMethod && call.name == "indicator") return null
        if (call.request || call.financial && requestDepth > 0 && !script.dynamicRequests)
            return security(call, scope)
        val binding = scope.binding(call.id) { bindCall(call, scope) }
        val plan = binding.plan
        // Only literal arguments are side-effect free. Preserve per-bar work accounting and stay
        // within this runtime's input overrides. Source inputs must read the current candle every time.
        if (binding.input !== NoBranch) {
            chargeWork(call.arguments.size)
            return binding.input
        }
        // A bound scalar na() site has no frame or state. The first call still
        // registers the site through the normal path and enforces its limit.
        if (plan.name == "na" && binding.runtimeSite >= 0 && call.arguments.size == 1) {
            val value = eval(call.arguments[0].value, scope)
            activeLine = call.line
            return pineNa(value)
        }
        val args = if (argumentDepth < argumentFrames.size) argumentFrames[argumentDepth]
            else PineArgs().also { argumentFrames.add(it) }
        args.reset(call.line, plan.arguments)
        argumentDepth++
        try {
            val readsArray = plan.readsArray || plan.name == "array.slice" && temporaryArray
            for (index in call.arguments.indices) {
                // An immediate read can discard its temporary row and slice at the end of this expression.
                val value = eval(call.arguments[index].value, scope, temporaryArray = readsArray && plan.arguments.names[index] == "id")
                args[index] = if (index == plan.integerOffsetPosition && value is Double && value.isFinite())
                    kotlin.math.truncate(value) else value
            }
            activeLine = call.line
            val function = plan.function
            return if (function != null) userFunction(function, call.line, args, scope, binding)
                else if (call.financial) {
                    val data = security ?: localSecurity
                    val key = pineFinancialKey(plan.name, args)
                    if (script.dynamicRequests && inputOverrides[PINE_STRICT_REQUESTS_INPUT] == "true")
                        data.checkDynamicRequest(call, scope.key, instrument, currentResolution, sessionRegular,
                            heikin != null, states[bar], requestDepth, priceChart, key, args.text("currency", "NONE").uppercase())
                    val interval = chartTimeWindow(bar) ?: return Double.NaN
                    data.financialValue(key, args, instrument, interval, chartTimeWindow(bar - 1)?.end, states[bar])
                } else builtinCall(binding, call, args, temporaryArray).also { if (plan.literalInput) binding.input = it }
        } finally {
            args.clear()
            argumentDepth--
        }
    }

    private fun builtinCall(binding: CallBinding, call: PineExpr.Call, args: PineArgs, temporaryArray: Boolean): Any? {
        val plan = binding.plan
        val name = plan.name
        if (name == "nz" && plan.booleanResult && !args.has("replacement") && pineNa(args["source"])) return false
        // A random stream advances on every executed update, including speculative realtime bars.
        plan.randomSite?.let { return functions.random(it, args).finiteOrNaN() }
        if (plan.special) when (name) {
            "alert" -> {
                if (bar == candles.lastIndex && states[bar].realtime && requestDepth == 0 && security?.replay != true) {
                    val frequency = args.text("freq", "freq_once_per_bar")
                    if (frequency !in listOf("freq_once_per_bar", "freq_once_per_bar_close", "freq_all"))
                        throw PineException("alert 的频率无效", call.line)
                    if (alertCalls.size < 32 && (frequency != "freq_once_per_bar_close" || states[bar].confirmed))
                        alertCalls += PineAlertCall(args.text("message").take(1000), frequency)
                }
                return null
            }
            in pineChartPointSignatures -> return records.point(name, args, marketNumber("time", bar), bar, marketNumber("close", bar))
            "request.footprint" -> return footprints.request(bar, candles[bar], states[bar], args, charge).also {
                footprintSources.add(it?.source ?: PineFootprintSource.UNAVAILABLE)
            }
            "max_bars_back" -> {
                // This interpreter already retains up to 5,000 prior values for every series.
                args.integer("num", MAX_PINE_HISTORY, 0, MAX_PINE_HISTORY)
                return null
            }
            "time", "time_close" -> return sessionTime(name == "time_close", args)
            in pineDateFields -> {
                val time = args.number("time")
                return if (time.isFinite() && time in -62_135_596_800_000.0..253_402_300_799_999.0)
                    pineDateField(name, time.toLong(), timeZone(args.text("timezone"), args))
                else Double.NaN
            }
            "timestamp" -> return pineTimestamp(args, exchangeTimeZone)
            "str.format" -> return formatting().format(args, charge)
            "str.match" -> return (regex ?: PineRegex().also { regex = it }).match(args, charge)
            "str.tostring" -> when (val value = args["value"]) {
                is PineArray -> return pineCollectionText(value.values, value.values.size, args, charge)
                is PineMatrixRef -> return collections.text(value, args, charge)
            }
            "str.format_time" -> return formatting().formatTime(args, timeZone(args.text("timezone"), args), charge)
            "timeframe.in_seconds" -> {
                val period = args.text("timeframe")
                val selected = if (period.isBlank()) currentResolution
                    else parseResolution(period) ?: args.error("无效的周期：$period")
                return selected.secondsForPine.toDouble()
            }
            "timeframe.from_seconds" -> return pineFrameFromSeconds(args.integer("seconds", 1, Int.MIN_VALUE, Int.MAX_VALUE))
            "timeframe.change" -> return timeframeChanged(args.text("timeframe"), call.line)
            "runtime.error" -> throw PineException(args.text("message"), call.line)
            in pineLogLevels -> {
                val state = states[bar]
                val message = if (args.has("formatString")) formatting().format(args, charge) else args.text("message")
                logs.add(pineLogLevels.getValue(name), if (state.realtime) security?.asOf ?: candles[bar].timeMs else candles[bar].timeMs,
                    message, state.realtime)
                return null
            }
            "table" -> return args["x"]
            "syminfo.prefix", "syminfo.ticker" -> {
                val symbol = pineTicker(args["symbol"] as? String ?: return null).symbol
                return if (name == "syminfo.ticker") symbol.substringAfter(':')
                    else symbol.substringBefore(':', "").ifEmpty { marketContext.prefix.takeIf { symbol == instrument.symbol }.orEmpty() }
            }
            in pineTickerFunctions -> {
                val prefix = marketContext.prefix
                val standard = if (prefix.isEmpty() || ':' in instrument.symbol) instrument.symbol else "$prefix:${instrument.symbol}"
                return pineTickerCall(name, args, instrument.symbol, pineNamedSession(), standard)
            }
        }
        plan.record?.let { definition ->
            when {
                name.endsWith(".new") -> {
                    val fields = linkedMapOf<String, Any?>()
                    for (field in definition.fields) {
                        val value = if (args.has(field.name)) args[field.name] else field.default?.let { eval(it, this.scope) }
                            ?: if (field.type == "bool") false else null
                        validateParameter(field.name, field.type, value, call.line)
                        if (field.intrabar) rememberIntrabarBacking(value, call.line)
                        fields[field.name] = value
                    }
                    return records.create(definition, fields, call.line).also {
                        if (hasIntrabarReferenceCollections) rememberIntrabarBacking(it, call.line)
                    }
                }
                plan.copyRecord -> return records.copy(args["id"], call.line).also {
                    if (hasIntrabarReferenceCollections) rememberIntrabarBacking(it, call.line)
                }
            }
        }
        if (binding.runtimeSite < 0) {
            if (callSiteCount >= callSiteLimit) throw PineException("函数调用实例数量超过限制", call.line)
            binding.runtimeSite = callSiteCount++
        }
        val value = when (plan.builtin) {
            Builtin.INPUT -> defaultInput(name, call.id, args)
            Builtin.FUNCTION -> callFunction(name, binding.runtimeSite, args, candles[bar], plan.ta)
            Builtin.TABLE -> tables.call(name, args, charge)
            Builtin.DRAWING -> objects.call(name, args, script.overlay, records, charge, security?.executionMetrics)
            Builtin.FOOTPRINT -> pineFootprintValue(name, args, arrays, charge)
            Builtin.COLLECTION -> collections.call(checkNotNull(plan.collectionAction), args, arrays, records, charge, temporaryArray)
            Builtin.NEW_COLLECTION -> collections.create(name, args, charge)
            Builtin.ARRAY -> when (val id = args["id"]) {
                is PineArray -> when (name) {
                    "array.get" -> arrays.get(id, args)
                    "array.size" -> id.values.size.toDouble()
                    else -> arrays.call(name, args, charge, records, plan.arrayType, temporaryArray)
                }
                is PineRecordRef -> if (name == "array.copy") records.copy(id, call.line)
                    else arrays.call(name, args, charge, records, plan.arrayType, temporaryArray)
                is PineMapRef, is PineMatrixRef -> collections.call(name.substringAfter('.'), args, arrays, records, charge)
                else -> arrays.call(name, args, charge, records, plan.arrayType, temporaryArray)
            }
            Builtin.NEW_ARRAY -> arrays.call(name, args, charge, records)
            Builtin.VISUAL -> visuals.call(name, call.id, args, bar)
        }
        return when (value) {
            is PinePivotValues -> arrays.create("float", value.levels, call.line, charge, requested = true)
            is PineRecordRef -> value.also {
                if (hasIntrabarReferenceCollections) rememberIntrabarBacking(it, call.line)
            }
            is Double -> if (value.isFinite()) value else Double.NaN
            is String -> if (value.length <= MAX_PINE_STRING) value else value.take(MAX_PINE_STRING)
            else -> value
        }
    }

    private fun callFunction(name: String, site: Int, args: PineArgs, candle: Candle, ta: PineTaCallOptions?): Any? {
        if (functionPriceBar != bar) {
            functionOpen = openAt(bar) / factor
            functionHigh = highAt(bar) / factor
            functionLow = lowAt(bar) / factor
            functionClose = closeAt(bar) / factor
            functionVolume = candle.volume?.toDouble() ?: Double.NaN
            functionRange = trueRange(bar)
            functionPriceBar = bar
        }
        val sessionChanged = name == "ta.vwap" && !args.has("anchor") && timeframeChanged("1D", args.line)
        return functions.call(name, site, args, bar, functionRange, functionHigh, functionLow, functionVolume, functionClose,
            sessionChanged, functionOpen, ta, charge)
    }

    private fun formatting(): PineTextFormats = textFormats ?: PineTextFormats().also { textFormats = it }

    private fun userFunction(fn: PineStmt.Function, line: Int, args: PineArgs, scope: Scope, binding: CallBinding): Any? {
        val plan = binding.plan
        val local = binding.functionScope ?: childScope(scope, plan.functionScopeKey, this.scope).also { binding.functionScope = it }
        val slots = requireNotNull(plan.parameterSlots)
        val variables = binding.parameters ?: arrayOfNulls<Series>(slots.size).also { binding.parameters = it }
        local.enter()
        for (index in slots.indices) {
            val parameter = fn.parameters[index]
            val raw = if (slots[index] >= 0) args.valueAt(slots[index])
                else eval(parameter.default ?: throw PineException("缺少参数 ${parameter.name}", line), this.scope)
            val value = legacyBoolean(parameter.type == "bool", raw, parameter.line)
            validateParameter(parameter.name, parameter.type, value, parameter.line)
            val variable = variables[index] ?: local.declare(parameter.name) {
                val history = parameter.name in local.historyVariables
                val scalar = parameter.type == "bool" || parameter.type == "string" || parameter.type == "color"
                newSeries(carry = history, isBoolean = parameter.type == "bool",
                    localOnly = !history && (scalar || local.currentNumberOnly(parameter.name)), numeric = parameter.name in local.numbers)
            }.also { variables[index] = it }
            variable.set(bar, value, charge)
            local.define(variable)
        }
        val result = executeBlock(fn.body, local)
        return if (result !== NoBranch) result else if (plan.booleanResult) false else null
    }

    private fun requestBarsCount(call: PineExpr.Call, scope: Scope, expression: PineExpr?): Int {
        if (expression == null) return 0
        val count = pineNumber(eval(expression, scope), call.line)
        if (!count.isFinite() || count < 0 || count > Int.MAX_VALUE || count % 1 != 0.0)
            throw PineException("calc_bars_count 需要非负整数", call.line)
        return count.toInt()
    }

    private fun validateRequestCapture(call: PineExpr.Call, scope: Scope, expression: PineExpr) {
        if (scope !== this.scope) {
            val captures = script.securityCaptures["${scope.key}:${call.id}"]
            val unsupported = captures?.unsupported ?: pineSecurityReferencesLocal(expression) { name ->
                scope.variable(name)?.let { it !== this.scope.variable(name) } == true
            }
            if (unsupported) throw PineException("跨周期表达式暂不支持引用可变或循环局部变量", call.line)
        }
    }

    private fun seed(call: PineExpr.Call, scope: Scope, argument: (String) -> PineExpr?): Any? {
        fun text(name: String) = eval(requireNotNull(argument(name)), scope) as? String
            ?: throw PineException("request.seed 的 $name 需要字符串", call.line)
        val source = text("source")
        val symbol = text("symbol")
        val ignore = argument("ignore_invalid_symbol")?.let { pineTruth(eval(it, scope), call.line) } ?: false
        val count = requestBarsCount(call, scope, argument("calc_bars_count"))
        val data = security ?: localSecurity
        val feed = data.externalData.seeds[source to symbol]
        if (feed == null) {
            if (!ignore) throw PineException("request.seed 缺少本地数据 $source:$symbol", call.line)
            data.targetWarnings.add("request.seed 缺少可用数据，已按忽略无效请求设置返回 na。")
            return script.securityTypes["${scope.key}:${call.id}"].pineMissingValue()
        }
        if (requestDepth >= MAX_PINE_REQUEST_DEPTH) throw PineException("跨周期请求嵌套层数超过限制", call.line)
        if (script.dynamicRequests && inputOverrides[PINE_STRICT_REQUESTS_INPUT] == "true")
            data.checkDynamicRequest(call, scope.key, feed.instrument, feed.resolution, false, false, states[bar], requestDepth)
        val expression = requireNotNull(argument("expression"))
        validateRequestCapture(call, scope, expression)
        val result = data.seedValue(script, call, scope.key, feed, expression, chartForeground, chartBackground,
            inputOverrides, checkCancelled, requestOrigin ?: localRequestOrigin, requestDepth, count,
            chartTimeWindow(bar) ?: data.chartWindow(candles, bar, timeframe, instrument), chartTimeWindow(bar - 1)?.end, states[bar])
        if (!isObjectResult(result)) return result
        currentRequests[PineTargetSite(scope.key, call.id, feed.resolution,
            true, feed.instrument.symbol, count)] = checkNotNull(result)
        return receiveSecurityValue(result, call.line)
    }

    // The argument expressions are fixed, but their values can change on every invocation.
    private val requestFields: MutableMap<Int, Map<String, PineExpr>> = fork?.requestFields ?: mutableMapOf()

    private fun security(call: PineExpr.Call, scope: Scope): Any? {
        val fields = requestFields.getOrPut(call.id) {
            script.arguments.getValue(call.id).zip(call.arguments.map { it.value }).toMap()
        }
        fun argument(name: String) = fields[name]
        if (!call.financial) argument("currency")?.let {
            val currency = eval(it, scope) as? String ?: throw PineException("${call.name} 的 currency 需要字符串", call.line)
            if (currency != "NONE")
                throw PineException("${call.name} 无法转换到 $currency：当前行情没有汇率数据", call.line)
        }
        if (!script.dynamicRequests && requestDepth > 0) {
            val data = requireNotNull(security)
            val interval = chartTimeWindow(bar) ?: data.chartWindow(candles, bar, timeframe, instrument)
            val result = data.staticRequestValue(requireNotNull(requestOrigin), call, scope.key, interval,
                chartForeground, chartBackground, inputOverrides, checkCancelled)
            if (!isObjectResult(result)) return result
            currentRequests[PineTargetSite(scope.key, call.id, currentResolution,
                false, instrument.symbol)] = checkNotNull(result)
            return receiveSecurityValue(result, call.line)
        }
        if (call.name == "request.seed") return seed(call, scope, ::argument)
        val lower = call.name == "request.security_lower_tf"
        val tickerId = eval(requireNotNull(argument("symbol")), scope) as? String
            ?: throw PineException("request.security 的品种必须是字符串", call.line)
        val ticker = tickers[tickerId] ?: pineTicker(tickerId).also {
            if (tickers.size < 32 && tickerId.length <= 256) tickers[tickerId] = it
        }
        val symbol = ticker.symbol
        val text = eval(requireNotNull(argument("timeframe")), scope) as? String
            ?: throw PineException("request.security 的周期必须是字符串", call.line)
        val target = if (text.isBlank()) currentResolution else parseResolution(text)
            ?: throw PineException("不支持的跨周期格式：$text", call.line)
        val expression = requireNotNull(argument("expression"))
        val barsCount = requestBarsCount(call, scope, argument("calc_bars_count"))
        val requestedInstrument = symbols[symbol] ?: pineResolveSymbol(symbol, instrument, security?.instruments.orEmpty())?.also {
            if (symbols.size < 128) symbols[symbol] = it
        }
        if (requestedInstrument == null) {
            val ignore = argument("ignore_invalid_symbol")?.let { pineTruth(eval(it, scope), call.line) } ?: false
            if (!ignore) throw PineException("当前券商品种目录中找不到 $symbol", call.line)
            return if (lower) intrabarArrays(call, scope, emptyList(), invalid = true)
                else script.securityTypes["${scope.key}:${call.id}"].pineMissingValue()
        }
        ticker.validatePrices(requestedInstrument, target, call.line)
        val inheritedRegular = sessionRegular && (':' !in symbol || symbol == instrument.symbol)
        val targetRegular = ticker.regular(requestedInstrument, inheritedRegular, call.line)
        val alternateFeed = if (targetRegular != (security?.regular ?: sessionRegular))
            pineSessionFeedKey(requestedInstrument.symbol, targetRegular) else null
        val gaps = argument("gaps")?.let { eval(it, scope) } ?: PineBarMerge.GAPS_OFF
        val lookahead = argument("lookahead")?.let { eval(it, scope) } ?: PineBarMerge.LOOKAHEAD_OFF
        if ((gaps != PineBarMerge.GAPS_ON && gaps != PineBarMerge.GAPS_OFF) ||
            (lookahead != PineBarMerge.LOOKAHEAD_ON && lookahead != PineBarMerge.LOOKAHEAD_OFF))
            throw PineException("request.security 的 gaps 或 lookahead 参数无效", call.line)
        val same = requestedInstrument.symbol == instrument.symbol && targetRegular == sessionRegular &&
            (target == currentResolution || frameResolution == null && !target.aggregated && target.nominalFrame == timeframe)
        // Empty symbol inherits the requesting price context. Raw and synthetic requests
        // may share the same broker subscription, but never the expression result.
        val targetHeikin = ticker.heikinAshi || (tickerId.isEmpty() && heikin != null)
        val targetChart = if (tickerId.isEmpty()) priceChart else ticker.priceChart
        // A non-time-based parent has its own timeline. Its child must never use these
        // candles as the source of a standard or Heikin-Ashi request.
        val reuseSource = same && priceChart == null && targetChart == null
        if (script.dynamicRequests && inputOverrides[PINE_STRICT_REQUESTS_INPUT] == "true" &&
            (!lower || target.nominalFrame.seconds <= timeframe.seconds))
            (security ?: localSecurity).checkDynamicRequest(call, scope.key, requestedInstrument, target,
                targetRegular, targetHeikin, states[bar], requestDepth, targetChart)
        if (script.dynamicRequests && !lower && same && barsCount == 0 &&
            targetHeikin == (heikin != null) && targetChart == priceChart)
            return eval(expression, scope)
        if (requestDepth >= MAX_PINE_REQUEST_DEPTH) throw PineException("跨周期请求嵌套层数超过限制", call.line)
        if (lower && target.nominalFrame.seconds > timeframe.seconds) {
            val ignore = argument("ignore_invalid_timeframe")?.let { pineTruth(eval(it, scope), call.line) } ?: false
            if (!ignore) throw PineException("request.security_lower_tf 的周期必须不高于图表周期", call.line)
            return intrabarArrays(call, scope, emptyList(), invalid = true)
        }
        validateRequestCapture(call, scope, expression)
        val data = security ?: if (same || targetChart != null) localSecurity else throw PineSecurityPending(target.sourceFrame, alternateFeed)
        val origin = requestOrigin ?: localRequestOrigin
        if (lower) {
            val rows = data.intrabars(script, call, scope.key, requestedInstrument, timeframe, candles, bar, states[bar],
                target, expression, chartForeground, chartBackground, inputOverrides, checkCancelled, origin, requestDepth, chartInstrument = instrument,
                sameContext = reuseSource, barsCount = barsCount, chartIntervals = frameWindows,
                targetRegular = targetRegular, alternateFeed = alternateFeed, heikinAshi = targetHeikin, priceChart = targetChart)
            val countedSymbol = if (targetChart == null) requestedInstrument.symbol else
                PineTicker(requestedInstrument.symbol, priceChart = targetChart).id()
            includeIntrabars(countedSymbol, target, targetRegular, rows.size)
            return intrabarArrays(call, scope, rows)
        }
        val result = data.value(script, call, scope.key, requestedInstrument, timeframe, candles, bar, states[bar], target, expression,
            gaps as PineBarMerge, lookahead as PineBarMerge, chartForeground, chartBackground, inputOverrides, checkCancelled, origin, requestDepth,
            chartInstrument = instrument, barsCount = barsCount, chartSource = candles.takeIf { reuseSource }, chartIntervals = frameWindows,
            targetRegular = targetRegular, alternateFeed = alternateFeed, heikinAshi = targetHeikin, priceChart = targetChart)
        if (!isObjectResult(result)) return result
        currentRequests[PineTargetSite(scope.key, call.id, target, false,
            alternateFeed ?: requestedInstrument.symbol, barsCount, targetHeikin, targetChart)] = checkNotNull(result)
        return receiveSecurityValue(result, call.line)
    }

    private fun isObjectResult(value: Any?): Boolean = value is PineSecurityObject ||
        value is PineTuple && value.values.any(::isObjectResult)

    internal fun securityRecordFields(ref: PineRecordRef, line: Int): Map<String, Any?> = records.fieldsForRequest(ref, line)
    internal fun securityMapEntries(ref: PineMapRef, line: Int): Map<Any, Any?> = collections.mapEntries(ref, line)
    internal fun securityMatrixValues(ref: PineMatrixRef, line: Int) = collections.captureIntrabar(ref, line)

    private fun receiveSecurityValue(value: Any?, line: Int): Any? = when (value) {
        is PineSecurityArray -> securityObjects.getOrPut(value) {
            val values = if (value.kind in pineIntrabarScalarTypes) value.values else value.values.map { receiveSecurityValue(it, line) }
            arrays.create(value.kind, values, line, charge, requested = true)
        }
        is PineSecurityMap -> securityObjects.getOrPut(value) {
            charge(value.entries.size * 2)
            val entries = value.entries.mapValues { (_, item) -> receiveSecurityValue(item, line) }
            collections.receiveMap(value.keyType, value.valueType, entries, line)
        }
        is PineSecurityMatrix -> securityObjects.getOrPut(value) {
            charge(value.values.size)
            val cells = value.values.map { receiveSecurityValue(it, line) }
            collections.receiveMatrix(value.kind, value.rows, value.columns, cells, line)
        }
        is PineSecurityRecord -> securityObjects.getOrPut(value) {
            charge(value.fields.size)
            val fields = value.fields.mapValuesTo(linkedMapOf()) { (_, field) -> receiveSecurityValue(field, line) }
            if (value.kind == "chart.point") records.receivePoint(fields, line)
            else records.create(script.userTypes.getValue(value.kind), fields, line)
        }
        is PineTuple -> if (value.values.any { it is PineSecurityObject || it is PineTuple }) {
            PineTuple(value.values.map { receiveSecurityValue(it, line) })
        } else value
        else -> value
    }

    private val localRequestOrigin by lazy(LazyThreadSafetyMode.NONE) {
        PineRequestOrigin(script, instrument, currentResolution, candles, frameWindows, budget)
    }

    private fun intrabarArrays(call: PineExpr.Call, scope: Scope, rows: List<Any?>, invalid: Boolean = false): Any? {
        fun columns(type: PineSecurityType?, valueAt: (Int) -> Any?): Any? = when (type) {
            is PineSecurityType.Tuple -> PineTuple(type.items.mapIndexed { index, member ->
                columns(member) { row -> (valueAt(row) as? PineTuple)?.values?.getOrNull(index) }
            })
            else -> if (invalid) null else {
                val kind = when (type) {
                    PineSecurityType.BooleanValue -> "bool"
                    is PineSecurityType.Value -> type.kind
                    else -> "float"
                }
                if (kind in pineIntrabarScalarTypes) arrays.intrabarColumn(kind, rows.size, call.line, charge, valueAt)
                else arrays.intrabarColumn(kind, rows.size, call.line, charge) { receiveSecurityValue(valueAt(it), call.line) }
            }
        }
        return columns(script.securityTypes["${scope.key}:${call.id}"]) { rows[it] }
    }

    private fun validateParameter(name: String, type: String?, value: Any?, line: Int) {
        if (type == null) return
        val valid = if (pineNa(value)) type != "bool" || script.program.legacyAt(line) else when {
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
            value is PineEnumValue -> value.typeName == type
            value is PineRecordRef -> value.typeName == type
            type == "line" || type == "label" || type == "box" || type == "polyline" || type == "linefill" -> objects.isReference(type, value)
            else -> false
        }
        if (!valid) throw PineException("函数参数 $name 需要 $type 类型", line)
    }

    private fun defaultInput(name: String, id: Int, args: PineArgs): Any? {
        parsedInputs[id]?.let { value ->
            val spec = script.inputs.firstOrNull { it.callId == id }
            return if (spec?.kind == PineInputKind.SOURCE) market(value as String, bar) else value
        }
        return when (name) {
            "input.bool" -> args.bool("defval")
            "input.string", "input.text_area", "input.timeframe", "input.symbol" -> args.text("defval")
            "input.session" -> args.text("defval").trim().also {
                if (session(it) == null) args.error("input.session 的默认交易时段无效")
            }
            "input.color" -> args.color("defval")?.let(::PineColor)
            "input.enum" -> args["defval"] as? PineEnumValue ?: args.error("input.enum 需要枚举默认值")
            "input.time" -> args.number("defval").also { if (pineInputTimeMillis(it) == null) args.error("input.time 需要有效的时间戳") }
            "input.price" -> args.number("defval").also { if (!it.isFinite()) args.error("input.price 需要有限数值") }
            "input.int", "input.float", "input.source" -> {
                val value = args.number("defval")
                if (name == "input.int" && value.isFinite() && value % 1.0 != 0.0) args.error("input.int 需要整数默认值")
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

// Keep an absent entry distinct from a calculated NaN at the boundary with object histories.
private const val MISSING_NUMBER_BITS = 0x7ff8000000000001L
private val missingNumber = Double.fromBits(MISSING_NUMBER_BITS)
private fun isMissingNumber(value: Double): Boolean = value.toRawBits() == MISSING_NUMBER_BITS
private fun boxedNumber(value: Double): Any? = if (isMissingNumber(value)) null else value
private fun numberValue(value: Any?, line: Int): Double = if (value == null) missingNumber else pineNumber(value, line)

private fun Double.finiteOrNaN() = if (isFinite()) this else Double.NaN

private fun numericArithmetic(a: Double, operator: String, b: Double, line: Int): Double = when (operator) {
    "+" -> (a + b).finiteOrNaN()
    "-" -> (a - b).finiteOrNaN()
    "*" -> (a * b).finiteOrNaN()
    "/" -> (a / b).finiteOrNaN()
    "%" -> (a - b * floor(a / b)).finiteOrNaN()
    else -> throw PineException("不支持的运算符 $operator", line)
}

private fun PineExpr.Binary.arithmeticResult(a: Double, b: Double): Double {
    val result = numericArithmetic(a, operator, b, line)
    return if (v5IntegerDivision == true) kotlin.math.truncate(result) else result
}

private fun numericComparison(a: Double, operator: String, b: Double, line: Int): Boolean = when (operator) {
    "==" -> a == b
    "!=" -> !a.isNaN() && !b.isNaN() && a != b
    "<" -> a < b
    "<=" -> a <= b
    ">" -> a > b
    ">=" -> a >= b
    else -> throw PineException("不支持的运算符 $operator", line)
}

internal fun pineBinary(left: Any?, operator: String, right: Any?, line: Int, charge: (Int) -> Unit): Any? {
    if (operator == "==" || operator == "!=") {
        if (pineNa(left) || pineNa(right)) return false
        // Double comparison deliberately uses numeric equality (including +0.0 vs. -0.0).
        val equal = if (left is Double && right is Double) left.toDouble() == right.toDouble() else {
            if (left is String && right is String) charge(minOf(left.length, right.length) / 8)
            left == right
        }
        return if (operator == "==") equal else !equal
    }
    if (left is PineTextFormatting && right is PineTextFormatting && operator == "+")
        return PineTextFormatting(left.bits or right.bits)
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
        "<", "<=", ">", ">=" -> numericComparison(a, operator, b, line)
        else -> numericArithmetic(a, operator, b, line)
    }
}
