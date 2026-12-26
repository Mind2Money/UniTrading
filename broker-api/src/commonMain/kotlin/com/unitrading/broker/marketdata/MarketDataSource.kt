package com.unitrading.broker.marketdata

import com.unitrading.broker.CmeElectronicSession
import com.unitrading.broker.Instrument
import com.unitrading.broker.MarketTrade
import kotlinx.coroutines.flow.Flow

const val TAPE_CAPACITY = 20_000

enum class MarketProvider { RITHMIC, TRADOVATE }

/** Identity changes even when the same provider reconnects to the same contract. */
class MarketSession(val provider: MarketProvider)

/** Prices use the dated instrument's fixed-point scale. No account or order identifiers. */
data class TradeContract(
    val session: MarketSession,
    val instrument: Instrument,
    val tradingDay: CmeElectronicSession,
)

/** Per-stream sequence distinguishes genuine identical prints when the exchange supplies no ID. */
data class TapePrint(val sequence: Long, val trade: MarketTrade)

enum class TapeStatus { DISCONNECTED, CLOSED, WAITING_FOR_CONTRACT, SUBSCRIBING, LIVE, UNAVAILABLE }

/**
 * One atomic change. On reset discard prior state first, otherwise subtract removed and add added.
 * A gap indicates incomplete data (e.g. an invalid packet), distinct from normal rolling eviction.
 */
data class TradeBatch(
    val contract: TradeContract?,
    val status: TapeStatus,
    val reset: Boolean = true,
    val added: List<TapePrint> = emptyList(),
    val removed: List<TapePrint> = emptyList(),
    val truncated: Boolean = false,
    val gap: Boolean = false,
)

interface MarketDataSource {
    val provider: MarketProvider
    /** Cold, reference-counted. An unresolved continuous symbol never falls back to its previous month. */
    fun trades(symbol: String): Flow<TradeBatch>
}
