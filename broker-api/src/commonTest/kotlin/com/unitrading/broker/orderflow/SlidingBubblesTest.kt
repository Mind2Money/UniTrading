package com.unitrading.broker.orderflow

import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import kotlin.random.Random
import kotlin.test.*

class SlidingBubblesTest {
    private val contract = TradeContract(MarketSession(MarketProvider.TRADOVATE),
        Instrument("MESZ6", "MES", "Future", 2, 25, 1_250_000), CmeElectronicSession(0, 86_400_000))
    private val sliding = BubbleSettings(30, BubbleWindow.MS_500, sliding = true)
    private fun print(id: Long, time: Long, size: Long, side: Side? = Side.BUY, price: Long = 100) =
        TapePrint(id, MarketTrade(time, price, size, side))
    private fun packet(vararg rows: TapePrint) = TradeBatch(contract, TapeStatus.LIVE, false, added = rows.toList())

    @Test fun crossesClockBoundaryButRespectsDurationPriceAndSide() {
        val batch = packet(print(1, 1499, 12), print(2, 1500, 18), print(3, 1510, 17, Side.SELL),
            print(4, 1511, 17, null), print(5, 1512, 17, price = 125), print(6, 1999, 11))
        assertTrue(BubbleEngine(sliding.copy(sliding = false)).apply(batch).isEmpty())
        assertTrue(BubbleEngine(sliding.copy(window = BubbleWindow.SINGLE)).apply(batch).isEmpty())
        val group = BubbleEngine(sliding).apply(batch).single()
        assertEquals(1499L, group.startMs)
        assertEquals(30L, group.size)
        assertEquals(18L, group.largestPrint)
        assertEquals(listOf(1L, 2L), group.parts.map { it.sequence })
    }

    @Test fun dropsWeakPrefixWithoutSplittingTheFollowingBurstOrReusingPrints() {
        val engine = BubbleEngine(sliding)
        val a = engine.apply(packet(print(1, 100, 2), print(2, 590, 15), print(3, 600, 15)))
        val b = engine.apply(packet(print(4, 1089, 6), print(5, 1090, 30), print(6, 1500, 4)))
        assertEquals(30L, a.single().size)
        assertEquals(listOf(36L, 34L), b.map { it.size })
        assertEquals(listOf(2L, 3L, 4L, 5L, 6L), b.flatMap { it.parts }.map { it.sequence })
    }

    @Test fun replayRemovalAndContractSwitch() {
        val engine = BubbleEngine(sliding)
        val late = print(3, 500, 20)
        val b = print(2, 510, 10)
        engine.apply(packet(b, print(1, 1001, 30)))
        val result = engine.apply(packet(late))
        assertEquals(listOf(30L, 30L), result.map { it.size })
        assertEquals(listOf(3L, 2L), result.first().parts.map { it.sequence })
        assertEquals(40L, engine.apply(packet().copy(removed = listOf(late))).single().size)
        assertTrue(engine.apply(packet().copy(contract = contract.copy(tradingDay = CmeElectronicSession(90_000_000, 160_000_000)))).isEmpty())
        engine.apply(packet(print(4, 400, 60)))
        assertTrue(engine.apply(TradeBatch(null, TapeStatus.DISCONNECTED)).isEmpty())
    }

    @Test fun arbitraryPageOrderAgreesWithIndependentGreedyReference() {
        val rnd = Random(57)
        val rows = List(1500) { i -> print(i.toLong(), rnd.nextLong(100, 180000), rnd.nextLong(1, 26)) }
        for (mode in BubbleWindow.entries.drop(1)) {
            val engine = BubbleEngine(sliding.copy(window = mode))
            val received = mutableListOf<TapePrint>()
            for (page in rows.chunked(125)) {
                received.addAll(page)
                val ordered = received.sortedWith(compareBy({ it.trade.timeMs }, { it.sequence }))
                val expected = mutableListOf<List<Long>>()
                var i = 0
                while (i < ordered.size) {
                    var end = i + 1
                    while (end < ordered.size && ordered[end].trade.timeMs - ordered[i].trade.timeMs < mode.millis) end++
                    val part = ordered.subList(i, end)
                    if (part.sumOf { it.trade.size } >= 30) {
                        expected.add(part.map { it.sequence })
                        i = end
                    } else i++
                }
                val actual = engine.apply(packet(*page.toTypedArray()))
                assertEquals(expected, actual.map { it.parts.map { p -> p.sequence } })
            }
        }
    }
}
