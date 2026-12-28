package com.unitrading.broker.marketdata

import com.unitrading.broker.BrokerCatalog
import com.unitrading.broker.CmeElectronicSession
import com.unitrading.broker.CmeTradingCalendars
import com.unitrading.broker.Instrument
import com.unitrading.broker.MarketTrade
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/** Optional, session-bound history state. It is independent of the live ticker status. */
enum class TapeReplayStatus(val canRetry: Boolean = false) {
    LOADING, RETRYING, FINISHED, EMPTY(true), REJECTED(true), TIMEOUT(true), INVALID(true), FAILED(true)
}

/** Latest confirmed slice. This status never drives chart calculations. */
data class TapeReplayProgress(val fromMs: Long, val trades: Long)

interface TapeReplay {
    val replayStatus: StateFlow<TapeReplayStatus?>
    val replayProgress: StateFlow<TapeReplayProgress?>? get() = null
    fun retryReplay()
}

interface TapeReplaySource {
    fun replayFor(contract: TradeContract): TapeReplay?
}

/** Adapter side of the read-only feed. One instance per broker, one worker per active dated contract. */
class SharedTradeFeed(
    override val provider: MarketProvider,
    private val scope: CoroutineScope,
    private val catalog: StateFlow<BrokerCatalog>,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val hours: (String) -> List<CmeElectronicSession> = { emptyList() },
    private val onDemandChanged: () -> Unit,
) : MarketDataSource, TapeReplaySource {
    override fun replayFor(contract: TradeContract): TapeReplay? =
        current(contract.instrument.symbol)?.takeIf { it.contract == contract }

    private var diskRoute: String? = null

    /** Enabled by the order-flow view before its first subscription. */
    fun persistTape(route: String): SharedTradeFeed = apply {
        diskRoute = route
        scope.launch(Dispatchers.Default) {
            try { platformTapeArchive(route)?.purge(now()) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Best-effort local cache. */ }
        }
    }

    private val session = MutableStateFlow<MarketSession?>(null)
    private val registry = MutableStateFlow<Map<String, TradeStream>>(emptyMap())
    private val lock = Mutex()

    // Owned by this broker instance. No ticker stays subscribed for an idle contract.
    // Transfer the complete window on close/open instead of copying a full trading day.
    private val idle = mutableMapOf<String, TradeWindow>()
    private var cleanup: Job? = null

    private fun retain(window: TradeWindow) {
        val instrument = window.contract.instrument
        if (window.intervals != tapeTradingIntervals(instrument, now(), hours(instrument.symbol))) return
        idle[instrument.symbol] = window
        if (cleanup != null) return
        cleanup = scope.launch {
            while (isActive) {
                delay(1_000)
                lock.withLock {
                    val at = now()
                    idle.entries.removeAll { (name, cached) ->
                        cached.intervals != tapeTradingIntervals(cached.contract.instrument, at, hours(name))
                    }
                    if (idle.isEmpty()) {
                        cleanup = null
                        return@launch
                    }
                }
            }
        }
    }

    /** Called at connection boundaries, including replacement of a socket without changing accounts. */
    fun connected(connection: MarketSession = MarketSession(provider)) {
        require(connection.provider == provider)
        session.value = connection
    }
    fun disconnected() { session.value = null }

    fun requested(): Map<String, TradeStream> = registry.value.filterValues { it.contract.session === session.value }

    fun current(symbol: String): TradeStream? =
        registry.value[symbol]?.takeIf { it.contract.session === session.value }

    override fun trades(symbol: String): Flow<TradeBatch> = observeSymbol(symbol, preview = false)

    /** The chart can display a partial session. Other consumers keep atomic replay semantics. */
    fun chartTrades(symbol: String): Flow<TradeBatch> = observeSymbol(symbol, preview = true)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeSymbol(symbol: String, preview: Boolean): Flow<TradeBatch> {
        require(symbol.isNotBlank())
        return combine(session, catalog) { connection, book ->
            val dated = book.instruments.firstOrNull { it.symbol == symbol }?.executionSymbol
            val instrument = book.instruments.firstOrNull { it.symbol == dated && !it.isContinuous && it.tickSize > 0 }
            connection to instrument
        }.distinctUntilChanged().flatMapLatest { (connection, instrument) ->
            when {
                connection == null -> flowOf(TradeBatch(null, TapeStatus.DISCONNECTED))
                instrument == null -> flowOf(TradeBatch(null, TapeStatus.WAITING_FOR_CONTRACT))
                else -> days(instrument).flatMapLatest { intervals ->
                    val day = intervals.dayBounds()
                    if (day == null) flowOf(TradeBatch(null, TapeStatus.CLOSED))
                    else observe(TradeContract(connection, instrument, day), intervals, preview)
                }.buffer(0)
            }
        }.buffer(0)
    }

    /** Switch even without a price update. The broker clock may also jump after sleep or a clock correction. */
    private fun days(instrument: Instrument) = flow {
        CmeTradingCalendars.awaitInitialCalendar(instrument.symbol, now())
        while (currentCoroutineContext().isActive) {
            val at = now()
            val intervals = tapeTradingIntervals(instrument, at, hours(instrument.symbol))
            emit(intervals)
            val boundary = intervals.lastOrNull()?.closeMs?.takeIf { it > at }?.minus(at) ?: Long.MAX_VALUE
            delay(minOf(boundary, 1_000L - at.mod(1_000L)))
        }
    }.distinctUntilChanged()

    private fun observe(key: TradeContract, intervals: List<CmeElectronicSession>, preview: Boolean): Flow<TradeBatch> = flow {
        var restart = false
        do {
            restart = readContract(key, intervals, preview, restart)
        } while (restart && currentCoroutineContext().isActive)
    }

    private suspend fun FlowCollector<TradeBatch>.readContract(
        key: TradeContract, intervals: List<CmeElectronicSession>, preview: Boolean, restart: Boolean,
    ): Boolean {
        val name = key.instrument.symbol
        val disk = try { diskRoute?.let { platformTapeArchive(it) } } catch (_: Exception) { null }
        // Disk is a cold-start fallback. Re-check the registry after I/O in case another
        // observer opened this contract or the session was replaced in the meantime.
        val needsRead = !restart && disk != null && lock.withLock {
            key.session === session.value && registry.value[name]?.contract != key && idle[name] == null
        }
        val restored = if (!needsRead) null else try {
            disk.restore(key, intervals, now())
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        val stream = lock.withLock {
            if (key.session !== session.value) return false
            val existing = registry.value[name]
            if (existing?.contract == key && existing.historyIntervals == intervals && !existing.invalidated) {
                existing.readers++
                existing
            } else {
                val cached = idle.remove(name)?.takeIf {
                    it.contract.instrument == key.instrument && it.intervals == intervals && it.throughMs <= now()
                }
                val prior = if (restart || existing?.invalidated == true) null else cached ?: restored?.takeIf { it.throughMs <= now() && key.tradingDay.contains(now()) }
                val fresh = TradeStream(key, scope, intervals, prior)
                if (disk != null) fresh.recordTo(disk)
                registry.value = registry.value + (name to fresh)
                onDemandChanged()
                fresh
            }
        }
        try {
            stream.updates(preview).collect { if (current(name) === stream) emit(it) }
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    if (--stream.readers == 0) {
                        val cache = stream.closeAndDetach()
                        if (registry.value[name] === stream) {
                            if (!stream.invalidated && cache != null) retain(cache)
                            registry.value = registry.value - name
                            onDemandChanged()
                        }
                    }
                }
            }
        }
        return stream.invalidated
    }
}

data class TradePacket(
    val trades: List<MarketTrade> = emptyList(),
    val incomplete: Boolean = false,
    val status: TapeStatus = TapeStatus.LIVE,
)

/** Socket callbacks only enqueue. Parsing, sorting, snapshot copies and all analysis run outside broker locks. */
class TradeStream internal constructor(
    val contract: TradeContract,
    private val scope: CoroutineScope,
    val historyIntervals: List<CmeElectronicSession> = listOf(contract.tradingDay),
    cache: TradeWindow? = null,
) : TapeReplay {
    private companion object { const val QUEUE_SIZE = 4096 }

    private sealed interface Input {
        class Packet(val decode: () -> TradePacket) : Input
        class End(val status: TapeReplayStatus) : Input
    }

    /** Inclusive lower bound, shared by all replay pages. Live and history use disjoint ranges. */
    val historyFromMs = cache?.throughMs?.plus(1) ?: contract.tradingDay.openMs
    private val window = cache?.apply { resume(this@TradeStream.contract) }
        ?: TradeWindow(contract, capacity = null, intervals = historyIntervals)
    private val replay = MutableStateFlow(if (cache != null) TapeReplayStatus.LOADING else null)
    override val replayStatus = replay.asStateFlow()
    private val progress = MutableStateFlow<TapeReplayProgress?>(null)
    override val replayProgress = progress.asStateFlow()

    fun reportHistory(fromMs: Long, trades: Long) {
        progress.value = TapeReplayProgress(fromMs, trades)
    }

    private val retry = Channel<Unit>(1)
    private var historyGap = false
    private val receivedHistory = MutableStateFlow(cache != null)

    internal var readers = 1
    private val input = Channel<Input>(QUEUE_SIZE)
    private val overflow = MutableStateFlow(false)
    private val lock = Mutex()
    private val revision = MutableStateFlow(0L)
    private val invalidate = MutableStateFlow(false)
    internal val invalidated get() = invalidate.value

    /** Only the current contract's readers restart. No reconnect or account operation. */
    fun reloadFromOpen() {
        if (invalidate.compareAndSet(false, true)) revision.update { it + 1 }
    }
    private var last = TradeBatch(contract, TapeStatus.SUBSCRIBING)
    private var staged = cache != null
    private var recorder: TapeRecorder? = null
    internal fun recordTo(store: TapeArchive) {
        recorder = TapeRecorder(store, contract, historyIntervals, scope)
    }

    private fun loading(): Boolean = when (replay.value) {
        TapeReplayStatus.LOADING -> true
        // With no history yet, a transient empty response need not hide live prices.
        TapeReplayStatus.RETRYING -> receivedHistory.value
        else -> false
    }

    private fun publishSnapshot() {
        last = window.snapshot()
        staged = false
        revision.value++
    }

    private val worker = scope.launch {
        for (first in input) {
            if (first is Input.End) {
                complete(first.status)
                continue
            }
            // The first update can paint immediately. Coalesce later preview updates so
            // a fast ticker does not re-run the chart and indicators on every print.
            if (!loading() || staged) delay(75)
            val trades = mutableListOf<MarketTrade>()
            var incomplete = overflow.compareAndSet(true, false)
            var state = TapeStatus.LIVE
            var event = first
            var endState: TapeReplayStatus? = null
            for (packet in 0 until QUEUE_SIZE) {
                val next = event
                if (next is Input.End) {
                    endState = next.status
                    break
                }
                val data = try { (next as Input.Packet).decode() } catch (_: IllegalArgumentException) {
                    TradePacket(incomplete = true)
                }
                for (trade in data.trades) if (trade.timeMs >= historyFromMs) trades.add(trade)
                incomplete = incomplete || data.incomplete
                state = data.status
                if (trades.size >= TAPE_CAPACITY || packet == QUEUE_SIZE - 1) break
                event = input.tryReceive().getOrNull() ?: break
            }
            var offset = 0
            do {
                if (offset != 0) delay(75)
                val end = offset + minOf(TAPE_CAPACITY, trades.size - offset)
                lock.withLock {
                    window.accept(trades.subList(offset, end), state, incomplete)?.let {
                        recorder?.let { sink ->
                            if (it.gap || overflow.value) sink.close()
                            else if (replay.value == TapeReplayStatus.FINISHED) sink.append(it.added)
                        }
                        if (staged && !loading()) publishSnapshot()
                        else {
                            if (loading()) staged = true
                            last = it
                            revision.value++
                        }
                    }
                }
                offset = end
            } while (offset < trades.size)
            if (endState != null) complete(endState)
        }
    }

    fun offer(decode: () -> TradePacket) {
        if (!input.trySend(Input.Packet(decode)).isSuccess) overflow.value = true
    }

    /** Begin before registering the ticker so a live callback cannot publish a partial chart. */
    fun expectHistory() { replay.value = TapeReplayStatus.LOADING }

    /** Non-suspending socket callbacks preserve FIFO even while the decoder is busy. */
    private fun enqueue(item: Input) {
        val result = input.trySend(item)
        if (result.isFailure && !result.isClosed) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { input.send(item) }
        }
    }

    fun offerHistory(decode: () -> TradePacket) {
        receivedHistory.value = true
        enqueue(Input.Packet(decode))
    }

    /** A historical page is not disposable. Suspend the replay producer, never the ticker. */
    suspend fun sendHistory(decode: () -> TradePacket) {
        receivedHistory.value = true
        input.send(Input.Packet(decode))
    }

    /** Completion is queued BEHIND the last page, including the final chunk of a large packet. */
    fun finishHistory(status: TapeReplayStatus = TapeReplayStatus.FINISHED) {
        require(status == TapeReplayStatus.FINISHED || status.canRetry)
        enqueue(Input.End(status))
    }

    suspend fun historyState(status: TapeReplayStatus) {
        when (status) {
            TapeReplayStatus.LOADING -> expectHistory()
            TapeReplayStatus.RETRYING -> lock.withLock {
                replay.value = status
                if (staged && !loading()) publishSnapshot()
            }
            else -> input.send(Input.End(status))
        }
    }

    private suspend fun complete(status: TapeReplayStatus) {
        lock.withLock {
            val changed = historyGap != status.canRetry
            historyGap = status.canRetry
            if (staged || changed) publishSnapshot()
            replay.value = status
            if (status == TapeReplayStatus.FINISHED && !overflow.value && window.cacheable) {
                recorder?.start(if (last.reset && last.added.isNotEmpty()) last.added else window.snapshot().added)
            }
        }
    }

    override fun retryReplay() {
        val failed = replay.value?.takeIf { it.canRetry } ?: return
        if (replay.compareAndSet(failed, TapeReplayStatus.RETRYING)) retry.trySend(Unit)
    }

    /** One coroutine owns the cursor. Closing the last view releases a suspended retry. */
    suspend fun awaitReplayRetry(): Boolean = retry.receiveCatching().isSuccess

    fun unavailable() {
        offer { TradePacket(status = TapeStatus.UNAVAILABLE) }
        if (loading()) finishHistory(TapeReplayStatus.FAILED)
    }

    internal fun updates(): Flow<TradeBatch> = updates(preview = false)

    internal fun updates(preview: Boolean): Flow<TradeBatch> = flow {
        var seen = -1L
        revision.takeWhile { !invalidated }.collect {
            val update = lock.withLock {
                val current = revision.value
                if (current == seen) return@collect
                // An initial reset identifies the contract before history arrives. Outside
                // the chart no partial session is published. Finish always emits a full reset.
                if (!preview && staged && seen >= 0) return@collect
                val batch = when {
                    !preview && staged -> TradeBatch(contract, TapeStatus.SUBSCRIBING)
                    preview && staged && seen < 0 -> window.snapshot()
                    last.reset || seen >= 0 && current == seen + 1 -> last
                    else -> window.snapshot()
                }
                seen = current
                if (historyGap) batch.copy(gap = true) else batch
            }
            emit(update)
        }
    }

    internal suspend fun closeAndDetach(): TradeWindow? {
        retry.close()
        input.cancel()
        worker.cancelAndJoin()
        recorder?.close()
        // Never promote an incomplete replay, failed decoder or queue overflow to a cache hit.
        return window.takeIf { replay.value == TapeReplayStatus.FINISHED && !overflow.value && it.cacheable }
    }
}
