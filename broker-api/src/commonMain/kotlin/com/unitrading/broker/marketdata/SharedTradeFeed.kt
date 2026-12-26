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

/** Adapter side of the read-only feed. One instance per broker, one worker per active dated contract. */
class SharedTradeFeed(
    override val provider: MarketProvider,
    private val scope: CoroutineScope,
    private val catalog: StateFlow<BrokerCatalog>,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val hours: (String) -> List<CmeElectronicSession> = { emptyList() },
    private val onDemandChanged: () -> Unit,
) : MarketDataSource {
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
class TradeStream internal constructor(val contract: TradeContract, scope: CoroutineScope) {
    internal var readers = 1
    private val input = Channel<() -> TradePacket>(4096)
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
            for (packet in 0 until 4096) {
                val data = try { decode() } catch (_: IllegalArgumentException) { TradePacket(incomplete = true) }
                trades.addAll(data.trades)
                incomplete = incomplete || data.incomplete
                state = data.status
                if (trades.size >= TAPE_CAPACITY) break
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
                batch
            }
            emit(update)
        }
    }

    internal fun close() {
        input.cancel()
        worker.cancel()
    }
}
