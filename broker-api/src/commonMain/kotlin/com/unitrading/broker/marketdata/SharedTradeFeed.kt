package com.unitrading.broker.marketdata

import com.unitrading.broker.BrokerCatalog
import com.unitrading.broker.CmeElectronicSession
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

interface TapeReplay {
    val replayStatus: StateFlow<TapeReplayStatus?>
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

    private val session = MutableStateFlow<MarketSession?>(null)
    private val registry = MutableStateFlow<Map<String, TradeStream>>(emptyMap())
    private val lock = Mutex()

    /** Called at connection boundaries, including replacement of a socket without changing accounts. */
    fun connected(connection: MarketSession = MarketSession(provider)) {
        require(connection.provider == provider)
        session.value = connection
    }
    fun disconnected() { session.value = null }

    fun requested(): Map<String, TradeStream> = registry.value.filterValues { it.contract.session === session.value }

    fun current(symbol: String): TradeStream? =
        registry.value[symbol]?.takeIf { it.contract.session === session.value }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun trades(symbol: String): Flow<TradeBatch> {
        require(symbol.isNotBlank())
        return combine(session, catalog) { connection, book ->
            val dated = book.instruments.firstOrNull { it.symbol == symbol }?.executionSymbol
            val instrument = book.instruments.firstOrNull { it.symbol == dated && !it.isContinuous && it.tickSize > 0 }
            connection to instrument
        }.distinctUntilChanged().flatMapLatest { (connection, instrument) ->
            when {
                connection == null -> flowOf(TradeBatch(null, TapeStatus.DISCONNECTED))
                instrument == null -> flowOf(TradeBatch(null, TapeStatus.WAITING_FOR_CONTRACT))
                else -> days(instrument).flatMapLatest { day ->
                    if (day == null) flowOf(TradeBatch(null, TapeStatus.CLOSED))
                    else observe(TradeContract(connection, instrument, day))
                }.buffer(0)
            }
        }.buffer(0)
    }

    /** Switch even without a price update. The broker clock may also jump after sleep or a clock correction. */
    private fun days(instrument: Instrument) = flow {
        while (currentCoroutineContext().isActive) {
            val at = now()
            val day = tapeTradingDay(instrument, at, hours(instrument.symbol))
            emit(day)
            val boundary = day?.closeMs?.takeIf { it > at }?.minus(at) ?: Long.MAX_VALUE
            delay(minOf(boundary, 1_000L - at.mod(1_000L)))
        }
    }.distinctUntilChanged()

    private fun observe(key: TradeContract): Flow<TradeBatch> = flow {
        val name = key.instrument.symbol
        val stream = lock.withLock {
            if (key.session !== session.value) return@flow
            val existing = registry.value[name]
            if (existing?.contract == key) {
                existing.readers++
                existing
            } else {
                val fresh = TradeStream(key, scope)
                registry.value = registry.value + (name to fresh)
                onDemandChanged()
                fresh
            }
        }
        try {
            stream.updates().collect { if (current(name) === stream) emit(it) }
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    if (--stream.readers == 0) {
                        stream.close()
                        if (registry.value[name] === stream) {
                            registry.value = registry.value - name
                            onDemandChanged()
                        }
                    }
                }
            }
        }
    }
}

data class TradePacket(
    val trades: List<MarketTrade> = emptyList(),
    val incomplete: Boolean = false,
    val status: TapeStatus = TapeStatus.LIVE,
)

/** Socket callbacks only enqueue. Parsing, sorting, snapshot copies and all analysis run outside broker locks. */
class TradeStream internal constructor(val contract: TradeContract, scope: CoroutineScope) : TapeReplay {
    private companion object { const val QUEUE_SIZE = 4096 }

    private val replay = MutableStateFlow<TapeReplayStatus?>(null)
    override val replayStatus = replay.asStateFlow()
    private val retry = Channel<Unit>(1)
    private var historyGap = false

    internal var readers = 1
    private val input = Channel<() -> TradePacket>(QUEUE_SIZE)
    private val overflow = MutableStateFlow(false)
    private val window = TradeWindow(contract, capacity = null)
    private val lock = Mutex()
    private val revision = MutableStateFlow(0L)
    private var last = window.snapshot()

    private val worker = scope.launch {
        for (first in input) {
            delay(75)
            val trades = mutableListOf<MarketTrade>()
            var incomplete = overflow.compareAndSet(true, false)
            var state = TapeStatus.LIVE
            var decode = first
            for (packet in 0 until QUEUE_SIZE) {
                val data = try { decode() } catch (_: IllegalArgumentException) { TradePacket(incomplete = true) }
                trades.addAll(data.trades)
                incomplete = incomplete || data.incomplete
                state = data.status
                // Do not take one more packet if this turn has no iteration left to decode it.
                if (trades.size >= TAPE_CAPACITY || packet == QUEUE_SIZE - 1) break
                decode = input.tryReceive().getOrNull() ?: break
            }
            // A provider can send one historical packet larger than the normal publication batch.
            // Bound each write without discarding any prints or holding the lock between batches.
            var offset = 0
            do {
                if (offset != 0) delay(75)
                val end = offset + minOf(TAPE_CAPACITY, trades.size - offset)
                lock.withLock {
                    window.accept(trades.subList(offset, end), state, incomplete)?.let {
                        last = it
                        revision.value++
                    }
                }
                offset = end
            } while (offset < trades.size)
        }
    }

    fun offer(decode: () -> TradePacket) {
        if (!input.trySend(decode).isSuccess) overflow.value = true
    }

    /** A historical page is not disposable. Suspend the replay producer, never the ticker. */
    suspend fun sendHistory(decode: () -> TradePacket) {
        input.send(decode)
    }

    suspend fun historyState(status: TapeReplayStatus) {
        lock.withLock {
            val missing = status.canRetry || (historyGap && status != TapeReplayStatus.FINISHED)
            if (missing != historyGap) {
                historyGap = missing
                // A status-only publication must never emit the preceding page twice.
                last = last.copy(reset = false, added = emptyList(), removed = emptyList())
                revision.value++
            }
            replay.value = status
        }
    }

    override fun retryReplay() {
        val failed = replay.value?.takeIf { it.canRetry } ?: return
        if (replay.compareAndSet(failed, TapeReplayStatus.RETRYING)) retry.trySend(Unit)
    }

    /** One coroutine owns the cursor. Closing the last view releases a suspended retry. */
    suspend fun awaitReplayRetry(): Boolean = retry.receiveCatching().isSuccess

    fun unavailable() = offer { TradePacket(status = TapeStatus.UNAVAILABLE) }

    internal fun updates(): Flow<TradeBatch> = flow {
        var seen = -1L
        revision.collect {
            val update = lock.withLock {
                val current = revision.value
                if (current == seen) return@collect
                // A slow or new consumer must receive a fresh window, never a delta with a missing predecessor.
                val batch = if (seen >= 0 && current == seen + 1) last else window.snapshot()
                seen = current
                if (historyGap) batch.copy(gap = true) else batch
            }
            emit(update)
        }
    }

    internal fun close() {
        retry.close()
        input.cancel()
        worker.cancel()
    }
}
