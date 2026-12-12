package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.offsetAt
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Instant
import kotlin.time.TimeSource

const val NATIVE_HISTORY_DIAGNOSTICS = "native-history-diagnostics-v1"
private val chicago = TimeZone.of("America/Chicago")

private fun historyTime(time: Long?): JsonElement {
    if (time == null) return JsonNull
    val instant = Instant.fromEpochMilliseconds(time)
    return buildJsonObject {
        put("utc", instant.toString())
        put("exchange", "${instant.toLocalDateTime(chicago)}${chicago.offsetAt(instant)}[${chicago.id}]")
    }
}

/** Holds only public market identifiers and counts. Socket payloads and exception text never enter the log. */
internal class NativeHistoryTrace(private val symbol: String, private val frame: Timeframe, private val from: Long,
    private val until: Long, private val stage: String, market: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<NativeHistoryTrace>

    private val source = market.takeIf { it.matches(Regex("[A-Za-z0-9.-]{1,120}")) } ?: "Tradovate"
    private var reference: JsonObject? = null
    private var limits: JsonObject? = null
    private var active: BrokerFuturesId? = null
    private val downloads = mutableListOf<JsonObject>()
    var requestsSent = 0
        private set
    var rawReturned = 0
    var calendarFiltered = 0
    var unattributed = 0
    var adjustmentFiltered = 0
    var published = 0
    var outcome = "NO_CONFIRMED_ROUTE"
    var rawBars = 0
    var chartEvidence: JsonObject? = null
    var pendingBars = 0
    var cachedBars = 0
    var mode: NativeFuturesMode? = null
    var directoryFailure: String? = null
    var timelineDecision: String? = null
    var dailyEvaluated = false
    val durationsUs = linkedMapOf<String, Long>()
    var restRequests = 0
    var diskReadBytes = 0L
    var diskWriteBytes = 0L
    private val volumeWindows = mutableListOf<JsonObject>()
    private val extendedMonths = linkedMapOf<Long, Int>()
    val discoveryFailures = linkedMapOf<String, String>()

    var officialSymbol: String? = null
    var officialContractId: Long? = null
    var officialReferenceDay: String? = null
    var officialBoundary: String? = null
    var officialOffset: Long? = null
    var officialCached = 0
    var officialRows = 0
    var officialStatus: String? = null
    var demand: String? = null
    var targetBars: Int? = null
    var memoryHit = false
    var sharedFlight = false
    var oldMonthChecks = 0
    var stopReason: String? = null
    var nextBefore: Long? = null
    var chartOpenId: Long? = null
    var elapsedSinceOpenUs: Long? = null
    var diskSnapshotHit = false

    fun route(id: BrokerFuturesId?) { active = id }

    fun volumeWindow(old: DatedFuturesContract, next: DatedFuturesContract, days: Int, span: CandleHistorySpan) {
        if (volumeWindows.size >= 128) return
        volumeWindows += buildJsonObject {
            put("oldId", old.broker.contractId); put("newId", next.broker.contractId)
            put("days", days); put("from", historyTime(span.start)); put("until", historyTime(span.end))
        }
    }

    fun extendedMonth(month: DatedFuturesContract, windowDays: Int) { extendedMonths[month.broker.contractId] = windowDays }

    fun directory(value: NativeTradovateDirectory, records: List<FuturesRollRecord>, asOf: Long) {
        val sessions = value.calendar.sessions
        val rolls = value.timeline.boundaries
        val missing = value.calendar.unknownTradingDates.sorted()
        reference = buildJsonObject {
            value.volumeCheck?.daily?.let { check ->
                put("dailyVolumeCheck", buildJsonObject {
                    put("tradeDate", check.tradingDay.toString())
                    put("withinRollWindow", check.withinRollWindow)
                    put("secondNextLeads", check.secondNextLeads)
                    put("adjacentLeadsEarly", check.adjacentLeadsEarly)
                    put("months", buildJsonArray { check.months.forEach { month ->
                        add(buildJsonObject {
                            put("delivery", month.delivery); put("contractId", month.contractId); put("volume", month.volume)
                        })
                    } })
                })
            }
            put("firstMonth", value.registry.contracts.first().broker.symbol)
            put("lastMonth", value.registry.contracts.last().broker.symbol)
            put("months", buildJsonArray { for (month in value.registry.contracts) add(buildJsonObject {
                put("symbol", month.broker.symbol); put("productId", month.broker.productId)
                put("maturityId", month.broker.maturityId); put("contractId", month.broker.contractId)
                put("expiration", month.expirationDate.toString()); put("lastTrade", historyTime(month.lastTradeAt))
            }) })
            put("calendarSources", JsonArray(value.calendarSources.map(::JsonPrimitive)))
            put("calendarRevision", value.calendar.revision)
            put("calendarCount", sessions.size)
            put("calendarFirstDate", sessions.first().tradingDate.toString())
            put("calendarLastDate", sessions.last().tradingDate.toString())
            put("calendarFirstOpen", historyTime(sessions.first().opensAt))
            put("calendarLastClose", historyTime(sessions.last().closesAt))
            put("calendarUnknownDates", JsonArray(missing.map { JsonPrimitive(it.toString()) }))
            put("timelineFrom", historyTime(value.timeline.firstSession?.opensAt))
            put("volumeRolls", rolls.size)
            put("rolls", buildJsonArray { for (roll in rolls) add(buildJsonObject {
                put("old", roll.old.broker.symbol); put("new", roll.next.broker.symbol)
                put("effective", historyTime(roll.effectiveAt)); put("tradeDate", roll.referenceDate.toString())
                put("oldVolume", roll.volume?.oldVolume); put("newVolume", roll.volume?.newVolume)
            }) })
            val ledger = rolls.mapNotNull { roll -> records.lastOrNull { it.evidence.boundary.matches(roll) } }
            val basis = value.timeline.priceBasis(ledger, NativeFuturesMode.BACK_ADJUSTED, asOf)
            put("closeAdjustments", buildJsonArray { for (record in ledger) add(buildJsonObject {
                val evidence = record.evidence
                put("old", evidence.old.contract.symbol); put("new", evidence.next.contract.symbol)
                put("tradeDate", evidence.old.tradingDate.toString())
                put("source", evidence.old.dataSource); put("revision", record.generation)
                put("referenceType", evidence.old.type.name); put("oldCloseMicros", evidence.old.price)
                put("newCloseMicros", evidence.next.price)
                put("deltaMicros", evidence.difference)
                put("cumulativeMicros", basis.offset(evidence.old.contract))
            }) })
            put("ledgerRows", ledger.size)
            put("ledgerFrom", historyTime(ledger.minOfOrNull { it.evidence.boundary.effectiveAt }))
            put("ledgerThrough", historyTime(ledger.maxOfOrNull { it.evidence.boundary.effectiveAt }))
        }
    }

    fun bounds(rangeStart: Long, rangeEnd: Long, verifiedUntil: Long, confirmedEnd: Long, start: Long, stop: Long) {
        limits = buildJsonObject {
            put("rangeStart", historyTime(rangeStart)); put("rangeEnd", historyTime(rangeEnd))
            put("verifiedUntil", historyTime(verifiedUntil)); put("confirmedEnd", historyTime(confirmedEnd))
            put("start", historyTime(start)); put("stop", historyTime(stop))
        }
    }

    fun sent(id: Long?, from: Long?, through: Long?, period: String?) {
        requestsSent++
        if (downloads.size >= 128) return
        downloads += buildJsonObject {
            put("contractId", id); put("period", period)
            put("from", historyTime(from)); put("through", historyTime(through))
        }
    }

    fun json() = buildJsonObject {
        put("stage", stage); put("symbol", symbol); put("timeframe", frame.id)
        put("from", historyTime(from)); put("until", historyTime(until)); put("marketHost", source)
        put("mode", mode?.name); put("activeContract", active?.symbol); put("activeContractId", active?.contractId)
        put("reference", reference ?: JsonNull); put("bounds", limits ?: JsonNull)
        put("durationUs", JsonObject(durationsUs.mapValues { JsonPrimitive(it.value) }))
        put("restRequests", restRequests); put("diskReadBytes", diskReadBytes); put("diskWriteBytes", diskWriteBytes)
        put("officialSymbol", officialSymbol); put("officialContractId", officialContractId); put("officialReferenceDay", officialReferenceDay)
        put("officialBoundary", officialBoundary); put("bridgeOffsetMicros", officialOffset)
        put("officialCachedBars", officialCached); put("officialReturnedBars", officialRows); put("officialStatus", officialStatus)
        put("directoryFailure", directoryFailure)
        put("timelineDecision", timelineDecision); put("adjustmentBasis", "DAILY_CLOSE")
        put("volumeWindows", JsonArray(volumeWindows))
        put("extended120DayMonthIds", JsonArray(extendedMonths.filterValues { it == 120 }.keys.map(::JsonPrimitive)))
        put("extendedMonthLookbacks", JsonObject(extendedMonths.mapKeys { it.key.toString() }.mapValues { JsonPrimitive(it.value) }))
        put("monthFailures", JsonObject(discoveryFailures.mapValues { JsonPrimitive(it.value) }))
        put("mdGetChartSent", requestsSent > 0); put("mdGetChartRequests", requestsSent); put("requestDetails", JsonArray(downloads))
        chartEvidence?.let { put("chartEvidence", it) }
        put("rawReturned", rawReturned); put("rawBars", rawBars); put("pendingBars", pendingBars); put("cachedBars", cachedBars)
        put("calendarFiltered", calendarFiltered); put("unattributed", unattributed); put("adjustmentFiltered", adjustmentFiltered)
        put("published", published); put("outcome", outcome)
        put("demand", demand); put("targetBars", targetBars); put("memoryHit", memoryHit)
        put("sharedRequest", sharedFlight); put("olderMonthChecks", oldMonthChecks)
        put("nextBefore", nextBefore); put("stopReason", stopReason ?: outcome)
        put("chartOpenId", chartOpenId); put("elapsedSinceOpenUs", elapsedSinceOpenUs); put("diskSnapshotHit", diskSnapshotHit)
    }
}

/** Measures the suspended stage, including existing pacing and I/O. Nested stages are reported separately. */
internal inline fun <T> NativeHistoryTrace?.timed(stage: String, block: () -> T): T {
    if (this == null) return block()
    val started = TimeSource.Monotonic.markNow()
    try { return block() }
    finally { durationsUs[stage] = (durationsUs[stage] ?: 0L) + started.elapsedNow().inWholeMicroseconds }
}

internal class NativeHistoryLogs(private val store: CandleCacheStore?) {
    private val lock = Mutex()
    private var rows: List<JsonElement>? = null

    suspend fun save(trace: NativeHistoryTrace) = lock.withLock {
        val item = trace.json()
        println("NATIVE_HISTORY $item")
        val previous = rows ?: store?.read(NATIVE_HISTORY_DIAGNOSTICS)?.let {
            runCatching { Json.parseToJsonElement(it).jsonArray.toList() }.getOrNull()
        }.orEmpty()
        val saved = (previous + item).takeLast(80)
        rows = saved
        store?.write(NATIVE_HISTORY_DIAGNOSTICS, JsonArray(saved).toString())
    }
}
