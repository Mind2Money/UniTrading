package com.unitrading.broker

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class FuturesReferencePriceType { DAILY_CLOSE, SETTLEMENT }

@Serializable
data class FuturesReferenceQuote(val contract: BrokerFuturesId, val tradingDate: LocalDate, val type: FuturesReferencePriceType,
    val price: Long, val session: String, val sourceRevision: String, val availableAt: Long) {
    init { require(session.isNotBlank() && sourceRevision.isNotBlank() && availableAt >= 0) }
}

@Serializable
data class FuturesRollEvidence(val boundary: FuturesRollBoundary, val old: FuturesReferenceQuote, val next: FuturesReferenceQuote) {
    val id get() = "${old.contract.brokerId}/${old.contract.productId}/${old.contract.maturityId}/${next.contract.maturityId}/${boundary.effectiveAt}"
    val difference get() = checkedAdd(next.price, checkedMultiply(old.price, -1))
    val availableAt get() = maxOf(old.availableAt, next.availableAt)
    init {
        require(old.contract == boundary.old.broker && next.contract == boundary.next.broker && old.tradingDate == boundary.referenceDate &&
            old.tradingDate == next.tradingDate && old.type == next.type && old.session == next.session)
        difference
    }
}

@Serializable
data class FuturesRollRecord(val generation: Long, val evidence: FuturesRollEvidence, val recordedAt: Long) {
    init { require(generation > 0 && recordedAt >= evidence.availableAt) }
}

@Serializable
private data class StoredFuturesLedger(val version: Int = 1, val records: List<FuturesRollRecord>)

class FuturesRollLedger(private val store: CandleCacheStore, private val key: String) {
    private val mutex = Mutex()
    private var loaded: List<FuturesRollRecord>? = null

    private suspend fun records(): List<FuturesRollRecord> {
        loaded?.let { return it }
        val saved = store.read(key)?.let { Json.decodeFromString<StoredFuturesLedger>(it) }
        val records = saved?.records.orEmpty()
        require(saved?.version?.let { it == 1 } != false && records.withIndex().all { it.value.generation == it.index + 1L }) {
            "换月账本版本校验失败"
        }
        return records.also { loaded = it }
    }

    suspend fun snapshot(): List<FuturesRollRecord> = mutex.withLock { records() }

    /** Publish after atomic storage. A repeated download retains the original observation timestamp. */
    suspend fun record(evidence: FuturesRollEvidence, recordedAt: Long): FuturesRollRecord = mutex.withLock {
        val before = records()
        val previous = before.lastOrNull { it.evidence.id == evidence.id }
        if (previous != null) {
            val prior = previous.evidence
            fun same(a: FuturesReferenceQuote, b: FuturesReferenceQuote) = a.copy(availableAt = b.availableAt) == b
            if (prior.boundary.matches(evidence.boundary) && same(prior.old, evidence.old) && same(prior.next, evidence.next))
                return@withLock previous
            require(evidence.availableAt >= prior.availableAt && recordedAt >= previous.recordedAt)
        }
        val row = FuturesRollRecord(before.size + 1L, evidence, recordedAt)
        val next = before + row
        withContext(NonCancellable) {
            store.write(key, Json.encodeToString(StoredFuturesLedger(records = next)))
            loaded = next
        }
        row
    }
}
