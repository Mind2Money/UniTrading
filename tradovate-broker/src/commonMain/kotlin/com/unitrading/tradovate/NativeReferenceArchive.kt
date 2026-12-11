package com.unitrading.tradovate

import com.unitrading.broker.CandleCacheStore
import com.unitrading.broker.DatedFuturesContract
import com.unitrading.broker.FuturesExchangeSession
import com.unitrading.broker.FuturesProductId
import com.unitrading.broker.FuturesReferencePriceType
import com.unitrading.broker.FuturesReferenceQuote
import com.unitrading.broker.FuturesSettlementSource
import com.unitrading.broker.nativeFuturesRule
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val NATIVE_HISTORY_REFERENCE_ARCHIVE = "native-history-reference-archive-v1"
private const val EXCHANGE_SOURCE = "CME-DataMine-Final"
private val revisionPattern = Regex("[A-Za-z0-9._/-]{1,100}")
private val digestPattern = Regex("[0-9a-f]{64}")

internal data class SettlementKey(val exchange: String, val root: String, val year: Int, val month: Int, val date: LocalDate)
internal data class SessionKey(val exchange: String, val root: String, val date: LocalDate)

@Serializable
internal data class ArchivedSettlement(
    val exchange: String, val root: String, val year: Int, val month: Int, val date: LocalDate,
    val priceMicros: Long, val publishedAt: Long, val revisedAt: Long? = null,
) {
    val key get() = SettlementKey(exchange, root, year, month, date)
    val issuedAt get() = revisedAt ?: publishedAt
}

@Serializable
internal data class ArchivedSession(
    val exchange: String, val root: String, val date: LocalDate, val session: FuturesExchangeSession? = null,
) {
    val key get() = SessionKey(exchange, root, date)
}

@Serializable
private data class ExchangeReferenceImport(val schema: Int, val settlementSource: String? = null, val calendarSource: String? = null,
    val revision: String, val settlements: List<ArchivedSettlement> = emptyList(), val sessions: List<ArchivedSession> = emptyList())

@Serializable
private data class ImportedEvidence(val revision: String, val sha256: String, val observedAt: Long)

@Serializable
private data class SavedSettlement(val quote: ArchivedSettlement, val evidence: ImportedEvidence)

@Serializable
private data class SavedSession(val day: ArchivedSession, val evidence: ImportedEvidence)

@Serializable
private data class ReferenceArchive(val settlements: List<SavedSettlement> = emptyList(), val sessions: List<SavedSession> = emptyList())

internal data class NativeArchivedHours(val date: LocalDate, val session: FuturesExchangeSession?, val revision: String)

/** The desktop importer verifies the bytes against an independently obtained SHA-256 before calling this entry point. */
suspend fun importNativeHistoryReferences(store: CandleCacheStore, payload: String, verifiedSha256: String, observedAt: Long) {
    val file = Json.decodeFromString<ExchangeReferenceImport>(payload)
    require(file.schema == 1 && revisionPattern.matches(file.revision) && digestPattern.matches(verifiedSha256))
    require(file.settlements.isNotEmpty() || file.sessions.isNotEmpty())
    require(file.settlements.isEmpty() || file.settlementSource == EXCHANGE_SOURCE)
    require(file.sessions.isEmpty() || file.calendarSource == "CME-Globex-Official")
    require(file.settlements.size + file.sessions.size <= 100_000)
    require(file.settlements.distinctBy { it.key }.size == file.settlements.size && file.sessions.distinctBy { it.key }.size == file.sessions.size)
    for (quote in file.settlements) {
        require(nativeFuturesRule(quote.root)?.exchange == quote.exchange && quote.year in 1970..9999 && quote.month in 1..12)
        require(quote.priceMicros in -Long.MAX_VALUE / 1_000..Long.MAX_VALUE / 1_000)
        require(quote.date.year <= quote.year && quote.publishedAt in historicalDayStart(quote.date, false)..observedAt)
        require(quote.issuedAt in quote.publishedAt..observedAt)
    }
    for (day in file.sessions) {
        require(nativeFuturesRule(day.root)?.exchange == day.exchange && historicalDayStart(day.date, false) <= observedAt)
        val session = day.session ?: continue // Explicit exchange-confirmed closure.
        require(session.tradingDate == day.date && session.closesAt <= observedAt)
        require(session.closesAt - session.opensAt <= 48 * 3_600_000L)
        require(historicalTradingDate(session.closesAt - 1) == day.date)
    }
    val evidence = ImportedEvidence(file.revision, verifiedSha256, observedAt)
    store.update(NATIVE_HISTORY_REFERENCE_ARCHIVE) { saved ->
        val before = saved?.let { Json.decodeFromString<ReferenceArchive>(it) } ?: ReferenceArchive()
        val prices = before.settlements.associateBy { it.quote.key }.toMutableMap()
        for (quote in file.settlements) {
            val old = prices[quote.key]?.quote
            if (old == quote) continue
            require(old == null || quote.publishedAt == old.publishedAt && quote.issuedAt > old.issuedAt) {
                "结算价修订必须有更新的官方发布时间"
            }
            prices[quote.key] = SavedSettlement(quote, evidence)
        }
        val hours = before.sessions.associateBy { it.day.key }.toMutableMap()
        for (day in file.sessions) {
            val old = hours[day.key]
            if (old?.day == day) continue
            require(old == null || observedAt > old.evidence.observedAt && old.evidence.revision != file.revision)
            hours[day.key] = SavedSession(day, evidence)
        }
        val updated = ReferenceArchive(prices.values.toList(), hours.values.toList())
        require(updated.sessions.size + updated.settlements.size <= 100_000)
        updated.takeIf { it != before }?.let { Json.encodeToString(it) }
    }
}

/** Only exchange-final rows joined to a verified delivery identity can reach the roll ledger. */
internal class ArchivedNativeReferences(private val store: CandleCacheStore) : FuturesSettlementSource {
    private val mutex = Mutex()
    private var archive: ReferenceArchive? = null
    private var prices: Map<SettlementKey, SavedSettlement> = emptyMap()

    private suspend fun load() = mutex.withLock {
        if (archive == null) {
            val saved = store.read(NATIVE_HISTORY_REFERENCE_ARCHIVE)?.let { Json.decodeFromString<ReferenceArchive>(it) } ?: ReferenceArchive()
            prices = saved.settlements.associateBy { it.quote.key }
            archive = saved
        }
        checkNotNull(archive)
    }

    suspend fun hours(product: FuturesProductId): List<NativeArchivedHours> = load().sessions
        .filter { it.day.root == product.root && it.day.exchange == product.exchange }
        .map { NativeArchivedHours(it.day.date, it.day.session, "${it.evidence.revision}/${it.evidence.sha256}") }

    override suspend fun quote(contract: DatedFuturesContract, tradingDate: LocalDate): FuturesReferenceQuote? {
        load()
        val key = SettlementKey(contract.product.exchange, contract.product.root, contract.year, contract.month, tradingDate)
        val saved = prices[key] ?: return null
        val quote = saved.quote
        if (tradingDate > contract.expirationDate || quote.priceMicros % contract.tickSize != 0L) return null
        val source = saved.evidence
        return FuturesReferenceQuote(contract.broker, tradingDate, FuturesReferencePriceType.SETTLEMENT, quote.priceMicros,
            "ETH", "${source.revision}/${source.sha256}", source.observedAt, EXCHANGE_SOURCE, quote.issuedAt, quote.revisedAt)
    }
}
