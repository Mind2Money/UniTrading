package com.unitrading.ui

import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import com.unitrading.broker.orderflow.*
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class OrderFlowSweepsTest {
    private val at = 1_798_589_000_000L
    private val spec = Instrument("MESZ6", "Micro E-mini S&P 500", "期货", 2, 25, 1_250_000)
    private val contract = TradeContract(MarketSession(MarketProvider.RITHMIC), spec, CmeElectronicSession(at, at + 100_000))

    private fun trade(seq: Long, ms: Long, ticks: Int, qty: Long, side: Side? = Side.BUY, id: Long? = null) =
        TapePrint(seq, MarketTrade(at + ms, 550_000L + 25L * ticks, qty, side, tradeId = id))

    private fun batch(added: List<TapePrint>, removed: List<TapePrint> = emptyList()) =
        TradeBatch(contract, TapeStatus.LIVE, reset = false, added = added, removed = removed)

    @Test fun cvdExtremaFollowExecutionTimeAndSurviveHistoryPrependingAndRemoval() {
        val model = FlowAccumulator()
        val first = trade(1, 0, 0, 7, Side.SELL)
        val high = trade(2, 60_001, 0, 19)
        val low = trade(3, 60_002, 0, 34, Side.SELL)
        val last = trade(4, 60_003, 0, 20)
        val neutral = trade(5, 60_004, 0, 300, null)
        val settings = FlowQuery(Timeframe.M1)
        val current = model.update(settings, batch(listOf(last, neutral)))
        assertEquals(20L, current.cvd.single().high)
        val all = model.update(settings, batch(listOf(low, first, high)))
        fun ohlc(c: Candle) = listOf(c.open, c.high, c.low, c.close)
        assertEquals(listOf(0L, 0L, -7L, -7L), ohlc(all.cvd.first()))
        assertEquals(listOf(-7L, 12L, -22L, -2L), ohlc(all.cvd.last()))
        assertEquals(all.analysis.bars.map { it.cumulativeDelta }, all.cvd.map { it.close })
        assertEquals(all.cvd, model.update(settings.copy(bubble = BubbleSettings(100L), side = FlowSide.SELL)).cvd)
        val less = model.update(settings, batch(emptyList(), listOf(low)))
        assertEquals(listOf(-7L, 32L, -7L, 32L), ohlc(less.cvd.last()))
        val reset = model.update(settings, TradeBatch(contract, TapeStatus.LIVE, reset = true, added = listOf(neutral)))
        assertEquals(listOf(0L,0L,0L,0L), ohlc(reset.cvd.single()))
        assertEquals(300L, reset.cvd.single().volume)
    }

    @Test fun crosshairSnapsToSharedCandleCentersIncludingTheInset() {
        val axis = FlowAxis(10, .1f)
        assertEquals(null, axis.index(0f))
        assertEquals(null, axis.index(1f))
        for (i in 0..9) assertEquals(i, axis.index(axis.x(i)))
        assertEquals(1, FlowAxis(3, .16f).index(.5f))
        val range = FlowScale().range(54_000.0, 56_000.0)
        assertEquals(55_000L, range.valueAt(.5f, 25))
        assertEquals(0L, range.valueAt(.456f, 25) % 25)
    }

    private fun engine(min: Long = 5, price: SweepPrice = SweepPrice.LAST, sliding: Boolean = true) =
        SweepBubbles(BubbleSettings(min, BubbleWindow.MS_100, sliding), price)

    private fun precise(seq: Long, us: Long, ticks: Int, qty: Long, side: Side = Side.BUY) =
        TapePrint(seq, MarketTrade(at + us / 1_000, 550_000L + 25L * ticks, qty, side, timeUs = at * 1_000 + us))

    private fun adjacent(min: Long = 30, price: SweepPrice = SweepPrice.MID) =
        SweepBubbles(BubbleSettings(min, BubbleWindow.MS_5, sliding = true), price)

    @Test fun adjacentGapsUseMicrosecondsAndOnlyApplyThresholdAfterTheSweep() {
        // Both gaps are under 5 ms even though the truncated millisecond values differ by 5.
        val prints = listOf(precise(1, 600, 0, 30), precise(2, 5_520, 8, 5), precise(3, 10_430, 15, 5),
            precise(4, 15_430, 16, 9), precise(5, 15_431, 25, 21))
        val feed = batch(prints)
        val group = adjacent().apply(feed).single()
        assertEquals(prints.take(3), group.parts)
        assertEquals(40L, group.size)
        assertEquals(550_200L, group.price)
        assertEquals(group, adjacent(40).apply(feed).single())
        assertTrue(adjacent(41).apply(feed).isEmpty())
        // Millisecond-only sources still honour the exclusive upper bound.
        assertTrue(adjacent().apply(batch(listOf(trade(1, 0, 0, 20), trade(2, 5, 1, 10)))).isEmpty())
        assertEquals(30L, adjacent().apply(batch(listOf(trade(1, 0, 0, 20), trade(2, 4, 1, 10)))).single().size)
    }

    @Test fun markerAppearanceIsIndependentOfEligibilityAndOfOtherZones() {
        val base = BubbleZones()
        val changed = base.withRule(BubbleZone.UPPER,
            base.upper.copy(scale = 1.5f, labels = false, shape = BubbleShape.DIAMOND))
            .withRule(BubbleZone.BODY, base.body.copy(labelMinimum = 42L, scale = .75f))
        assertEquals(base.filters(), changed.filters())
        assertTrue(!changed.upper.showsSize(300))
        assertTrue(!changed.body.showsSize(41))
        assertTrue(changed.body.showsSize(42))
        assertTrue(!changed.lower.showsSize(4))
        assertTrue(changed.lower.showsSize(5))
        assertEquals(1f, changed.lower.scale)
        assertTrue(!changed.styled(BubbleStyle(labels = false)).lower.showsSize(100))
        assertTrue(changed.copy(body = changed.body.copy(minimum = 40L)).filters() != base.filters())
        assertTrue(changed.copy(body = changed.body.copy(enabled = false)).filters() != base.filters())
    }

    @Test fun customGapUsesStrictMicrosecondBoundsAndRebuildsFromLocalTape() {
        val model = FlowAccumulator()
        val query = FlowQuery(Timeframe.M1, bubble = BubbleSettings(30, BubbleWindow.MS_5, true),
            sweep = true, placement = SweepPrice.MID)
        val prints = listOf(precise(1, 100, 0, 15), precise(2, 17_099, 8, 15), precise(3, 34_099, 9, 30))
        val first = model.update(query, batch(prints))
        assertEquals(listOf(30L), first.large.map { it.size })
        val manual = model.update(query.copy(adjacentMs = 17))
        assertEquals(listOf(30L, 30L), manual.large.map { it.size })
        assertEquals(17L, manual.gapMs)
        assertEquals(first.candles, manual.candles)
        assertEquals(listOf(60L), model.update(query.copy(adjacentMs = 1000)).large.map { it.size })
        assertEquals(first.large, model.update(query.copy(adjacentMs = null)).large)
    }

    @Test fun automaticGapOnlyUsesEligiblePairsAndStaysFixedUntilANewSnapshot() {
        val model = FlowAccumulator()
        val query = FlowQuery(Timeframe.M1, bubble = BubbleSettings(30, BubbleWindow.MS_5, true),
            sweep = true, placement = SweepPrice.MID, adjacentMs = null)
        fun series(stepUs: Long) = (0..32).map { precise(it + 1L, it * stepUs, it, 1) }
        val invalid = (0..40).map { precise(it + 1L, it * 100L, -it, 1) }
        assertEquals(null, estimateGapMs(invalid, 25))
        assertEquals(null, estimateGapMs(series(0), 25))
        assertEquals(null, estimateGapMs(series(50_000), 25))
        assertEquals(1L, estimateGapMs(series(999), 25))
        assertEquals(50L, estimateGapMs(series(49_999), 25))
        val measured = series(7_000)
        val early = model.update(query, batch(measured.dropLast(1)))
        assertEquals(5L, early.gapMs)
        val full = model.update(query, batch(measured.takeLast(1)))
        assertEquals(8L, full.gapMs)
        assertEquals(33L, full.large.single().size)
        val live = (33..144).map { precise(it + 1L, 224_000L + (it - 32) * 200, it, 1) }
        assertEquals(8L, model.update(query, batch(live)).gapMs)
        assertEquals(1L, model.update(query, batch(live.asReversed()).copy(reset = true)).gapMs)
    }

    @Test fun lateMicrosecondsRestoreTheExchangeOrderWithinOneMillisecond() {
        val later = precise(1, 970, 3, 15)
        val earlier = precise(2, 310, 0, 15)
        val engine = adjacent()
        assertTrue(engine.apply(batch(listOf(later))).isEmpty())
        val item = engine.apply(batch(listOf(earlier))).single()
        assertEquals(listOf(earlier, later), item.parts)
        assertEquals(30L, item.size)
    }

    @Test fun adjacentMidpointCanSkipUntradedTicksAndUsesTheCompletionCandle() {
        val boundary = ((at.floorDiv(60_000) + 1) * 60_000 - at) * 1_000
        val prints = listOf(precise(1, boundary - 1_200, 7, 15, Side.SELL),
            precise(2, boundary + 500, 0, 15, Side.SELL))
        val group = adjacent().apply(batch(prints)).single()
        assertEquals(550_100L, group.price) // 3.5 ticks rounds up, even on a sell.
        assertEquals(550_000L, group.zonePrice)
        assertEquals(prints.last().trade.timeMs, group.markerMs)
        assertEquals(550_175L, adjacent(price = SweepPrice.VWAP).apply(batch(prints)).single().price)
    }

    @Test fun adjacentZoneThresholdUsesLastPriceAndLateCorrectionsSplitTheGroup() {
        val first = precise(1, 0, 0, 17)
        val last = precise(3, 4_100, 7, 13)
        val close = precise(4, 12_000, 4, 1)
        val zone = ZoneRule(BubbleShape.CIRCLE, minimum = 31)
        val query = FlowQuery(Timeframe.M1, bubble = BubbleSettings(30, BubbleWindow.MS_5, true),
            sweep = true, placement = SweepPrice.MID, zones = BubbleZones(upper = zone))
        val model = FlowAccumulator()
        assertTrue(model.update(query, batch(listOf(last, close))).large.isEmpty())
        assertTrue(model.update(query, batch(listOf(first))).large.isEmpty())
        val visible = query.copy(zones = BubbleZones())
        val view = model.update(visible)
        val group = view.large.single()
        assertEquals(BubbleZone.BODY, view.candles.single().bubbleZone(group.price))
        assertEquals(BubbleZone.UPPER, view.zoneOf(group))
        val barrier = listOf(precise(2, 1_100, 1, 1, Side.SELL))
        assertTrue(model.update(visible, batch(barrier)).large.isEmpty())
        assertEquals(group, model.update(visible, batch(emptyList(), barrier)).large.single())
    }

    @Test fun threeAdjacentLevelsMeetOneThresholdAndKeepTheirExecutions() {
        val fills = listOf(trade(1, 10, 0, 12), trade(2, 20, 1, 15), trade(3, 35, 2, 18))
        val feed = batch(fills)
        assertTrue(BubbleEngine(BubbleSettings(30, BubbleWindow.MS_100, true)).apply(feed).isEmpty())
        val bubble = engine(30).apply(feed).single()
        assertEquals(45L, bubble.size)
        assertEquals(18L, bubble.largestPrint)
        assertEquals(fills, bubble.parts)
        assertEquals(at + 35, bubble.lastMs)
        assertEquals(550_050L, bubble.price)
        assertEquals(550_000L, engine(30, SweepPrice.FIRST).apply(feed).single().price)
        assertEquals(550_025L, engine(30, SweepPrice.VWAP).apply(feed).single().price)
        val sell = batch(listOf(trade(4, 40, 1, 2, Side.SELL), trade(5, 50, 0, 2, Side.SELL),
            trade(6, 60, 0, 1, Side.SELL)))
        assertEquals(550_000L, engine(price = SweepPrice.VWAP).apply(sell).single().price)
    }

    @Test fun reversingJumpingAndUnknownExecutionsSeparateSweeps() {
        val prints = listOf(
            trade(1, 1, 1, 3), trade(2, 2, 0, 3), trade(3, 3, 2, 3),
            trade(4, 4, 2, 3, Side.SELL), trade(5, 5, 3, 3, Side.SELL),
            trade(6, 6, 3, 3, null), trade(7, 7, 3, 3, null), trade(8, 8, 3, 5, null),
            trade(9, 9, 3, 3, Side.SELL), trade(10, 10, 2, 2, Side.SELL),
        )
        val result = engine().apply(batch(prints))
        assertEquals(listOf(null, Side.SELL), result.map { it.side })
        assertEquals(listOf(listOf(8L), listOf(9L, 10L)), result.map { it.parts.map(TapePrint::sequence) })
    }

    @Test fun eligibleWindowClosesAtExclusiveBoundAndNeverReusesAPrint() {
        val fills = listOf(trade(1, 0, 0, 2), trade(2, 70, 0, 2), trade(3, 120, 1, 3),
            trade(4, 169, 2, 1), trade(5, 170, 3, 5))
        val result = engine().apply(batch(fills))
        assertEquals(listOf(6L, 5L), result.map { it.size })
        assertEquals(listOf(at + 70, at + 170), result.map { it.firstMs })
        assertEquals(fills.drop(1), result.flatMap { it.parts })
        val boundary = batch(listOf(trade(6, 99, 1, 3), trade(7, 100, 2, 2)))
        assertTrue(engine(sliding = false).apply(boundary).isEmpty())
        assertEquals(5L, engine().apply(boundary).single().size)
    }

    @Test fun sameMillisecondUsesTradeIdThenSequenceAndLateBarriersAreReversible() {
        val first = trade(3, 30, 0, 3, id = 41)
        val second = trade(1, 30, 1, 2, id = 42)
        val third = trade(2, 30, 2, 2, id = 42)
        val stop = trade(4, 30, 0, 1, Side.SELL, id = 41)
        val e = engine()
        assertTrue(e.apply(batch(listOf(third, second))).isEmpty())
        val history = e.apply(batch(listOf(first)))
        assertEquals(listOf(first, second, third), history.single().parts)
        assertTrue(e.apply(batch(listOf(stop))).isEmpty())
        assertEquals(history, e.apply(batch(emptyList(), listOf(stop))))
        val extended = e.apply(batch(listOf(trade(5, 31, 3, 2))))
        assertEquals(9L, extended.single().size)
        assertEquals(7L, history.single().size)
        assertTrue(e.apply(TradeBatch(contract, TapeStatus.SUBSCRIBING, reset = true)).isEmpty())
        assertTrue(e.apply(batch(listOf(first))).isEmpty())
        val next = TradeContract(MarketSession(MarketProvider.TRADOVATE), spec, contract.tradingDay)
        assertTrue(e.apply(TradeBatch(next, TapeStatus.LIVE, reset = false, added = listOf(second))).isEmpty())
        assertTrue(e.apply(TradeBatch(null, TapeStatus.DISCONNECTED)).isEmpty())
    }

    @Test fun mixedHistoricalAndLiveBatchesMatchChronologicalReplay() {
        val rng = Random(740)
        val samples = List(600) { i ->
            val side = when (i % 17) { 16 -> null; in 0..7 -> Side.BUY; else -> Side.SELL }
            val level = if (side == Side.BUY) (i % 8) / 2 else 8 - i % 17
            trade(i + 1L, (i / 3) * 24L, level, rng.nextLong(1, 5), side)
        }
        for (sliding in listOf(true, false)) {
            val incremental = engine(sliding = sliding)
            val known = mutableListOf<TapePrint>()
            fun verify(added: List<TapePrint>, removed: List<TapePrint> = emptyList()) {
                known.removeAll(removed.toSet())
                known.addAll(added)
                val actual = incremental.apply(batch(added, removed))
                val replay = engine(sliding = sliding).apply(batch(known))
                assertEquals(replay, actual)
            }
            for (page in samples.chunked(31).shuffled(rng)) verify(page.shuffled(rng))
            for (row in samples.shuffled(rng).take(16)) {
                verify(emptyList(), listOf(row))
                verify(listOf(row))
            }
            verify(emptyList(), samples)
            for (row in samples.take(35)) verify(listOf(row))
        }
    }

    @Test fun thresholdsOnOtherZonesCannotSplitBodyWindows() {
        val fills = listOf(trade(1, 0, 0, 3), trade(2, 70, 0, 3), trade(3, 120, 0, 7))
        for (sweep in listOf(true, false)) {
            val model = FlowAccumulator()
            val zones = BubbleZones(upper = ZoneRule(BubbleShape.DOWN, minimum = 5))
            val query = FlowQuery(Timeframe.M1, bubble = BubbleSettings(10, BubbleWindow.MS_100, true),
                zones = zones, sweep = sweep)
            val group = model.update(query, batch(fills)).large.single()
            assertEquals(fills.drop(1), group.parts)
            assertEquals(10L, group.size)
            assertEquals(group, model.update(query.copy(zones = BubbleZones())).large.single())
        }
    }

    @Test fun overlappingLocationWindowsNeverCountASecondFillTwice() {
        // The first two fills end in the upper wick. The last pair ends in the body.
        val prints = listOf(trade(10, 1, -1, 1, Side.BUY), trade(1, 5, 0, 3, Side.SELL),
            trade(2, 75, 0, 3, Side.SELL), trade(3, 125, -1, 7, Side.SELL))
        val zones = BubbleZones(upper = ZoneRule(BubbleShape.DOWN, minimum = 5))
        val q = FlowQuery(Timeframe.M1, bubble = BubbleSettings(10, BubbleWindow.MS_100, true),
            zones = zones, sweep = true)
        val data = FlowAccumulator().update(q, batch(prints))
        assertEquals(6L, data.large.single().size)
        assertEquals(6L, data.sell)
        assertEquals(14L, data.analysis.totalVolume)
    }

    @Test fun selectedPriceAlwaysLandsInACandleThatTradedThere() {
        val t = (at.floorDiv(60_000) + 1) * 60_000 - at
        val fills = listOf(trade(1, t - 5, 0, 4), trade(2, t + 1, 1, 2))
        val q = FlowQuery(Timeframe.M1, bubble = BubbleSettings(5, BubbleWindow.MS_100, true),
            sweep = true, placement = SweepPrice.FIRST)
        val model = FlowAccumulator()
        val first = model.update(q, batch(fills))
        assertEquals(2, first.candles.size)
        assertEquals(BubbleZone.BODY, first.zoneOf(first.large.single()))
        assertEquals(at + t - 5, first.large.single().markerMs)
        assertEquals(at + t + 1, model.update(q.copy(placement = SweepPrice.LAST)).large.single().markerMs)
    }
}
