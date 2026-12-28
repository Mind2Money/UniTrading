package com.unitrading.broker.marketdata

import com.unitrading.broker.*
import com.unitrading.broker.orderflow.*
import kotlin.random.Random
import kotlin.test.*

class OrderFlowEngineTest {
    private val contract = TradeContract(MarketSession(MarketProvider.TRADOVATE),
        Instrument("MESZ6", "MES", "Future", 2, 25, 1_250_000), CmeElectronicSession(0, 86_400_000))

    private fun trade(time: Long, size: Long, side: Side? = Side.BUY, price: Long = 100, id: Long? = null) =
        MarketTrade(time, price, size, side, id)

    @Test fun liveBeforeHistoryDeduplicatesIdsButRetainsIdenticalAnonymousPrints() {
        val window = TradeWindow(contract, 4)
        val live = trade(250, 7, id = 3)
        window.accept(listOf(live), TapeStatus.LIVE)
        val page = window.accept(listOf(trade(240, 4, id = 2), live, trade(230, 2, id = 1)), TapeStatus.LIVE)!!
        assertEquals(listOf(1L, 2L), page.added.map { it.trade.tradeId })
        assertNull(window.accept(listOf(live), TapeStatus.LIVE))
        val same = trade(260, 9)
        val batch = window.accept(listOf(same, same, trade(1, 10)), TapeStatus.LIVE)!!
        assertTrue(batch.truncated)
        assertEquals(listOf(1L), batch.removed.map { it.trade.tradeId })
        assertEquals(listOf(same, same), batch.added.map { it.trade })
        assertEquals(listOf(240L, 250L, 260L, 260L), window.snapshot().added.map { it.trade.timeMs })
    }

    @Test fun singleAndAggregatedThresholdsUseExactPriceSideAndHalfOpenIntervals() {
        for (mode in BubbleWindow.entries.filter { it != BubbleWindow.SINGLE }) {
            val width = mode.millis
            val window = TradeWindow(contract)
            val batch = window.accept(listOf(
                trade(width, 12), trade(width + 1, 18), trade(2 * width, 19),
                trade(width, 20, Side.SELL), trade(width, 17, price = 125),
                trade(width, 40, null),
            ), TapeStatus.LIVE)!!
            val engine = OrderFlowEngine(OrderFlowSettings(ticksPerLevel = 4, bubbles = BubbleSettings(30, mode)))
            val frame = engine.apply(batch)
            val merged = frame.bubbles.single { it.side == Side.BUY }
            assertEquals(30L, merged.size)
            assertEquals(2, merged.count)
            assertEquals(18L, merged.largestPrint)
            assertEquals(width, merged.firstMs)
            assertEquals(width + 1, merged.lastMs)
            assertEquals(40L, frame.bubbles.single { it.side == null }.size)
            assertEquals(2, frame.bubbles.size)
            assertEquals(46L, frame.analysis.delta)
            assertEquals(40L, frame.analysis.totalUnknown)
            assertEquals(1, frame.analysis.levels.size)
            assertEquals(40L, BubbleEngine().apply(batch).single().size)
        }
    }

    @Test fun evictionRevisesPartCountMaximumAndThresholdAndDoesNotMutateOldFrames() {
        val window = TradeWindow(contract, 3)
        val engine = OrderFlowEngine(OrderFlowSettings(bubbles = BubbleSettings(30, BubbleWindow.MS_500)))
        val initial = engine.apply(window.accept(listOf(trade(500, 28), trade(501, 20), trade(502, 15)), TapeStatus.LIVE)!!)
        val smaller = engine.apply(window.accept(listOf(trade(1000, 10)), TapeStatus.LIVE)!!)
        assertEquals(35L, smaller.bubbles.single().size)
        assertEquals(20L, smaller.bubbles.single().largestPrint)
        val below = engine.apply(window.accept(listOf(trade(1001, 5)), TapeStatus.LIVE)!!)
        assertTrue(below.bubbles.isEmpty())
        assertEquals(63L, initial.bubbles.single().size)
        assertEquals(63L, initial.analysis.bars.single().totalVolume)
        assertEquals(30L, below.analysis.totalVolume)
        assertTrue(below.truncated)
        assertTrue(engine.apply(TradeBatch(null, TapeStatus.DISCONNECTED)).analysis.bars.isEmpty())
    }

    @Test fun latePagesAndEvictionsAgreeWithAnIndependentVolumeAndCvdReference() {
        val window = TradeWindow(contract, 180)
        val engine = OrderFlowEngine(OrderFlowSettings(Timeframe.M1, 2))
        val random = Random(57)
        val reference = mutableListOf<MarketTrade>()
        repeat(100) { page ->
            val trades = List(13) { i ->
                val id = (page * 13 + i).toLong()
                trade(1_000_000 + (id + random.nextInt(-15, 16)) * 60_000, random.nextLong(1, 90),
                    listOf(Side.BUY, Side.SELL, null).random(random), 100 + random.nextLong(20) * 25, id)
            }
            reference.addAll(trades)
            reference.sortWith(compareBy({ it.timeMs }, { it.tradeId }))
            while (reference.size > 180) reference.removeAt(0)
            val actual = engine.apply(window.accept(trades, TapeStatus.LIVE)!!).analysis
            assertEquals(reference, window.snapshot().added.map { it.trade })
            // The legacy snapshot helper limits its display to the latest 120 bars.
            val legacy = analyzeOrderFlow(reference, Timeframe.M1, 2, 25)
            assertEquals(legacy, actual.copy(bars = actual.bars.takeLast(120)))
            assertEquals(reference.sumOf { it.size }, actual.totalVolume)
            assertEquals(reference.groupBy { it.price / 50 * 50 }.mapValues { it.value.sumOf { row -> row.size } },
                actual.levels.associate { it.price to it.totalVolume })
            var cvd = 0L
            val expected = reference.groupBy { it.timeMs / 60_000 * 60_000 }.map { (time, entries) ->
                cvd += entries.sumOf { when (it.aggressor) { Side.BUY -> it.size; Side.SELL -> -it.size; null -> 0L } }
                time to cvd
            }
            assertEquals(expected, actual.bars.map { it.timeMs to it.cumulativeDelta })
        }
    }

    @Test fun fullDayRetainsOpeningPriceLevelsPastTheLegacyBarLimit() {
        val window = TradeWindow(contract, capacity = null)
        val engine = OrderFlowEngine()
        val rows = (0 until 985).map { trade(1 + 60_000L * it, 2) }
        val result = engine.apply(window.accept(rows.asReversed(), TapeStatus.LIVE)!!).analysis
        assertEquals(985, result.bars.size)
        assertEquals(0L, result.bars.first().timeMs)
        assertEquals(2L, result.bars.first().levels.single().buyVolume)
        assertEquals(1970L, result.bars.last().cumulativeDelta)
    }

    @Test fun invalidDataSignalsAGapWithoutPoisoningTheLastTwentyThousandPrints() {
        val window = TradeWindow(contract)
        val engine = OrderFlowEngine()
        val batch = window.accept(List(20_001) { trade(it + 1L, 2, id = it.toLong()) } +
            listOf(trade(30_000, 0), trade(30_001, Long.MAX_VALUE), trade(30_002, 50, price = 101)), TapeStatus.LIVE)!!
        val result = engine.apply(batch)
        assertTrue(result.gap)
        assertTrue(result.truncated)
        assertEquals(40_000L, result.analysis.totalBuy)
        assertEquals(2L, batch.added.first().trade.timeMs)
        assertTrue(result.bubbles.isEmpty())
    }
}
