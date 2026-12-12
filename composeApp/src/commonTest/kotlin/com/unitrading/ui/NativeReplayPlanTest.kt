package com.unitrading.ui

import com.unitrading.app.ReplayHistoryPage
import com.unitrading.broker.*
import com.unitrading.chart.ReplayState
import kotlinx.datetime.LocalDate
import kotlin.test.*
import kotlin.time.Instant

class NativeReplayPlanTest {
    private val minute = Timeframe.M1.millis
    private val cut = Instant.parse("2026-12-13T23:00:00Z").toEpochMilliseconds()
    private val root = FuturesProductId("CME", "MES", "America/Chicago")
    private fun month(id: Long, name: String, expiry: String): DatedFuturesContract {
        val date = LocalDate.parse(expiry)
        return DatedFuturesContract(root, BrokerFuturesId("fixture", 1, id, id + 100, name),
            date.year, date.month.ordinal + 1, date, cmeIndexLastTradeAt(date), 2, 25, 5.0, "USD", true)
    }
    private val old = month(200, "MESZ6", "2026-12-18")
    private val next = month(201, "MESH7", "2027-03-19")
    private val roll = FuturesRollBoundary(old, next, cut, LocalDate.parse("2026-12-14"), LocalDate.parse("2026-12-11"), "CME_CALENDAR", "fixture")
    private val timeline = FuturesTimeline(old, listOf(roll))
    private val alias = Instrument("MES1!", "MES", "Futures", 2, 25, 1_250_000, minLotsHundredths = 100,
        lotStepHundredths = 100, minStopTicks = 1, isContinuous = true, tradeSymbol = next.broker.symbol,
        nativeContinuous = NativeContinuousStatus(1, NativeRollPhase.ACTIVE, next.broker, backAdjusted = true))
    private val past = Candle(cut - 2 * minute, 550_000, 550_025, 549_975, 550_000, 20)
    private val present = Candle(cut, 550_500, 550_700, 550_400, 550_525, 18)
    private val overlap = Candle(cut, 549_925, 550_025, 549_850, 549_950, 11)

    private fun series(observed: Long): ReplaySeries {
        fun quote(id: BrokerFuturesId, price: Long) = FuturesReferenceQuote(id, roll.referenceDate, FuturesReferencePriceType.DAILY_CLOSE,
            price, "ETH", "fixture", observed)
        val record = FuturesRollRecord(1, FuturesRollEvidence(roll, quote(old.broker, 550_000), quote(next.broker, 550_500)), observed)
        val plan = NativeReplayPlan(timeline, listOf(record), NativeFuturesMode.BACK_ADJUSTED)
        val after = ReplayHistoryPage(listOf(past, present), retired = mapOf(old.broker to listOf(overlap)), timeline = timeline)
        val window = ReplayMinuteWindow(CandleHistorySpan(past.timeMs, cut + 20 * minute), ReplayHistoryPage(), after, native = plan)
        return ReplaySeries(alias, window.candles, window)
    }

    @Test fun lateEvidenceChangesOnlyTheVisiblePriceBasisAndRestartRestoresTheEarlierView() {
        val observed = cut + 2 * minute
        val source = series(observed)
        assertEquals(listOf(past), source.displayed(cut - 1))
        assertEquals(listOf(present), source.displayed(cut + minute))
        assertEquals(listOf(550_500L, 550_525L), source.displayed(observed).map { it.close })
        assertEquals(listOf(past, present), source.displayed(observed, false))
        val plan = assertNotNull(source.native)
        assertEquals("MESZ6", plan.display(alias, cut - 1).tradeSymbol)
        assertEquals("MESH7", plan.display(alias, cut + minute).tradeSymbol)
        assertEquals(next.broker.contractId to 1L, plan.version(observed))
        source.reset(null)
        assertEquals(listOf(past), source.displayed(cut - 1))
        assertFailsWith<IllegalArgumentException> { source.append(ReplayHistoryPage(listOf(present))) }
    }

    @Test fun newMonthHighCannotFillAnOldMonthStopOrPendingOrder() {
        val source = series(cut)
        val oldSpec = alias.copy(symbol = old.broker.symbol, isContinuous = false, nativeContinuous = null)
        val newSpec = oldSpec.copy(symbol = next.broker.symbol)
        val staged = ReplayState(0).open(oldSpec, past, Side.BUY, 100, 549_900, 550_200)
            .enqueue(oldSpec, Side.SELL, OrderKind.LIMIT, 100, 550_250, 550_450, 550_000, past.close)
        val after = staged.advance(newSpec, present)
        assertEquals(1, after.positions.size)
        assertEquals(1, after.pending.size)
        assertTrue(after.trades.isEmpty())
        val oldMarket = ReplayOrderMarket(source, oldSpec, old)
        val newMarket = ReplayOrderMarket(source, newSpec, next)
        val dated = assertNotNull(oldMarket.nextRetired(cut))
        val matched = after.advance(oldSpec, dated)
        assertEquals("MESZ6", matched.trades.single().position.symbol)
        assertEquals(549_900L, matched.trades.single().exit)
        newMarket.record(present)
        oldMarket.record(dated)
        assertEquals(present, source.mark)
        assertEquals(overlap, oldMarket.mark)
    }

    @Test fun aReplayRejectsPagesFromAnotherRawRevisionEvenWithTheSamePricesAndMonths() {
        val plan = NativeReplayPlan(timeline, emptyList(), NativeFuturesMode.UNADJUSTED,
            marketSource = "fixture", rawHistoryRevision = 10)
        val first = ReplayHistoryPage(listOf(past, present), timeline = timeline, marketSource = "fixture", rawHistoryRevision = 10)
        plan.checkPage(first)
        assertEquals(10L, plan.historyVersion(alias.symbol, cut, 12L, true).sourceRevisionFingerprint)
        assertFailsWith<IllegalArgumentException> { plan.checkPage(first.copy(rawHistoryRevision = 11)) }
        assertFailsWith<IllegalArgumentException> { plan.checkPage(first.copy(marketSource = "other")) }
        plan.checkPage(ReplayHistoryPage())
    }
}
