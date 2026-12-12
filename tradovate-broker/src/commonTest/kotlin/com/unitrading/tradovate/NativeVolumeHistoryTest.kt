package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.*
import kotlin.time.Instant

class NativeVolumeHistoryTest {
    private fun stamp(utc: String) = Instant.parse(utc).toEpochMilliseconds()

    private fun day(value: String) = assertNotNull(reviewedGlobexSession(
        FuturesProductId("CME", "ES", "America/Chicago"), LocalDate.parse(value)))

    private class Store : CandleCacheStore {
        val entries = mutableMapOf<String, String>()
        override suspend fun read(key: String) = entries[key]
        override suspend fun write(key: String, value: String) { entries[key] = value }
    }

    private inner class Market(val root: String, start: String = "2026-12-16T22:40:00Z",
        var earlyCross: Int = 0) {
        val product = FuturesProductId("CME", root, "America/Chicago")
        private val dates = listOf("2024-06-21", "2024-09-20", "2024-12-20", "2025-03-21", "2025-06-20",
            "2025-09-19", "2025-12-19", "2026-03-20", "2026-06-19", "2026-09-18", "2026-12-18",
            "2027-03-19", "2027-06-18", "2027-09-17", "2027-12-17", "2028-03-17").map(LocalDate::parse)
        val months = dates.mapIndexed { index, expiry ->
            val month = expiry.month.ordinal + 1
            val delivery = NativeDelivery(expiry.year, month)
            val name = delivery.names(root).let { if (index % 2 == 0) it.last() else it.first() }
            DatedFuturesContract(product, BrokerFuturesId("fixture", 10, index + 20L, index + 100L, name),
                expiry.year, month, expiry, cmeIndexLastTradeAt(expiry), 6, 250_000, 50.0, "USD", true)
        }
        val store = Store()
        var now = stamp(start)
        var missingDate: LocalDate? = null
        val dailyVolumes = mutableMapOf<Pair<Long, LocalDate>, Long>()
        val lookup = mutableListOf<NativeDelivery>()
        val requests = mutableListOf<Triple<DatedFuturesContract, Long, Long>>()
        private fun cross(month: DatedFuturesContract) = month.expirationDate.minus(7 + earlyCross, DateTimeUnit.DAY)
        private fun price(month: DatedFuturesContract) = 5_000_000_000L + (month.broker.contractId - 100) * 250_000
        fun reference(): NativeTradovateDirectory {
            val current = months.indexOfFirst { it.lastTradeAt > now }
            val day = historicalTradingDate(now)
            val sessions = (-8..3).mapNotNull { offset -> reviewedGlobexSession(product, day.plus(offset, DateTimeUnit.DAY)) }
            val registry = FuturesContractRegistry(product, "fixture", "fixture", now, now + 600_000,
                months.drop(current).take(3))
            return NativeTradovateDirectory(registry, FuturesExchangeCalendar("fixture-recent", sessions), emptyMap(),
                timeline = FuturesTimeline(registry.contracts.first(), emptyList()))
        }
        val find: NativeMonthLookup = { directory, wanted ->
            if (directory.registry.contracts.any { it.delivery == wanted }) directory else {
                lookup += wanted
                val month = months.firstOrNull { it.delivery == wanted }
                if (month == null) directory else directory.withMonth(month)
            }
        }
        fun reader() = TradovateNativeHistory(store, "fixture", { now }, { "fixture-market" }, null) { contract, frame, from, until ->
            if (frame.isDaily) requests += Triple(contract, from, until)
            val index = months.indexOfFirst { it.broker == contract.broker }
            val bars = generateSequence(nativeUtcDate(from).minus(1, DateTimeUnit.DAY)) { it.plus(1, DateTimeUnit.DAY) }
                .takeWhile { it <= nativeUtcDate(until) && it <= contract.expirationDate }
                .flatMap { date ->
                    val session = reviewedGlobexSession(product, date) ?: return@flatMap emptySequence()
                    if (session.closesAt > now || frame.isDaily && date == missingDate && index % 2 == 0) return@flatMap emptySequence()
                    val owner = months.indexOfFirst { date < cross(it) }
                    val count = dailyVolumes[contract.broker.contractId to date] ?: when {
                        date == months.getOrNull(index - 1)?.let(::cross)?.minus(1, DateTimeUnit.DAY) -> 100L
                        index == owner -> 500L
                        else -> 100L
                    }
                    val times = if (frame.isDaily) sequenceOf(nativeDateStamp(date)) else
                        generateSequence(session.opensAt) { it + frame.millis }.takeWhile { it < session.closesAt }.filter(session::contains)
                    times.filter { it in from until until && it < contract.lastTradeAt }.map { time ->
                        Candle(time, price(contract), price(contract) + 250_000, price(contract) - 250_000, price(contract), count)
                    }
                }.toList()
            HistoricalRangeResult(bars, cacheable = true)
        }
    }

    @Test fun esAndMesPaginateAcrossQuartersAndYearsWithoutScanningWholeListings() = runTest {
        for (root in listOf("ES", "MES")) {
            val market = Market(root)
            val engine = market.reader()
            val live = engine.liveVolumes(market.reference(), false, market.find)
            val liveId = assertNotNull(live.timeline.at(market.now)).broker
            val firstRolls = engine.refreshLedger(live, market.now, false)
            assertEquals(1, firstRolls.size)
            val september = stamp("2026-09-03T00:00:00Z")
            val expanded = engine.historicalVolumes(live, Timeframe.H1, september, market.find)
            val from = stamp("2024-09-04T00:00:00Z")
            val past = engine.historicalVolumes(expanded, Timeframe.H1, from, market.find)
            val ledger = engine.refreshLedger(past, market.now, false)
            val page = engine.history(past, Timeframe.H1, from, market.now, false, ledger)
            val raw = page.project(Timeframe.H1, NativeFuturesMode.UNADJUSTED, market.now)
            val adjusted = page.project(Timeframe.H1, NativeFuturesMode.BACK_ADJUSTED, market.now)
            assertTrue(raw.candles.first().timeMs < stamp("2024-09-06T00:00:00Z"), page.warning)
            assertTrue(raw.candles.size >= 12_000, "full-density hourly backfill")
            assertTrue(page.sourceBars.groupingBy { it.tradingDate }.eachCount().values.any { it >= 22 })
            assertEquals(raw.candles.map { it.timeMs to it.volume }, adjusted.candles.map { it.timeMs to it.volume })
            assertTrue(page.sourceBars.all { bar -> page.timeline.at(bar.candle.timeMs)?.broker == bar.contract })
            assertTrue(adjusted.adjustmentComplete)
            assertTrue(adjusted.candles.map(Candle::close).distinct().size == 1)
            assertTrue(page.sourceBars.map { it.contract }.distinct().size >= 9)
            assertEquals(liveId, past.timeline.at(market.now)?.broker)
            assertEquals(liveId, live.timeline.at(market.now)?.broker)
            assertTrue(ledger.all { it.evidence.old.type == FuturesReferencePriceType.DAILY_CLOSE &&
                it.evidence.old.tradingDate == it.evidence.boundary.referenceDate &&
                it.evidence.old.tradingDate == it.evidence.next.tradingDate })
            assertTrue(market.requests.all { (_, a, b) -> b - a <= 27 * Timeframe.D1.millis })
            val calls = market.lookup.size
            val restarted = market.reader()
            val againLive = restarted.liveVolumes(market.reference(), false, market.find)
            val again = restarted.historicalVolumes(againLive, Timeframe.H1, from, market.find)
            assertEquals(calls, market.lookup.size)
            assertTrue(past.timeline.matches(again.timeline))
            println("OFFLINE_NATIVE_BACKFILL $root raw=${raw.candles.size} adjusted=${adjusted.candles.size} first=${raw.candles.first().timeMs} pairedRolls=${ledger.size} maximumDailyRequestDays=${market.requests.maxOf { (_, a, b) -> (b-a) / Timeframe.D1.millis }}")
        }
    }

    @Test fun crossoverOnExpiryWaitsForTheNextSessionWithoutReapplyingTheRoll() = runTest {
        val m = Market("ES", "2026-12-17T23:30:00Z", earlyCross = -7)
        val reader = m.reader()
        val before = reader.liveVolumes(m.reference(), false, m.find)
        val old = assertNotNull(before.timeline.at(m.now))
        val following = m.months[m.months.indexOf(old) + 1]
        m.now = stamp("2026-12-21T01:00:00Z")
        val current = reader.liveVolumes(m.reference(), false, m.find)
        val rolled = current.timeline.boundaries.single()
        assertEquals(old.expirationDate, rolled.referenceDate)
        assertEquals(day("2026-12-21").opensAt, rolled.effectiveAt)
        assertTrue(rolled.effectiveAt > old.lastTradeAt)
        assertEquals(following.broker, current.timeline.at(m.now)?.broker)
        val first = reader.refreshLedger(current, m.now, false)
        val again = reader.liveVolumes(m.reference(), false, m.find)
        assertEquals(first, reader.refreshLedger(again, m.now, false))
        assertEquals(1, first.size)
    }

    @Test fun dailyVolumeCheckUsesAllThreeMonthsWithoutAuthorizingAnEarlyOrSkippedRoll() = runTest {
        val market = Market("MES", "2026-07-10T22:40:00Z")
        val day = LocalDate(2026, 7, 10)
        val months = market.months.filter { it.lastTradeAt > market.now }.take(3)
        months.zip(listOf(100L, 500L, 1_000L)).forEach { (month, volume) ->
            market.dailyVolumes[month.broker.contractId to day] = volume
        }
        val directory = market.reader().liveVolumes(market.reference(), false, market.find)
        val check = assertNotNull(directory.volumeCheck?.daily)
        assertEquals(day, check.tradingDay)
        assertEquals(months.map { it.broker.contractId }, check.months.map { it.contractId })
        assertEquals(listOf(100L, 500L, 1_000L), check.months.map { it.volume })
        assertTrue(check.secondNextLeads)
        assertTrue(check.adjacentLeadsEarly)
        assertFalse(check.withinRollWindow)
        assertTrue(directory.timeline.boundaries.isEmpty())
        assertEquals(months.first().broker, directory.timeline.at(market.now)?.broker)
        assertEquals(check, market.reader().liveVolumes(market.reference(), false, market.find).volumeCheck?.daily)
    }

    @Test fun earlyCrossoverWidensOnlyThatPairAndHashBoundariesStayPointInTime() = runTest {
        val market = Market("ES", earlyCross = 18)
        val reader = market.reader()
        val directory = reader.liveVolumes(market.reference(), false, market.find)
        val roll = directory.timeline.boundaries.first()
        assertEquals(LocalDate(2026, 11, 23), roll.referenceDate)
        assertTrue(market.requests.any { (month, a, _) -> month.broker == roll.old.broker &&
            a < nativeDateStamp(roll.referenceDate) })
        assertTrue(market.requests.all { (_, a, b) -> b - a <= 100 * Timeframe.D1.millis })
        val ledger = reader.refreshLedger(directory, market.now, false)
        val before = directory.timeline.priceBasis(ledger, NativeFuturesMode.BACK_ADJUSTED, roll.effectiveAt - 1)
        val after = directory.timeline.priceBasis(ledger, NativeFuturesMode.BACK_ADJUSTED, roll.effectiveAt)
        assertEquals(roll.old.broker, before.active?.broker)
        assertEquals(roll.next.broker, after.active?.broker)
        assertEquals(250_000L, after.offset(roll.old.broker))
    }

    @Test fun offlineMonthsCatchUpInOrderAndDoNotRevertToHigherRetiredVolume() = runTest {
        val market = Market("MES", "2026-06-04T22:40:00Z")
        val june = market.reader().liveVolumes(market.reference(), false, market.find).timeline.at(market.now)
        assertEquals(6, june?.month)
        market.now = stamp("2026-12-16T22:40:00Z")
        val reader = market.reader()
        val recovered = reader.liveVolumes(market.reference(), false, market.find)
        assertEquals(listOf(9, 12, 3), recovered.timeline.boundaries.map { it.next.month })
        assertEquals(3, recovered.timeline.at(market.now)?.month)
        val again = market.reader().liveVolumes(market.reference(), false, market.find)
        assertEquals(recovered.timeline.boundaries, again.timeline.boundaries)
    }

    @Test fun legacySettlementRecordsAreNeverLoadedWithDailyCloseEvenOnSameDate() = runTest {
        val market = Market("ES")
        val reader = market.reader()
        val live = reader.liveVolumes(market.reference(), false, market.find)
        val primary = live.closeEvidence.single()
        val oldBoundary = primary.boundary.copy(policy = "VOLUME_ROLL")
        val legacy = primary.copy(boundary = oldBoundary,
            old = primary.old.copy(type = FuturesReferencePriceType.SETTLEMENT),
            next = primary.next.copy(type = FuturesReferencePriceType.SETTLEMENT, price = primary.next.price + 8_000_000))
        FuturesRollLedger(market.store, "native-roll-v1-fixture-ES").record(legacy, market.now)
        assertFailsWith<IllegalArgumentException> { legacy.copy(boundary = primary.boundary) }
        val result = reader.refreshLedger(live, market.now, false)
        assertEquals(listOf(250_000L), result.map { it.evidence.difference })
        assertEquals(FuturesReferencePriceType.DAILY_CLOSE, result.single().evidence.old.type)
    }

    @Test fun deliveryAliasesAndDecadeCollisionsRequireExpiryIdentity() {
        assertEquals(listOf("ESZ18", "ESZ8"), NativeDelivery(2018, 12).names("ES"))
        assertEquals(listOf("ESH26", "ESH6"), NativeDelivery(2026, 3).names("ES"))
        assertEquals(NativeDelivery(2026, 12), deliveryMonth("ES", "ESZ6", LocalDate(2026, 12, 18)))
        assertEquals(NativeDelivery(2016, 12), deliveryMonth("ES", "ESZ6", LocalDate(2016, 12, 16)))
        assertNull(deliveryMonth("ES", "ESZ16", LocalDate(2026, 12, 18)))
        assertNull(deliveryMonth("ES", "ESZ26", LocalDate(2026, 9, 18)))
        assertNull(deliveryMonth("GC", "GCH7", LocalDate(2027, 3, 29)))
        assertEquals(NativeDelivery(2027, 1), deliveryMonth("CL", "CLF27", LocalDate(2026, 12, 21)))
        val es = Market("ES").months.first()
        val old = es.copy(year = es.year - 10, expirationDate = es.expirationDate.minus(10, DateTimeUnit.YEAR),
            lastTradeAt = cmeIndexLastTradeAt(es.expirationDate.minus(10, DateTimeUnit.YEAR)),
            newOrderUntil = 0, broker = es.broker.copy(contractId = 900, maturityId = 901), tradable = false)
        val registry = FuturesContractRegistry(es.product, es.broker.brokerId, "verified", es.lastTradeAt - 1,
            es.lastTradeAt + 100, listOf(old, es))
        assertEquals(es, registry.bySymbol(es.broker.symbol))
        assertEquals(listOf(old.broker, es.broker), registry.contracts.map { it.broker })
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

}
