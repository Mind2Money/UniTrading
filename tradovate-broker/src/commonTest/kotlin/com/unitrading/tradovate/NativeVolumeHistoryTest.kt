package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

class NativeVolumeHistoryTest {
    private val market = "fixture-market"
    private val exchange = FuturesProductId("CME", "ES", "America/Chicago")
    private val store = object : CandleCacheStore {
        private val values = mutableMapOf<String, String>()
        override suspend fun read(key: String) = values[key]
        override suspend fun write(key: String, value: String) { values[key] = value }
    }

    private fun day(value: String): FuturesExchangeSession {
        val date = LocalDate.parse(value)
        val stamp = nativeDateStamp(date)
        return FuturesExchangeSession(date, stamp - Timeframe.H1.millis, stamp + 21 * Timeframe.H1.millis)
    }

    private fun month(id: Long, symbol: String, expiration: String) = LocalDate.parse(expiration).let {
        DatedFuturesContract(exchange, BrokerFuturesId("demo-fixture", 1, id + 100, id, symbol), it.year, it.month.ordinal + 1,
            it, cmeIndexLastTradeAt(it), 2, 25, 50.0, "USD", true)
    }

    private val september = month(1, "ESU6", "2026-09-18")
    private val december = month(2, "ESZ6", "2026-12-18")
    private val march = month(3, "ESH7", "2027-03-19")
    private val june = month(4, "ESM7", "2027-06-18")
    private val septemberDays = listOf("2026-09-09", "2026-09-10", "2026-09-11", "2026-09-14", "2026-09-15").map(::day)
    private val decemberDays = listOf("2026-12-07", "2026-12-08", "2026-12-09", "2026-12-10", "2026-12-11",
        "2026-12-14", "2026-12-15", "2026-12-16").map(::day)

    private fun directory(months: List<DatedFuturesContract>, days: List<FuturesExchangeSession>, at: Long) =
        NativeTradovateDirectory(FuturesContractRegistry(exchange, "demo-fixture", "fixture", at, at + 300_000, months),
            FuturesExchangeCalendar("fixture", days), emptyMap(), FuturesTimeline(months.first(), emptyList()))

    @Test fun oneCompletedCrossingSwitchesAtNextOpenAndNeverSwitchesBack() = runTest {
        val at = decemberDays.last().closesAt + 1
        val directory = directory(listOf(december, march, june), decemberDays, at)
        val data = mapOf(december.broker to listOf(80L, 80, 85, 120, 10, 300, 90, 50),
            march.broker to listOf(60L, 80, 95, 90, 100, 100, 120, 130), june.broker to List(8) { 2L })
        val (timeline, _) = buildVolumeTimeline(directory.registry, directory.calendar, decemberDays.first().opensAt, at) { month ->
            decemberDays.zip(data.getValue(month.broker)).associate { (day, size) ->
                nativeDateStamp(day.tradingDate) to NativeDailyVolume(size, day.closesAt)
            }
        }
        assertEquals(listOf(decemberDays[3].tradingDate), timeline.boundaries.map { it.tradingDate })
        val roll = timeline.boundaries.single()
        assertEquals(decemberDays[2].tradingDate, roll.volume?.tradingDate)
        assertEquals(december, timeline.at(roll.effectiveAt - 1))
        assertEquals(march, timeline.at(decemberDays.last().closesAt))
        assertTrue(roll.effectiveAt < cmeExpectedRollOpen(december))
    }

    @Test fun lateObservationUsesFollowingSessionAndIncompleteOrEqualVolumeDoesNotRoll() {
        val days = decemberDays
        val calendar = FuturesExchangeCalendar("fixture", days)
        val late = ConfirmedFuturesVolume(days[2].tradingDate, 80, 90, days[3].opensAt + 1)
        val edge = assertNotNull(volumeRoll(december, march, calendar, listOf(late), 1))
        assertEquals(days[4].opensAt, edge.effectiveAt)
        assertNull(volumeRoll(december, march, calendar, listOf(late.copy(newVolume = 80)), 1))
        assertNull(volumeRoll(december, march, calendar, listOf(late.copy(availableAt = days[2].closesAt - 1)), 1))
        assertNull(volumeRoll(december, march, calendar, emptyList(), 1))
    }

    @Test fun newDailyEvidenceCanExtendTheAlreadyVerifiedStartingMonth() = runTest {
        val at = decemberDays.last().closesAt + 1
        val source = directory(listOf(december, march), decemberDays, at)
        suspend fun build(from: Long, previous: FuturesTimeline? = null) =
            buildVolumeTimeline(source.registry, source.calendar, from, at, previous) { contract ->
                decemberDays.associate { day ->
                    val decemberLeads = day.tradingDate < decemberDays[4].tradingDate
                    val volume = if ((contract == december) == decemberLeads) 100L else 10L
                    nativeDateStamp(day.tradingDate) to NativeDailyVolume(volume, day.closesAt)
                }
            }.first
        val initial = build(decemberDays[1].opensAt)
        assertEquals(decemberDays[2], initial.firstSession)
        val older = build(decemberDays.first().opensAt, initial)
        assertEquals(decemberDays[1], older.firstSession)
        assertEquals(initial.first.broker, older.first.broker)
        assertEquals(initial.boundaries, older.boundaries)
    }

    @Test fun anEarlierPageExtendsMonthVolumeAndSettlementHistoryWithoutRewritingTheRecentRoll() = runTest {
        val days = septemberDays + decemberDays
        val at = decemberDays.last().closesAt + 10
        val start = nativeDateStamp(decemberDays.first().tradingDate)
        val recent = directory(listOf(december, march, june), decemberDays, at)
        val earlier = directory(listOf(september, december, march, june), days, at)
        val septemberCross = septemberDays[2].tradingDate
        val decemberCross = decemberDays[4].tradingDate
        val reads = mutableListOf<Triple<Long, Long, Long>>()
        val counts = mapOf(september.broker to listOf(100L, 100, 10, 90, 60),
            december.broker to listOf(10L, 20, 130, 150, 150, 190, 130, 100, 90, 30, 80, 65, 30),
            march.broker to List(9) { 10L } + List(4) { 300L }, june.broker to List(days.size) { 1L })
        val settlements = FuturesSettlementSource { contract, date ->
            val price = when (contract.broker to date) {
                september.broker to septemberCross -> 20_000L
                december.broker to septemberCross -> 19_000L
                december.broker to decemberCross -> 21_000L
                march.broker to decemberCross -> 24_000L
                else -> null
            } ?: return@FuturesSettlementSource null
            val session = days.single { it.tradingDate == date }
            FuturesReferenceQuote(contract.broker, date, FuturesReferencePriceType.SETTLEMENT,
                price, "ETH", "fixture-settle", at, "fixture-exchange", session.closesAt)
        }
        fun reader() = TradovateNativeHistory(store, "demo-fixture", { at }, { market }, market, settlements = settlements) { month, frame, a, b ->
            assertEquals(Timeframe.D1, frame)
            reads += Triple(month.broker.contractId, a, b)
            val rows = days.zip(counts.getValue(month.broker)).mapNotNull { (session, count) ->
                val stamp = nativeDateStamp(session.tradingDate)
                val close = 50_000 + month.broker.contractId
                Candle(stamp, close, close, close, close, count).takeIf { stamp in a until b && session.closesAt < month.lastTradeAt }
            }
            HistoricalRangeResult(rows, cacheable = true)
        }

        val engine = reader()
        val before = engine.checkVolumes(recent, start - Timeframe.D1.millis, false)
        assertEquals(march.broker, before.timeline.at(at)?.broker)
        assertEquals(1, before.timeline.boundaries.size)
        val older = engine.checkVolumes(earlier, septemberDays.first().opensAt, false)
        assertTrue(before.timeline.boundaries.single().matches(older.timeline.boundaries.last()))
        assertEquals(listOf(september, december, march), listOf(older.timeline.first) + older.timeline.boundaries.map { it.next })
        val ledger = engine.refreshLedger(older, at, false)
        assertEquals(listOf(-1_000L, 3_000L), ledger.map { it.evidence.difference })
        val basis = older.timeline.priceBasis(ledger, NativeFuturesMode.BACK_ADJUSTED, at)
        assertEquals(2_000L, basis.offset(september.broker))
        assertEquals(3_000L, basis.offset(december.broker))
        assertEquals(0L, basis.offset(march.broker))
        assertNull(older.timeline.observedContract(older.timeline.boundaries.first().effectiveAt))

        val low = nativeDateStamp(septemberDays[1].tradingDate)
        val high = nativeDateStamp(decemberDays.last().tradingDate) + Timeframe.D1.millis
        val raw = engine.history(older, Timeframe.D1, low, high, false, ledger)
        val view = raw.project(Timeframe.D1, NativeFuturesMode.BACK_ADJUSTED, at)
        assertTrue(view.adjustmentComplete)
        assertTrue(view.candles.any { it.timeMs < nativeDateStamp(LocalDate(2026, 12, 8)) })
        assertEquals(raw.sourceBars.map { it.candle.volume }, view.candles.map { it.volume })
        assertEquals(view.candles.map(Candle::timeMs).distinct().sorted(), view.candles.map(Candle::timeMs))
        val restart = reader()
        val restored = restart.checkVolumes(recent, start - Timeframe.D1.millis, false)
        assertTrue(older.timeline.matches(restored.timeline))
        val warmed = restart.history(restored, Timeframe.D1, low, high, false, restart.refreshLedger(restored, at, false))
        assertEquals(view, warmed.project(Timeframe.D1, NativeFuturesMode.BACK_ADJUSTED, at))
        println("OFFLINE_ES_PAGE requested=$low..${high - 1} first=${view.candles.first().timeMs} last=${view.candles.last().timeMs} " +
            "bars=${view.candles.size} cold=${raw.statistics} restored=${warmed.statistics} " +
            "contracts=${raw.sourceBars.map { it.contract.contractId }.distinct()} gaps=${raw.missing.size}")
        println("OFFLINE_ES_ROLLS " + older.timeline.boundaries.joinToString(" | ") {
            "${it.referenceDate} volume=${it.volume?.oldVolume}/${it.volume?.newVolume} effective=${it.effectiveAt} observed=${it.volume?.observedAt}"
        })
        println("OFFLINE_ES_OFFSETS ${listOf(september, december, march).map { it.broker.symbol to basis.offset(it.broker) }}")
    }

    @Test fun missingSettlementLeavesDatedBarsIntactAndKeepsLegacyCloseSeparate() = runTest {
        val at = decemberDays.last().closesAt + 1
        val from = nativeDateStamp(decemberDays[1].tradingDate)
        val end = nativeDateStamp(decemberDays.last().tradingDate) + Timeframe.D1.millis
        val directory = directory(listOf(december, march), decemberDays, at)
        val confirmation = ConfirmedFuturesVolume(decemberDays[4].tradingDate, 100, 110, decemberDays[4].closesAt)
        val roll = assertNotNull(volumeRoll(december, march, directory.calendar, listOf(confirmation), 1))
        val active = directory.copy(timeline = FuturesTimeline(december, listOf(roll), decemberDays[1]),
            volumeCheck = NativeVolumeCheck(true, confirmation.tradingDate))
        val oldQuotes = FuturesReferencePriceType.DAILY_CLOSE
        val closeEvidence = FuturesRollEvidence(roll.copy(policy = "CME_CALENDAR", volume = null),
            FuturesReferenceQuote(december.broker, roll.referenceDate, oldQuotes, 10, "ETH", "fixture-close", at, market),
            FuturesReferenceQuote(march.broker, roll.referenceDate, oldQuotes, 15, "ETH", "fixture-close", at, market))
        FuturesRollLedger(store, "native-roll-v1-demo-fixture-ES").record(closeEvidence, at)
        val wrongSource = FuturesSettlementSource { contract, date ->
            FuturesReferenceQuote(contract.broker, date, oldQuotes, 10, "ETH", "fixture-close", at, market)
        }
        val engine = TradovateNativeHistory(store, "demo-fixture", { at }, { market }, market, settlements = wrongSource) { month, _, a, b ->
            val rows = decemberDays.map { nativeDateStamp(it.tradingDate) }.filter { it in a until b }.map { time ->
                val close = 100 + month.broker.contractId
                Candle(time, close, close, close, close, 1_000)
            }
            HistoricalRangeResult(rows, cacheable = true)
        }
        val records = engine.refreshLedger(active, at, false)
        assertTrue(records.isEmpty())
        assertEquals(closeEvidence, engine.records("ES").single().evidence)
        val history = engine.history(active, Timeframe.D1, from, end, false, records)
        assertTrue(history.project(Timeframe.D1, NativeFuturesMode.UNADJUSTED, at).candles.any { it.timeMs < nativeDateStamp(roll.tradingDate) })
        val adjusted = history.project(Timeframe.D1, NativeFuturesMode.BACK_ADJUSTED, at)
        assertFalse(adjusted.adjustmentComplete)
        assertTrue(adjusted.candles.isNotEmpty())
        assertTrue(adjusted.candles.all { it.timeMs >= nativeDateStamp(roll.tradingDate) })
        assertEquals(march.broker, adjusted.active?.broker)
        assertFailsWith<IllegalArgumentException> { engine.refreshLedger(active, at, false, roll.effectiveAt) }
    }

    @Test fun commodityDirectoryUsesDeliveryMonthExpiryAndBrokerTickMetadata() {
        fun parsed(value: String) = Json.parseToJsonElement(value).jsonObject
        fun lookup(root: String, venue: String, symbol: String, expiry: String, tick: String, point: Long): DatedFuturesContract {
            val session = parsed("""{"contractMaturityId":20,"tradeDate":{"year":2026,"month":12,"day":10},"startTime":"2026-12-09T23:00:00Z","endTime":"2026-12-10T22:00:00Z"}""")
            return nativeTradovateDirectory("demo-fixture", root, 1, venue, day("2026-12-10").opensAt,
                parsed("""{"id":1,"name":"$root","productType":"Futures","tickSize":$tick,"valuePerPoint":$point}"""),
                listOf(parsed("""{"id":20,"productId":1,"expirationDate":"$expiry"}""")),
                listOf(parsed("""{"id":50,"name":"$symbol","contractMaturityId":20}""")), listOf(session), "USD").registry.contracts.single()
        }
        val cl = lookup("CL", "NYMEX", "CLF7", "2026-12-21", "0.01", 1000)
        assertEquals(2027, cl.year)
        assertEquals(1, cl.month)
        assertEquals(10_000L, cl.tickSize)
        assertEquals(1000.0, cl.pointValue)
        assertTrue(nativeFuturesRule("CL")?.allowsNonPositiveHistory == true)
        val gc = lookup("GC", "COMEX", "GCG7", "2027-02-24", "0.1", 100)
        assertEquals(2, gc.month)
        assertEquals(100_000L, gc.tickSize)
        assertEquals(100.0, gc.pointValue)
        assertFalse(gc.tradable)
        assertEquals(0L, gc.newOrderUntil)
        assertEquals(listOf(3, 6, 9, 12), nativeFuturesRule("NQ")?.primaryMonths)
        assertNotNull(nativeFuturesProduct("MES1!"))
        assertNotNull(nativeFuturesProduct("MNQ1!"))
        println("OFFLINE_PRODUCT_RULES CL=${cl.broker.symbol}/${cl.expirationDate}/${cl.tickSize} " +
            "GC=${gc.broker.symbol}/${gc.expirationDate}/${gc.tickSize}/ordersBefore=${gc.newOrderUntil}")
    }

    @Test fun targetedVolumeCorrectionRevisesOnePastCutAndPreservesTheActualCurrentMonth() = runTest {
        var at = decemberDays.last().closesAt + 1
        var revised = false
        val source = directory(listOf(december, march), decemberDays, at)
        val requests = mutableListOf<BrokerFuturesId>()
        fun history() = TradovateNativeHistory(store, "demo-fixture", { at }, { market }, market) { month, _, low, high ->
            requests += month.broker
            val rows = decemberDays.mapIndexedNotNull { i, session ->
                val stamp = nativeDateStamp(session.tradingDate)
                if (stamp !in low until high) return@mapIndexedNotNull null
                val oldLeads = i < if (revised) 5 else 4
                Candle(stamp, 2, 2, 2, 2, if ((month.broker == december.broker) == oldLeads) 200 else 100)
            }
            HistoricalRangeResult(rows, cacheable = true)
        }
        val reader = history()
        val original = reader.checkVolumes(source, decemberDays.first().opensAt, false)
        val first = original.timeline.boundaries.single()
        assertEquals(decemberDays[5].opensAt, first.effectiveAt)
        revised = true
        at += 60_000
        requests.clear()
        val reviewed = reader.revalidateVolume(original, first.effectiveAt)
        val next = reviewed.timeline.boundaries.single()
        assertEquals(listOf(december.broker, march.broker), requests)
        assertEquals(decemberDays[6].opensAt, next.effectiveAt)
        assertEquals(march.broker, reviewed.timeline.at(at)?.broker)
        assertNull(reviewed.timeline.observedContract(at - 1))
        assertEquals(reviewed, reader.revalidateVolume(reviewed, next.effectiveAt))
        assertTrue(reviewed.timeline.matches(history().checkVolumes(source, decemberDays.first().opensAt, false).timeline))
    }

    @Test fun fourNativeProductsUseTheSameDatedPaginationAndSettlementProjection() = runTest {
        for ((root, venue, nextMonth) in listOf(Triple("ES", "CME", 3), Triple("NQ", "CME", 3),
            Triple("GC", "COMEX", 2), Triple("CL", "NYMEX", 2))) {
            val rule = assertNotNull(nativeFuturesRule(root))
            val product = FuturesProductId(venue, root, "America/Chicago")
            fun spec(contract: DatedFuturesContract, year: Int, month: Int, expiry: String): DatedFuturesContract {
                val end = LocalDate.parse(expiry)
                val cutoff = LocalDateTime(end, rule.lastTradeTime).toInstant(TimeZone.of(product.timeZone)).toEpochMilliseconds()
                return contract.copy(product = product, broker = contract.broker.copy(symbol = nativeDeliveryName(root, year, month)),
                    year = year, month = month, expirationDate = end, lastTradeAt = cutoff, newOrderUntil = cutoff)
            }
            val (old, next) = when (root) {
                "CL" -> spec(december, 2027, 1, "2026-12-21") to spec(march, 2027, nextMonth, "2027-01-20")
                "GC" -> spec(december, 2026, 12, "2026-12-29") to spec(march, 2027, nextMonth, "2027-02-24")
                else -> spec(december, 2026, 12, "2026-12-18") to spec(march, 2027, nextMonth, "2027-03-19")
            }
            assertTrue(rule.isNextMonth(old, next))
            val at = decemberDays.last().closesAt + 1
            val registry = FuturesContractRegistry(product, "demo-fixture", "fixture", at, at + 300_000, listOf(old, next))
            val calendar = FuturesExchangeCalendar("fixture", decemberDays)
            val reader = TradovateNativeHistory(store, "demo-fixture", { at }, { market }, market,
                settlements = FuturesSettlementSource { month, date ->
                    FuturesReferenceQuote(month.broker, date, FuturesReferencePriceType.SETTLEMENT,
                        if (month.broker == old.broker) 900 else 1_100, "ETH", "fixture-settlement", at, "fixture")
                }) { month, frame, low, high ->
                val rows = decemberDays.mapIndexedNotNull { i, day ->
                    val stamp = if (frame.isDaily) nativeDateStamp(day.tradingDate) else day.opensAt
                    if (stamp !in low until high) return@mapIndexedNotNull null
                    val first = month.broker == old.broker
                    val size = if (first == (i < 4)) 100L else 40L
                    val price = if (first) 1_000L else 1_100L
                    Candle(stamp, price, price, price, price, size)
                }
                HistoricalRangeResult(rows, cacheable = true)
            }
            val directory = reader.checkVolumes(NativeTradovateDirectory(registry, calendar, emptyMap(),
                FuturesTimeline(old, emptyList())), decemberDays.first().opensAt, false)
            val cut = directory.timeline.boundaries.single()
            assertEquals(decemberDays[5].opensAt, cut.effectiveAt, root)
            val ledger = reader.refreshLedger(directory, at, false)
            val history = reader.history(directory, Timeframe.M1, decemberDays[1].opensAt, at, false, ledger)
            val raw = history.project(Timeframe.M1, NativeFuturesMode.UNADJUSTED, at)
            val adjusted = history.project(Timeframe.M1, NativeFuturesMode.BACK_ADJUSTED, at)
            assertTrue(adjusted.adjustmentComplete, root)
            assertEquals(listOf(old.broker, next.broker), history.sourceBars.map(DatedFuturesBar::contract).distinct(), root)
            assertEquals(raw.candles.size, adjusted.candles.size, root)
            assertEquals(200L, adjusted.candles.first().open - raw.candles.first().open, root)
            assertEquals(raw.candles.last(), adjusted.candles.last(), root)
            println("OFFLINE_PRODUCT $root $venue pages=${history.sourceBars.size} roll=${cut.tradingDate} delta=${ledger.single().evidence.difference}")
        }
    }
}
