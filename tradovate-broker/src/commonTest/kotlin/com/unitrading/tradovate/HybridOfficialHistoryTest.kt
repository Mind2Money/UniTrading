package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.json.*
import kotlin.test.*

class HybridOfficialHistoryTest {
    private class Disk : CandleCacheStore {
        val files = mutableMapOf<String, String>()
        override suspend fun read(key: String) = files[key]
        override suspend fun write(key: String, value: String) { files[key] = value }
        override suspend fun keys(prefix: String) = files.keys.filter { it.startsWith(prefix) }
        override suspend fun delete(key: String) { files.remove(key) }
    }

    private class Market(val root: String, val nativeDifference: Long = 50, spanDays: Int = 117, edge: Int = 53, val start: LocalDate = LocalDate(2025, 12, 1)) {
        val rule = requireNotNull(nativeFuturesRule(root))
        val product = FuturesProductId(rule.exchange, root, "America/Chicago")
        val sessions = (0..spanDays).mapNotNull { reviewedGlobexSession(product, start.plus(it, DateTimeUnit.DAY)) }
        val boundary = sessions[edge]
        val now = sessions.last().closesAt
        val owner = DatedFuturesContract(product, BrokerFuturesId("test", 30, 401, 501, "${root}M6"),
            2026, 6, LocalDate(2026, 6, 19), now + 100 * Timeframe.D1.millis, 6, 1, 1.0, "USD", true)
        val timeline = FuturesTimeline(owner, emptyList(), boundary)
        val directory = NativeTradovateDirectory(FuturesContractRegistry(product, "test", "wire", now, now + 1, listOf(owner)),
            FuturesExchangeCalendar("fixture-exchange-schedule", sessions, confirmedClosedDates =
                (0..spanDays).map { start.plus(it, DateTimeUnit.DAY) }.toSet() - sessions.map { it.tradingDate }.toSet()), emptyMap(), timeline)
        val series = NativeCacheSeries("test", "demo/market", "${root}1!", Timeframe.H1)
        val disk = Disk()
        var shift = 0L
        var missing = false
        var gap: CandleHistorySpan? = null
        var omitReference = false
        var intradayMissing = false
        var inaccessible = false
        var changeIntradayVolume = false
        var earlier: Boolean? = true
        var requests = 0
        val allBars = sessions.flatMapIndexed { i, session ->
            generateSequence(session.opensAt) { it + Timeframe.H1.millis }.takeWhile { it < session.closesAt }.filter(session::contains)
                .map { t -> Candle(t, i - 50L, i - 48L, i - 52L, i - 49L, 17L) }.toList()
        }
        val daily = sessions.mapIndexed { i, day -> Candle(nativeDateStamp(day.tradingDate), i - 50L, i - 48L, i - 52L, i - 49L, 71L) }
        fun provider() = OfficialHistoryProvider(disk, { now }, { _, _ -> if (inaccessible) null else 901L },
            { symbol, frame, from, until ->
                assertEquals("@$root", symbol)
                requests++
                val rows = if (frame.isDaily) daily else allBars
                val result = rows.filter { it.timeMs in from until until && !missing && (frame.isDaily || gap?.let { hole -> it.timeMs in hole.start until hole.end } != true) && !(intradayMissing && !frame.isDaily) }.map {
                    val shifted = it.shiftPrices(shift)
                    if (changeIntradayVolume && !frame.isDaily) shifted.copy(volume = 32) else shifted
                }
                val edges = gap?.takeIf { !frame.isDaily && from < it.start && it.end < until }
                    ?.let { listOf(CandleHistorySpan(from, it.start), CandleHistorySpan(it.end, until)) }.orEmpty()
                HistoricalRangeResult(result.filterNot { omitReference && frame.isDaily &&
                    it.timeMs == nativeDateStamp(sessions[sessions.indexOf(boundary) - 1].tradingDate) },
                    cacheable = true, verifiedCoverage = edges)
            }, { _, _, _ -> earlier })
        suspend fun page(provider: OfficialHistoryProvider, a: Int, b: Int) =
            provider.page(series, directory, Timeframe.H1, sessions[a].opensAt, sessions[b].opensAt, emptyList(), false,
                { _, range, _ -> daily.filter { it.timeMs in range.start until range.end }.map { it.shiftPrices(nativeDifference) } }, { true })
    }

    @Test fun disconnectedVendorMonthsAreNeverPublishedAsCompleteAndRepairRestoresEveryBar() = runTest {
        val m = Market("ES", spanDays = 360, edge = 222)
        val missing = CandleHistorySpan(m.sessions[61].opensAt, m.sessions[103].opensAt)
        m.gap = missing
        val first = assertNotNull(m.page(m.provider(), 12, 160))
        assertEquals(HistoricalRangeStatus.PARTIAL, first.status)
        assertTrue(first.spans.none { it.start < missing.end && missing.start < it.end })
        m.gap = null
        val repaired = assertNotNull(m.page(m.provider(), 12, 160))
        assertEquals(HistoricalRangeStatus.COMPLETE, repaired.status)
        assertEquals(m.allBars.filter { it.timeMs in m.sessions[12].opensAt until m.sessions[160].opensAt },
            repaired.history!!.bars.map { it.candle })
    }

    @Test fun referenceCannotBorrowAnotherDaysCloseForTheSelectedBoundary() = runTest {
        val m = Market("NQ")
        m.omitReference = true
        assertNull(m.page(m.provider(), 10, 45)?.history)
    }

    @Test fun sameDayBridgeAcceptsAllSixRootsBothSignsZeroAndNegativePrices() = runTest {
        for (root in listOf("ES", "MES", "NQ", "MNQ", "GC", "CL")) for (difference in listOf(-65L, 0L, 180L)) {
            val m = Market(root, difference)
            val part = assertNotNull(m.page(m.provider(), 14, 40))
            val saved = assertNotNull(part.history)
            assertEquals(difference, saved.bridgeOffset)
            assertEquals(HistoricalRangeStatus.COMPLETE, part.status)
            val h = NativeFuturesHistory(m.timeline, emptyList(), Timeframe.H1, emptyList(), emptyList(), official = saved)
            val raw = h.project(Timeframe.H1, NativeFuturesMode.UNADJUSTED, m.now).candles
            val adjusted = h.project(Timeframe.H1, NativeFuturesMode.BACK_ADJUSTED, m.now).candles
            assertTrue(raw.size > 500)
            assertEquals(m.allBars.filter { it.timeMs in m.sessions[14].opensAt until m.sessions[40].opensAt }, raw)
            assertEquals(raw.map { it.shiftPrices(difference) }, adjusted)
            assertNull(h.origin(raw.first()))
            assertTrue(h.project(Timeframe.H1, NativeFuturesMode.BACK_ADJUSTED, m.now - 1).candles.isEmpty())
        }
    }

    @Test fun overlapChecksFullOhlcvAndRestartsReuseUntouchedRawBlocks() = runTest {
        val m = Market("CL")
        val old = assertNotNull(m.page(m.provider(), 21, 40)).history
        val raw = m.disk.files.filterKeys { it.startsWith(OFFICIAL_RAW_CACHE_PREFIX) }
        assertTrue(raw.isNotEmpty())
        val reads = m.requests
        m.inaccessible = true
        assertEquals(old, assertNotNull(m.page(m.provider(), 21, 40)).history)
        assertEquals(reads, m.requests)
        m.inaccessible = false
        m.shift = -200
        val normalized = assertNotNull(m.page(m.provider(), 10, 21))
        assertEquals(m.allBars.filter { it.timeMs in m.sessions[10].opensAt until m.sessions[21].opensAt },
            normalized.history!!.bars.map { it.candle })
        assertTrue(raw.all { (key, value) -> m.disk.files[key] == value })
        m.changeIntradayVolume = true
        val before = m.disk.files.toMap()
        val refused = assertNotNull(m.page(m.provider(), 1, 10))
        assertEquals(OFFICIAL_BASIS_CHANGED, refused.notice)
        assertTrue(refused.history!!.bars.isEmpty())
        assertEquals(before, m.disk.files)
    }

    @Test fun corruptRawBlockIsFetchedAgainAndAbsenceRequiresAnUnboundedProbe() = runTest {
        val m = Market("ES")
        assertNotNull(m.page(m.provider(), 12, 30))
        val key = m.disk.files.keys.first { it.startsWith(OFFICIAL_RAW_CACHE_PREFIX) }
        val original = m.disk.files.getValue(key)
        m.disk.files[key] = "truncated"
        assertTrue(assertNotNull(m.page(m.provider(), 12, 30)).history!!.bars.isNotEmpty())
        assertEquals(original, m.disk.files[key])
        m.missing = true
        // A missing overlap or reference is retryable and can never prove an absolute beginning.
        assertEquals(HistoricalRangeStatus.RETRY, assertNotNull(m.page(m.provider(), 2, 12)).status)
        val absent = Market("CL").apply { inaccessible = true }
        assertNull(absent.page(absent.provider(), 2, 12))
    }

    @Test fun yearlyPagesRetainBrokerDensityAndReloadWithoutMarketRequests() = runTest {
        val market = Market("MES", spanDays = 820, edge = 545, start = LocalDate(2023, 10, 2))
        val provider = market.provider()
        val rows = mutableListOf<Candle>()
        var right = 530
        while (right > 0) {
            val left = (right - 53).coerceAtLeast(0)
            val result = assertNotNull(market.page(provider, left, right))
            assertEquals(HistoricalRangeStatus.COMPLETE, result.status)
            rows.addAll(0, requireNotNull(result.history).bars.map { it.candle })
            right = left
        }
        assertEquals(market.allBars.filter { it.timeMs < market.sessions[530].opensAt }, rows)
        assertTrue(rows.size > 11_000)
        assertTrue(nativeUtcDate(rows.first().timeMs).year + 1 < nativeUtcDate(rows.last().timeMs).year)
        val calls = market.requests
        market.inaccessible = true
        assertEquals(rows, market.page(market.provider(), 0, 530)!!.history!!.bars.map { it.candle })
        assertEquals(calls, market.requests)
    }

    @Test fun onlyAnExhaustedUnboundedRequestMarksTheStartOfHistory() = runTest {
        for (earlier in listOf(true, null, false)) {
            val m = Market("NQ")
            val original = assertNotNull(m.page(m.provider(), 32, 48)).history
            m.earlier = earlier
            m.intradayMissing = true
            val page = assertNotNull(m.page(m.provider(), 12, 32))
            assertEquals(if (earlier == false) HistoricalRangeStatus.SOURCE_LIMIT else HistoricalRangeStatus.RETRY, page.status)
            assertEquals(original, assertNotNull(m.page(m.provider(), 32, 48)).history)
            m.intradayMissing = false
            assertTrue(assertNotNull(m.page(m.provider(), 12, 32)).history!!.bars.isNotEmpty())
        }
    }

    @Test fun fullDeliveryAndListedGoldAreIndependentOfCandidateEligibility() {
        assertEquals(NativeDelivery(2021, 12), listedDelivery("ES", "ESZ1", LocalDate(2021, 12, 17), 202112))
        assertEquals(NativeDelivery(2031, 12), listedDelivery("CL", "CLZ1", LocalDate(2031, 11, 20), 203112))
        assertNull(listedDelivery("CL", "CLZ1", LocalDate(2031, 11, 20), 202112))
        assertEquals(NativeDelivery(2027, 1), listedDelivery("GC", "GCF2027", LocalDate(2027, 1, 27), 202701))
        assertFalse(1 in nativeFuturesRule("GC")!!.primaryMonths)
        assertNull(nativeFuturesSymbol("ZB"))
    }

    @Test fun exactContractsSurviveMissingHugeOrMisleadingProductDirectories() = runTest {
        val owner = LocalDate(2026, 12, 12)
        fun json(body: String) = Json.parseToJsonElement(body)
        val contract = json("""{"name":"CLF7","id":5,"contractMaturityId":6}""")
        val maturity = json("""{"id":6,"productId":7,"expirationDate":"2026-12-21","expirationMonth":202701}""")
        for (length in listOf(0, 240)) {
            val paths = mutableListOf<String>()
            val found = nearbyContracts("CL", 7, owner) { path ->
                paths += path
                when {
                    path.startsWith("contract/finds") -> JsonArray(emptyList())
                    path.startsWith("contractMaturity/deps") -> JsonArray(List(length) { i ->
                        json("""{"id":${100 + i},"productId":7,"expirationDate":"2031-11-20"}""")
                    })
                    path == "contract/find?name=CLF7" -> contract
                    path == "contractMaturity/item?id=6" -> maturity
                    else -> JsonNull
                }
            }
            assertEquals(listOf(contract), found.contracts)
            assertEquals(listOf(maturity), found.maturities)
            assertFalse(paths.any { it.startsWith("tradingSession/") || it.startsWith("contract/ldeps") })
        }
    }
}
