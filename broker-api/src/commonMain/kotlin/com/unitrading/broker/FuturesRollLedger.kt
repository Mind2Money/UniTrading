package com.unitrading.broker

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class FuturesReferencePriceType { DAILY_CLOSE, SETTLEMENT }

/** A provider of dated, same-contract exchange settlements with source and observation evidence. */
fun interface FuturesSettlementSource {
    suspend fun quote(contract: DatedFuturesContract, tradingDate: LocalDate): FuturesReferenceQuote?
}

@Serializable
data class FuturesReferenceQuote(val contract: BrokerFuturesId, val tradingDate: LocalDate, val type: FuturesReferencePriceType,
    val price: Long, val session: String, val sourceRevision: String, val availableAt: Long, val dataSource: String? = null,
    val marketAvailableAt: Long? = null, val revisionAvailableAt: Long? = null) {
    // The serialized v1 name is retained. With no broker publication proof this is the observation time.
    val observedAt get() = availableAt
    fun usableAt(revision: Boolean) = (if (revision) revisionAvailableAt else marketAvailableAt) ?: observedAt

    init {
        require(session.isNotBlank() && sourceRevision.isNotBlank() && observedAt >= 0)
        require(marketAvailableAt?.let { it in 0..observedAt } != false &&
            revisionAvailableAt?.let { it in (marketAvailableAt ?: 0L)..observedAt } != false)
    }
}

@Serializable
data class FuturesRollEvidence(val boundary: FuturesRollBoundary, val old: FuturesReferenceQuote, val next: FuturesReferenceQuote) {
    val id get() = "${old.contract.brokerId}/${old.contract.productId}/${old.contract.maturityId}/${next.contract.maturityId}/${boundary.effectiveAt}/${boundary.policy}/${old.type}"
    val difference get() = checkedAdd(next.price, checkedMultiply(old.price, -1))
    val availableAt get() = maxOf(old.availableAt, next.availableAt)
    init {
        val validReferenceDay = when {
            boundary.policy == DAILY_CLOSE_VOLUME_ROLL -> old.type == FuturesReferencePriceType.DAILY_CLOSE &&
                boundary.volume != null && old.tradingDate == boundary.referenceDate
            boundary.volume != null -> old.type == FuturesReferencePriceType.SETTLEMENT && old.tradingDate < boundary.tradingDate
            else -> old.tradingDate == boundary.referenceDate
        }
        require(old.contract == boundary.old.broker && next.contract == boundary.next.broker && validReferenceDay &&
            old.tradingDate == next.tradingDate && old.type == next.type && old.session == next.session && old.dataSource == next.dataSource)
        difference
    }
}

@Serializable
data class FuturesRollRecord(val generation: Long, val evidence: FuturesRollEvidence, val recordedAt: Long,
    val supersedes: Long? = null) {
    val pointInTimeAvailableAt get() = maxOf(evidence.old.usableAt(supersedes != null), evidence.next.usableAt(supersedes != null),
        evidence.boundary.knowledgeTime())

    init {
        require(generation > 0 && recordedAt >= evidence.availableAt)
        require(supersedes?.let { it in 1 until generation } != false)
    }
}

@Serializable
private data class StoredFuturesLedger(val version: Int = 1, val records: List<FuturesRollRecord>)

class FuturesRollLedger(private val store: CandleCacheStore, private val key: String) {
    private val mutex = Mutex()
    private var loaded: List<FuturesRollRecord>? = null

    private suspend fun records(): List<FuturesRollRecord> {
        loaded?.let { return it }
        return decode(store.read(key)).also { loaded = it }
    }

    private fun decode(value: String?): List<FuturesRollRecord> {
        val saved = value?.let { Json.decodeFromString<StoredFuturesLedger>(it) }
        val records = saved?.records.orEmpty()
        require(saved?.version?.let { it == 1 } != false && records.withIndex().all { it.value.generation == it.index + 1L }) {
            "换月账本版本校验失败"
        }
        return records
    }

    suspend fun snapshot(): List<FuturesRollRecord> = mutex.withLock { records() }

    /** Publish after atomic storage. A repeated download retains the original observation timestamp. */
    suspend fun record(evidence: FuturesRollEvidence, recordedAt: Long): FuturesRollRecord =
        commit(listOf(evidence), recordedAt).single()

    /** A crash may leave the preceding journal or the full batch. Readers never see a partially appended batch. */
    suspend fun commit(evidence: List<FuturesRollEvidence>, recordedAt: Long): List<FuturesRollRecord> = mutex.withLock {
        if (evidence.isEmpty()) return@withLock emptyList()
        var records: List<FuturesRollRecord>? = null
        val committed = ArrayList<FuturesRollRecord>(evidence.size)
        withContext(NonCancellable) {
            store.update(key) { saved ->
                val before = decode(saved)
                val rows = before.toMutableList()
                for (candidate in evidence) {
                    val previous = rows.lastOrNull { it.evidence.id == candidate.id &&
                        (it.evidence.old.dataSource == candidate.old.dataSource || it.evidence.old.dataSource == null) }
                    if (previous != null && previous.evidence.samePrices(candidate)) {
                        committed += previous
                        continue
                    }
                    require(previous == null || candidate.availableAt >= previous.evidence.availableAt && recordedAt >= previous.recordedAt)
                    val record = FuturesRollRecord(rows.size + 1L, candidate, recordedAt, previous?.generation)
                    rows += record
                    committed += record
                }
                records = rows.toList()
                if (rows.size == before.size) null else Json.encodeToString(StoredFuturesLedger(records = rows))
            }
            loaded = checkNotNull(records) { "换月账本写入会话已失效" }
        }
        committed
    }
}

private fun FuturesRollEvidence.samePrices(other: FuturesRollEvidence): Boolean =
    boundary.matches(other.boundary) && old.copy(availableAt = other.old.availableAt) == other.old &&
        next.copy(availableAt = other.next.availableAt) == other.next
