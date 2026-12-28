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

    private fun engine(min: Long = 5, price: SweepPrice = SweepPrice.LAST, sliding: Boolean = true) =
        SweepBubbles(BubbleSettings(min, BubbleWindow.MS_100, sliding), price)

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
