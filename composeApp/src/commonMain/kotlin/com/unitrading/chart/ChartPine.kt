package com.unitrading.chart

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.OrderFlowSnapshot
import com.unitrading.broker.Timeframe
import com.unitrading.broker.formatFixed
import com.unitrading.chart.pine.DEFAULT_PINE_SOURCE
import com.unitrading.chart.pine.MAX_PINE_BARS
import com.unitrading.chart.pine.PineChartContext
import com.unitrading.chart.pine.PineChartLibraries
import com.unitrading.chart.pine.PineException
import com.unitrading.chart.pine.PinePlot
import com.unitrading.chart.pine.PinePriceScale
import com.unitrading.chart.pine.PineResult
import com.unitrading.chart.pine.PineStroke
import com.unitrading.chart.pine.PineDrawing
import com.unitrading.chart.pine.PINE_BOXES_STYLE
import com.unitrading.chart.pine.PINE_LINES_STYLE
import com.unitrading.chart.pine.withPineRgb
import com.unitrading.chart.pine.PineSecurityContext
import com.unitrading.chart.pine.PineSecurityPending
import com.unitrading.chart.pine.pineCompileCache
import com.unitrading.chart.pine.pinePriceFactor
import com.unitrading.chart.pine.PineBarSnapshot
import com.unitrading.chart.pine.PineExecutionMetrics
import com.unitrading.chart.pine.PineColorSamples
import com.unitrading.chart.pine.pineSecurityWindow
import com.unitrading.chart.pine.pineWorkers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import com.unitrading.chart.pine.licensedId
import com.unitrading.chart.pine.activePineLicenses
import com.unitrading.chart.pine.PineScript
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlin.time.TimeSource
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong

internal const val PHONE_PINE_BARS = 2_000

internal data class ChartPineRun(val result: PineResult? = null, val error: String? = null,
    val candles: List<Candle> = emptyList(), val requests: Set<Timeframe> = emptySet(),
    val crossRequests: Set<Pair<String, Timeframe>> = emptySet(),
    val title: String? = null, val pending: String? = null,
    val firstNanos: Long? = null, val latestNanos: Long? = null,
    val statistics: PineRunStatistics? = null)
internal data class ChartPineInput(val bars: List<Candle>, val confirmed: Boolean, val live: Boolean,
    val feeds: Map<Timeframe, List<Candle>>, val clock: Long?, val replayPartialFrames: Set<Timeframe>, val unavailable: Map<Timeframe, String>,
    val crossInstruments: List<Instrument>, val crossFeeds: Map<Pair<String, Timeframe>, List<Candle>>,
    val crossUnavailable: Map<Pair<String, Timeframe>, String>, val warmup: List<Candle>, val tape: OrderFlowSnapshot?,
    val replayCrossPartialFrames: Set<Pair<String, Timeframe>>, val chart: PineChartContext)

/**
 * Sample only the time bounds during a gesture. All market fields are delivered immediately,
 * even when the view is moving. A bounded window also handles wheels and linked charts,
 * where there may be no pointer-up event. An old timer can never restore an old feed.
 */
internal class PineChartFeed(private val scope: CoroutineScope, initial: ChartPineInput) {
    private data class Frame(val input: ChartPineInput, val requested: PineChartContext, val timer: Any? = null)
    private val frames = MutableStateFlow(Frame(initial, initial.chart))
    private var pending: Job? = null
    private var wasPressed = false
    val value: ChartPineInput get() = frames.value.input
    val inputs = frames.map { it.input }

    fun submit(input: ChartPineInput, pressed: Boolean) {
        val released = wasPressed && !pressed
        wasPressed = pressed
        val token = Any()
        val next = frames.updateAndGet { old ->
            val prior = old.input
            val immediate = released || prior.chart == input.chart || prior.chart.type != input.chart.type ||
                prior.live != input.live || prior.confirmed != input.confirmed || prior.bars.size != input.bars.size ||
                prior.bars.firstOrNull()?.timeMs != input.bars.firstOrNull()?.timeMs ||
                prior.bars.lastOrNull()?.timeMs != input.bars.lastOrNull()?.timeMs
            if (immediate) Frame(input, input.chart)
            else Frame(input.copy(chart = prior.chart), input.chart, old.timer ?: token)
        }
        if (next.timer == null) {
            pending?.cancel()
            pending = null
        } else if (next.timer === token) {
            pending = scope.launch {
                delay(64)
                frames.update { latest ->
                    if (latest.timer !== token) latest
                    else Frame(latest.input.copy(chart = latest.requested), latest.requested)
                }
            }
        }
    }

    fun clear() { pending?.cancel() }
}

internal val LocalChartPineState = staticCompositionLocalOf<ChartPineState?> { null }

/** An open chart owns these workers even when another workspace is on screen. */
internal class ChartPineState(private val scope: CoroutineScope,
    private val market: PineMarketSnapshots = PineMarketSnapshots(),
    private val historyArchive: com.unitrading.chart.pine.PineHistoryArchive? = null) {
    data class Context(val source: Any, val instrument: Instrument, val frame: Timeframe, val foreground: Int,
        val background: Int, val replay: String?, val regular: Boolean, val electronic: Boolean, val phone: Boolean = false)
    data class Script(val id: String, val source: String, val inputs: Map<String, String>, val libraries: Map<String, String>)
    data class Worker(val historyLimit: Int = 0, val footprint: Boolean = false, val run: ChartPineRun? = null, val owner: Job? = null)
    data class Snapshot(val context: Context? = null, val workers: Map<Script, Worker> = emptyMap())

    private class Running(val job: Job, val slot: PineSwitchSlot)
    private val jobs = mutableMapOf<Script, Running>()
    private val switches = PineChartSwitches()
    // This belongs to the open chart, independent of transient workers and new market ticks.
    val logsDismissed = androidx.compose.runtime.mutableStateOf(false)
    private var updates: PineChartFeed? = null
    private var currentScripts = emptyList<Script>()
    private val current = MutableStateFlow(Snapshot())
    val snapshot = current.asStateFlow()

    fun clear() = stop(null, emptyList())

    private fun stop(next: Context?, scripts: List<Script>) {
        val prior = current.value.context
        // TradingChart recreates the (feed/account, history revision, calendar revision) key on composition.
        val switching = prior != null && next != null && prior.source == next.source &&
            prior.replay == null && next.replay == null && prior.phone == next.phone &&
            prior.regular == next.regular && prior.electronic == next.electronic &&
            prior.foreground == next.foreground && prior.background == next.background &&
            (prior.instrument.symbol != next.instrument.symbol || prior.frame != next.frame)
        if (!switching) switches.clear()
        for ((script, running) in jobs) {
            running.job.cancel()
            if (switching && script in scripts) switches.save(checkNotNull(prior), checkNotNull(next), script, running.slot)
        }
        jobs.clear()
        updates?.clear()
        updates = null
        currentScripts = emptyList()
        current.value = Snapshot()
    }

    fun submit(context: Context, scripts: List<Script>, active: Set<String>, input: ChartPineInput, pressed: Boolean = false) {
        if (scripts.isEmpty()) {
            if (updates != null) clear()
            return
        }
        if (current.value.context != context) {
            stop(context, scripts)
            current.value = Snapshot(context)
        }
        val feed = updates ?: PineChartFeed(scope, market.prepare(input, null)).also { updates = it }
        if (currentScripts != scripts) {
            switches.keep(scripts)
            val removed = jobs.keys - scripts.toSet()
            if (removed.isNotEmpty()) {
                removed.forEach { jobs.remove(it)?.job?.cancel() }
                current.update { it.copy(workers = it.workers - removed) }
            }
            currentScripts = scripts
        }
        val previous = feed.value
        // Replay always uses the data up to its current clock, including after a restart.
        val incoming = if (context.replay != null) input else input.copy(
            feeds = retainPendingFeeds(input.feeds, previous.feeds),
            crossFeeds = retainPendingFeeds(input.crossFeeds, previous.crossFeeds),
            warmup = input.warmup.ifEmpty { previous.warmup },
        )
        feed.submit(market.prepare(incoming, previous), pressed)
        // Visibility gates the first start only. Keep existing jobs and subscriptions alive when hidden.
        for (script in scripts) {
            if (script.id !in active || script in jobs) continue
            val slot = switches.take(context, script)
            val job = scope.launch(start = CoroutineStart.LAZY) { run(context, script, feed, coroutineContext[Job]!!, slot) }
            jobs[script] = Running(job, slot)
            current.update { it.copy(workers = it.workers + (script to Worker(owner = job))) }
            job.start()
        }
    }

    private suspend fun run(context: Context, definition: Script, feed: PineChartFeed, job: Job, slot: PineSwitchSlot) {
        fun publish(worker: Worker) {
            // Workers can finish together. Update their entries without replacing each other's results.
            current.update { snapshot ->
                if (snapshot.workers[definition]?.owner !== job) snapshot
                else snapshot.copy(workers = snapshot.workers + (definition to worker.copy(owner = job)))
            }
        }
        val id = try { licensedId(definition.source) } catch (bad: PineException) {
            publish(Worker(run = ChartPineRun(error = bad.message)))
            return
        }
        if (id == null) {
            evaluate(context, definition, feed, job, null, { true }, ::publish, slot)
            return
        }
        // Renewal runs outside Pine worker slots. Expiry must also clear a paused chart.
        coroutineScope {
            while (isActive) {
                val gate = activePineLicenses.value
                val code = try { gate?.resolve(id) } catch (_: PineException) { null }
                if (gate == null || code == null) {
                    publish(Worker(run = ChartPineRun(error = "请登录社区并确认指标授权")))
                    delay(60_000)
                    continue
                }
                fun licensed() = activePineLicenses.value === gate && gate.valid(id, code)
                val rendering = launch {
                    evaluate(context, definition, feed, coroutineContext[Job]!!, code, ::licensed, ::publish)
                }
                val renewal = launch {
                    while (licensed()) {
                        delay(30_000)
                        if (!licensed()) break
                        try { gate.resolve(id) } catch (_: PineException) { break }
                    }
                }
                while (licensed()) delay(1000)
                renewal.cancel()
                rendering.cancelAndJoin()
                publish(Worker(run = ChartPineRun(error = "社区指标授权已失效")))
                delay(1000)
            }
        }
    }

    private suspend fun evaluate(context: Context, definition: Script, feed: PineChartFeed,
        job: Job, licensedCode: PineScript?, authorized: () -> Boolean, publish: (Worker) -> Unit,
        slot: PineSwitchSlot? = null) {
        // Licensed scripts never have a switch slot. They must resolve their authorization anew.
        val restored = slot?.withdraw()
        var validating = restored != null
        val interpreter = try {
            restored ?: pineWorkers.execute {
                val script = licensedCode ?: pineCompileCache.compile(definition.source, definition.libraries)
                PineChartSession(script, context, definition)
            }
        } catch (error: PineException) {
            publish(Worker(run = ChartPineRun(error = if (licensedCode == null) error.message else "社区指标运行失败")))
            return
        }
        interpreter.bind(job)
        val session = interpreter.session
        val title = interpreter.title
        val limit = session.historyLimit
        val targetCache = pineWorkers.chartCache(context.phone, session.usesTargets, job)
        if (licensedCode == null && session.usesTargets && context.replay == null) {
            targetCache.history = historyArchive?.forChart(definition.source, definition.libraries)
        }
        val worker = Worker(limit, session.usesFootprint)
        var firstNanos: Long? = null
        var latestNanos: Long? = null
        var previousResult: PineResult? = null
        val timings = PineRunWindow()
        var statistics: PineRunStatistics? = null
        publish(worker.copy(run = ChartPineRun(title = title, pending = "正在计算历史数据")))
        feed.inputs.map { it.copy(chart = session.chartContext(it.chart)) }.distinctUntilChanged().collect { input ->
            if (!authorized()) return@collect
            slot?.withdraw()
            job.ensureActive()
            if (validating && input.bars.isEmpty()) {
                slot?.release(interpreter)
                publish(worker.copy(run = ChartPineRun(title = title, pending = "等待行情")))
                return@collect
            }
            val submitted = TimeSource.Monotonic.markNow()
            val next = pineWorkers.execute {
                if (input.bars.isEmpty()) targetCache.clear()
                val history = if (limit <= MAX_PINE_BARS) input.bars else market.history(input, limit)
                pineWorkers.schedule(maxOf(minOf(history.size, limit), session.evaluatedBars.size),
                    session.hasManyDeclarations, input.live && session.sameLiveWindow(history)) {
                    val security = PineSecurityContext(input.feeds, context.regular, context.electronic, context.replay != null, input.clock,
                        input.replayPartialFrames, input.unavailable, instruments = input.crossInstruments,
                        crossFeeds = input.crossFeeds, crossUnavailable = input.crossUnavailable, footprintTape = input.tape,
                        targetCache = targetCache, replayCrossPartialFrames = input.replayCrossPartialFrames,
                        chartBarCap = if (context.phone) PHONE_PINE_BARS else Int.MAX_VALUE)
                    val metrics = PineExecutionMetrics()
                    security.executionMetrics = metrics
                    fun outcome(result: PineResult? = null, message: String? = null, pending: String? = null) =
                        ChartPineRun(result, message, session.evaluatedBars, security.requested.toSet(), security.crossRequested.toSet(),
                            title, pending, firstNanos, latestNanos, statistics)
                    try {
                        // Measure only the interpreter update, never worker queuing, feed waits or rendering.
                        val waitNanos = submitted.elapsedNow().inWholeNanoseconds
                        val before = pineAllocatedBytes()
                        val start = TimeSource.Monotonic.markNow()
                        if (validating) {
                            validating = false
                            if (interpreter.calendarMatches && session.matchesSwitch(history, input.live, input.confirmed, input.chart))
                                metrics.reason = "切换后复用历史"
                            else session.update(emptyList(), realtime = false, lastConfirmed = true)
                        }
                        val result = session.update(history, input.live, input.confirmed, security, chart = input.chart)
                        val nanos = start.elapsedNow().inWholeNanoseconds
                        if (result != null && result !== previousResult) {
                            if (firstNanos == null) firstNanos = nanos
                            latestNanos = nanos
                            val bytes = before?.let { initial -> pineAllocatedBytes()?.minus(initial)?.takeIf { it >= 0 } }
                            metrics.estimatedBytes = targetCache.estimatedBytes
                            metrics.cacheSize = targetCache.size
                            metrics.delayedHits = targetCache.delayedHits
                            metrics.resumed = targetCache.resumed
                            metrics.cacheMiss = targetCache.lastMiss
                            if (metrics.historyHits > 0) metrics.reason += " · 复用本地历史 ${metrics.historyHits} 项"
                            statistics = timings.record(nanos, waitNanos, bytes, metrics,
                                targetCache.hits, targetCache.misses, targetCache.evictions)
                        }
                        previousResult = result
                        outcome(result, pending = if (result == null) "等待行情" else null)
                    } catch (pending: PineSecurityPending) {
                        val symbol = pending.symbol?.let { "${com.unitrading.chart.pine.pineSessionFeed(it)?.symbol ?: it} " }.orEmpty()
                        outcome(pending = "正在读取 $symbol${pending.frame.label} 跨周期数据")
                    } catch (failure: PineException) {
                        outcome(message = if (licensedCode == null) failure.message else "社区指标运行失败")
                    }
                }
            }
            if (next.result != null) slot?.release(interpreter)
            // A newer viewport may have been dispatched while a long replay was running.
            if (authorized() && session.chartContext(feed.value.chart) == input.chart)
                publish(worker.copy(run = if (licensedCode == null) next else
                    next.copy(result = next.result?.copy(logs = emptyList()))))
        }
    }
}

private fun <K> retainPendingFeeds(incoming: Map<K, List<Candle>>, previous: Map<K, List<Candle>>): Map<K, List<Candle>> =
    if (incoming.values.none { it.isEmpty() }) incoming
    else incoming.mapValues { (key, bars) -> bars.ifEmpty { previous[key].orEmpty() } }

@Composable
internal fun rememberChartPine(
    marketDataSource: Any, instrument: Instrument, timeframe: Timeframe, settings: List<IndicatorConfig>, activeIds: Set<String>,
    candles: List<Candle>,
    chartForeground: Int, chartBackground: Int, lastBarConfirmed: Boolean, realtime: Boolean, sessionKey: String?,
    securityFeeds: Map<Timeframe, List<Candle>> = emptyMap(), regular: Boolean = false, electronic: Boolean = false,
    asOf: Long? = null, replayPartialFrames: Set<Timeframe> = emptySet(), unavailable: Map<Timeframe, String> = emptyMap(),
    onRequests: ((Set<Timeframe>) -> Unit)? = null,
    crossInstruments: List<Instrument> = emptyList(), crossFeeds: Map<Pair<String, Timeframe>, List<Candle>> = emptyMap(),
    crossUnavailable: Map<Pair<String, Timeframe>, String> = emptyMap(), onCrossRequests: ((Set<Pair<String, Timeframe>>) -> Unit)? = null,
    warmup: List<Candle> = emptyList(), onWarmupRequest: ((Int) -> Unit)? = null,
    footprintTape: OrderFlowSnapshot? = null, onFootprintRequest: ((Boolean) -> Unit)? = null,
    libraries: Map<String, String> = emptyMap(),
    replayCrossPartialFrames: Set<Pair<String, Timeframe>> = emptySet(),
    chartContext: PineChartContext = PineChartContext.wholeFeed(candles),
    phone: Boolean = false, pressed: Boolean = false,
): Map<String, ChartPineRun> {
    val context = ChartPineState.Context(marketDataSource, instrument, timeframe, chartForeground, chartBackground, sessionKey, regular, electronic, phone)
    val indicators = remember(settings) { settings.filter { it.kind == IndicatorKind.PINE } }
    val sources = remember(indicators) { indicators.mapNotNull { it.pineSource }.filter { "import" in it }.toSet() }
    // Resolve imports off the UI thread. An unrelated installation keeps the same running worker
    // even while another indicator is waiting for its changed dependency graph.
    val imports by produceState<Map<String, PineChartLibraries>>(emptyMap(), sources, libraries) {
        val known = value
        value = if (sources.isEmpty()) emptyMap() else pineWorkers.execute {
            sources.associateWith { source ->
                known[source]?.takeIf { it.matches(libraries) } ?: pineCompileCache.chartLibraries(source, libraries)
            }
        }
    }
    val scripts = remember(indicators, libraries, imports) { indicators.mapNotNull { config ->
        val source = config.pineSource ?: DEFAULT_PINE_SOURCE
        val selected = if (source !in sources) emptyMap() else
            imports[source]?.takeIf { it.matches(libraries) }?.selected ?: return@mapNotNull null
        ChartPineState.Script(config.id, source, config.pineInputs, selected)
    } }
    val input = ChartPineInput(candles, lastBarConfirmed, realtime, securityFeeds, asOf, replayPartialFrames, unavailable,
        crossInstruments, crossFeeds, crossUnavailable, warmup, footprintTape, replayCrossPartialFrames, chartContext)
    val localScope = rememberCoroutineScope()
    val state = LocalChartPineState.current ?: remember(localScope) { ChartPineState(localScope) }
    val snapshot by state.snapshot.collectAsState()
    // Returning to an open tab must not cancel workers or drop subscriptions during initial resolution.
    val resolving = sources.isNotEmpty() && imports.isEmpty()
    if (!resolving) SideEffect { state.submit(context, scripts, activeIds, input, pressed) }
    val reportRequests by rememberUpdatedState(onRequests)
    val reportCrossRequests by rememberUpdatedState(onCrossRequests)
    val reportWarmup by rememberUpdatedState(onWarmupRequest)
    val reportFootprint by rememberUpdatedState(onFootprintRequest)
    val workers = if (snapshot.context == context) scripts.mapNotNull { script -> snapshot.workers[script]?.let { script.id to it } }
        else emptyList()
    val runs = workers.mapNotNull { (id, worker) -> worker.run?.let { id to it } }.toMap()
    val requests = runs.values.flatMap { it.requests }.toSet()
    val crossRequests = runs.values.flatMap { it.crossRequests }.toSet()
    val historyLimit = workers.maxOfOrNull { it.second.historyLimit } ?: 0
    val needsFootprint = workers.any { it.second.footprint }
    if (!resolving) LaunchedEffect(requests, crossRequests, historyLimit, needsFootprint) {
        reportRequests?.invoke(requests)
        reportCrossRequests?.invoke(crossRequests)
        reportWarmup?.invoke(historyLimit.takeIf { it > MAX_PINE_BARS } ?: 0)
        reportFootprint?.invoke(needsFootprint)
    }
    return runs
}

/** A quote/replay timestamp before the candle end cannot confirm that the current bar has closed. */
internal fun pineLastBarConfirmed(
    last: Candle?, timeframe: Timeframe, timestamp: Long?, liveExpected: Boolean,
    instrument: Instrument? = null, regular: Boolean = false, electronic: Boolean = false,
): Boolean {
    if (last == null) return true
    if (timestamp == null) return !liveExpected
    val duration = timeframe.millis
    if (duration <= 0 || last.timeMs > Long.MAX_VALUE - duration) return false
    val end = instrument?.let { pineSecurityWindow(last, timeframe, it, regular, electronic).end } ?: last.timeMs + duration
    return end != Long.MAX_VALUE && timestamp >= end
}

/** Align a completed replay with the current chart by time, not the old size. A new prepend/roll can shift indices. */
internal fun pineSampleOffset(sample: List<Candle>, current: List<Candle>): Int? {
    if (sample.isEmpty() || current.isEmpty()) return null
    if (sample === current) return 0
    if (sample is PineBarSnapshot) sample.displayOffset(current)?.let { return it }
    val relative = if (sample.first().timeMs >= current.first().timeMs) {
        current.binarySearchBy(sample.first().timeMs) { it.timeMs }.takeIf { it >= 0 } ?: return null
    } else {
        val head = sample.binarySearchBy(current.first().timeMs) { it.timeMs }.takeIf { it >= 0 } ?: return null
        -head
    }
    val start = maxOf(0, -relative)
    val end = minOf(sample.size, current.size - relative)
    if (end <= start) return null
    for (index in start until end) if (sample[index].timeMs != current[index + relative].timeMs) return null
    return relative
}

internal class ChartPinePanel(val result: PineResult, val offset: Int) {
    val title: String get() = result.title
    val independentScale: Boolean get() = result.priceScale == PinePriceScale.NONE

    fun independentY(bounds: ClosedFloatingPointRange<Double>?, top: Float, bottom: Float): (Double) -> Float {
        if (bounds == null) return { Float.NaN }
        val low = bounds.start / 2
        val span = bounds.endInclusive / 2 - low
        val pad = (bottom - top) * .05f
        return if (span > 0) { value -> bottom - pad - ((value / 2 - low) / span).toFloat() * (bottom - top - 2 * pad) }
            else { value -> if (value.isFinite()) (top + bottom) / 2 else Float.NaN }
    }
    fun local(range: IntRange): IntRange = if (range.isEmpty()) IntRange.EMPTY else (range.first - offset)..(range.last - offset)
    fun readout(index: Int, instrument: Instrument): IndicatorReadout {
        fun hex(color: Int?) = color?.takeIf { it ushr 24 != 0 }
            ?.let { "#" + (it and 0xFFFFFF).toString(16).padStart(6, '0') }.orEmpty()
        val lines = result.plots.asSequence().filter { it.statusLine }.map { plot ->
            val dataIndex = index - offset - plot.offset
            val value = plot.samples[dataIndex]
            formatPineResultValue(value, result, instrument, plot) to hex(plot.colorAt(dataIndex))
        }
        val bars = result.candlePlots.asSequence().filter { it.statusLine }.flatMap { bar ->
            val dataIndex = index - offset
            sequenceOf(bar.samples.open(dataIndex), bar.samples.high(dataIndex),
                bar.samples.low(dataIndex), bar.samples.close(dataIndex)).map { value ->
                formatPineResultValue(value, result, instrument, valueFormat = bar.valueFormat, valuePrecision = bar.precision) to
                    hex(bar.colorAt(dataIndex))
            }
        }
        return IndicatorReadout(title, (lines + bars).take(6).toList())
    }

    fun candleColor(index: Int): Color? = result.barColorSamples[index - offset]?.takeIf { it ushr 24 != 0 }?.let(::Color)

    fun bounds(range: IntRange, slots: IntRange, candles: List<Candle>, periodMs: Long): ClosedFloatingPointRange<Double>? =
        pineValueBounds(result, local(range), local(slots), candles, periodMs, barOrigin = offset)
}

/** Pine may draw arbitrary numbers, but those numbers must not flatten the candles on the order-entry price axis. */
internal fun pineOverlayScaleValues(
    panels: List<ChartPinePanel>, range: IntRange, slots: IntRange, candles: List<Candle>, periodMs: Long, factor: Double,
): List<Long> {
    if (panels.isEmpty() || range.isEmpty()) return emptyList()
    val low = range.minOf { candles[it].low }.toDouble()
    val high = range.maxOf { candles[it].high }.toDouble()
    val extension = maxOf(high - low, abs(high) * .001, factor) * 4
    val allowed = maxOf(1.0, low - extension)..minOf(high + extension, (Long.MAX_VALUE / 4).toDouble())
    return buildList {
        for (panel in panels) {
            if (panel.independentScale) continue
            val bounds = panel.bounds(range, slots, candles, periodMs) ?: continue
            for (value in listOf(bounds.start, bounds.endInclusive)) {
                pinePriceUnits(value, factor)?.takeIf { it.toDouble() in allowed }?.let(::add)
            }
        }
    }
}

/** Style the chart copy only. Alerts, numerical results and the realtime worker keep the original series. */
internal fun PineResult.withOutputStyles(styles: Map<Int, PineOutputStyle>): PineResult {
    if (styles.isEmpty()) return this
    fun PineOutputStyle.stroke(default: PineStroke) = when (pattern) {
        IndicatorLinePattern.SOLID -> PineStroke.SOLID
        IndicatorLinePattern.DASHED -> PineStroke.DASHED
        IndicatorLinePattern.DOTTED -> PineStroke.DOTTED
        null -> default
    }
    val lines = styles[PINE_LINES_STYLE]
    val boxes = styles[PINE_BOXES_STYLE]
    return copy(
        drawings = if (lines == null && boxes == null) drawings else drawings.map { item ->
            when {
                item is PineDrawing.Line && lines != null -> item.copy(color = item.color?.withPineRgb(lines.rgb, lines.opacity),
                    width = lines.width?.toFloat() ?: item.width, pattern = lines.stroke(item.pattern))
                item is PineDrawing.Polyline && lines != null -> item.copy(color = item.color?.withPineRgb(lines.rgb, lines.opacity),
                    width = lines.width?.toFloat() ?: item.width, pattern = lines.stroke(item.pattern))
                item is PineDrawing.Box && boxes != null -> item.copy(border = item.border?.withPineRgb(boxes.rgb, boxes.opacity),
                    borderWidth = boxes.width?.toFloat() ?: item.borderWidth, borderPattern = boxes.stroke(item.borderPattern))
                else -> item
            }
        },
        candlePlots = candlePlots.map { bar ->
            val style = styles[bar.id] ?: return@map bar
            if (!bar.editable || !bar.displayed) bar else bar.copy(overrideRgb = style.rgb, overrideOpacity = style.opacity, strokeWidth = style.width?.toFloat())
        },
        plots = plots.map { plot ->
            val style = styles[plot.id] ?: return@map plot
            if (!plot.editable || !plot.displayed) return@map plot
            plot.copy(overrideRgb = style.rgb, overrideOpacity = style.opacity, width = style.width?.toFloat() ?: plot.width,
                columnFraction = style.width?.let { it / 5f } ?: plot.columnFraction, pattern = style.stroke(plot.pattern))
        },
        levels = levels.map { level ->
            val style = styles[level.id] ?: return@map level
            if (!level.editable || !level.displayed) return@map level
            level.copy(color = level.color?.withPineRgb(style.rgb, style.opacity), width = style.width?.toFloat() ?: level.width,
                pattern = style.stroke(level.pattern))
        },
    )
}

/** Preserve the configured indicator order while routing force_overlay drawings out of their owner's pane. */
internal fun mergeChartIndicators(
    configs: List<IndicatorConfig>, builtins: List<ComputedIndicator>, runs: Map<String, ChartPineRun>, candles: List<Candle>,
): List<ComputedIndicator> {
    if (runs.isEmpty()) return builtins
    val native = builtins.associateBy { it.config.id }
    fun PineResult.forPane(onPrice: Boolean) = copy(
        overlay = onPrice,
        plots = plots.filter { it.onPrice == onPrice }, levels = levels.filter { it.onPrice == onPrice },
        fills = fills.filter { it.onPrice == onPrice }, marks = marks.filter { it.onPrice == onPrice },
        candlePlots = candlePlots.filter { it.onPrice == onPrice },
        drawings = drawings.filter { it.onPrice == onPrice },
        backgroundSamples = if (onPrice) priceBackgroundSamples else backgroundSamples,
        barColorSamples = if (onPrice) barColorSamples else PineColorSamples(0),
    )
    return buildList {
        for (config in configs) {
            val builtin = native[config.id]
            if (builtin != null) {
                add(builtin)
                continue
            }
            val run = runs[config.id] ?: continue
            val result = run.result?.withOutputStyles(config.pineStyles) ?: continue
            val runOffset = pineSampleOffset(run.candles, candles) ?: continue
            if (!result.overlay) add(ComputedIndicator(config, emptyList(), ChartPinePanel(result.forPane(false), runOffset)))
            val price = result.forPane(true)
            if (result.overlay || price.plots.isNotEmpty() || price.levels.isNotEmpty() || price.fills.isNotEmpty() || price.candlePlots.isNotEmpty() || price.marks.isNotEmpty() ||
                price.drawings.isNotEmpty() || price.backgroundSamples.hasColor || price.barColorSamples.hasColor) {
                add(ComputedIndicator(config, emptyList(), ChartPinePanel(price, runOffset)))
            }
        }
    }
}

internal fun formatPineNumber(value: Double): String = when {
    !value.isFinite() -> "—"
    abs(value) >= 1e12 || value != 0.0 && abs(value) < 0.0001 -> value.toString()
    else -> formatFixed((value * 10_000).roundToLong(), 4).trimEnd('0').trimEnd('.')
}

private fun formatPinePrice(value: Double, instrument: Instrument): String =
    pinePriceUnits(value, pinePriceFactor(instrument))?.let(instrument::formatPrice) ?: "—"

internal fun formatPineResultValue(value: Double, result: PineResult, instrument: Instrument, plot: PinePlot? = null,
    valueFormat: String? = plot?.valueFormat, valuePrecision: Int? = plot?.precision): String {
    if (!value.isFinite()) return "—"
    val format = valueFormat ?: result.valueFormat
    val precision = valuePrecision ?: result.precision
    fun fixed(number: Double, digits: Int): String {
        val factor = 10.0.pow(digits.toDouble())
        val scaled = number * factor
        if (!scaled.isFinite() || abs(scaled) >= Long.MAX_VALUE.toDouble()) return number.toString()
        val rounded = scaled.roundToLong()
        val sign = if (rounded < 0) "-" else ""
        val raw = rounded.toString().removePrefix("-").padStart(digits + 1, '0')
        return if (digits == 0) sign + raw else sign + raw.dropLast(digits) + "." + raw.takeLast(digits)
    }
    if (format == "volume") {
        val magnitude = abs(value)
        val (divisor, suffix) = when {
            magnitude >= 1e12 -> 1e12 to "T"
            magnitude >= 1e9 -> 1e9 to "B"
            magnitude >= 1e6 -> 1e6 to "M"
            magnitude >= 1e3 -> 1e3 to "K"
            else -> 1.0 to ""
        }
        return fixed(value / divisor, precision ?: 2) + suffix
    }
    val formatted = when {
        precision != null -> fixed(value, precision)
        format == "price" || result.overlay && format == "inherit" -> formatPinePrice(value, instrument)
        else -> formatPineNumber(value)
    }
    return formatted + if (format == "percent") "%" else ""
}

internal fun pinePriceUnits(value: Double, factor: Double): Long? = (value * factor)
    .takeIf { it.isFinite() && abs(it) < Long.MAX_VALUE.toDouble() }?.roundToLong()

internal fun paddedPineRange(raw: ClosedFloatingPointRange<Double>?): ClosedFloatingPointRange<Double> {
    if (raw == null) return -1.0..1.0
    val (low, high) = raw.start to raw.endInclusive
    val halfSpan = high / 2 - low / 2
    val padding = maxOf(halfSpan * .12, maxOf(abs(low), abs(high)) * 1e-9, if (halfSpan == 0.0) .01 else 1e-12)
    return (low - padding).coerceAtLeast(-Double.MAX_VALUE)..(high + padding).coerceAtMost(Double.MAX_VALUE)
}
