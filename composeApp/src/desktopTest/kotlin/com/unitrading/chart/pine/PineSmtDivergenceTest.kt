package com.unitrading.chart.pine

import com.unitrading.app.PineIndicatorPack
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class PineSmtDivergenceTest {
    private val hour = Timeframe.H1
    private val mes = Instrument("@MES", "Micro E-mini S&P 500", "Futures", 2, tickSize = 25,
        tickValueMicrosPerLot = 1_250_000, isContinuous = true)
    private val mnq = Instrument("@MNQ", "Micro E-mini Nasdaq-100", "Futures", 2, tickSize = 25,
        tickValueMicrosPerLot = 500_000, isContinuous = true)
    private val peerFeed = mnq.symbol to hour
    private val sessionOpen = Instant.parse("2026-12-07T23:00:00Z").toEpochMilliseconds()

    private fun bars(base: Int, highs: List<Int>, lows: List<Int>) = highs.zip(lows).mapIndexed { index, (high, low) ->
        val highUnits = (base + high) * 100L
        val lowUnits = (base + low) * 100L
        val middle = (highUnits + lowUnits) / 2
        Candle(sessionOpen + index * hour.millis, middle, highUnits, lowUnits, middle, 100)
    }

    private fun security(peer: List<Candle>, clock: Long? = null, replay: Boolean = false) =
        PineSecurityContext(emptyMap(), electronic = true, replay = replay, asOf = clock,
            instruments = listOf(mes, mnq), crossFeeds = mapOf(peerFeed to peer))

    private suspend fun script(): PineScript {
        val pack = PineIndicatorPack()
        return compilePine(pack.source(pack.entries().single { it.id == "smt-divergence" }))
    }

    private fun PineResult.lines() = drawings.filterIsInstance<PineDrawing.Line>()
    private fun PineResult.labels() = drawings.filterIsInstance<PineDrawing.Label>()
    private fun PineDrawing.Line.anchors() = listOf(x1, y1, x2, y2)

    @Test fun mesHourlySwingsDetectEitherMarketLeadingAndUseMesWicks() = runTest {
        val code = script()
        val chart = bars(7200, listOf(22, 24, 30, 26, 22, 24, 28, 26, 24, 26, 31, 28, 26),
            listOf(10, 8, 12, 6, 10, 12, 9, 4, 8, 10, 12, 8, 6))
        val peer = bars(28000, listOf(22, 32, 29, 26, 24, 26, 29, 34, 29, 28, 31, 27, 25),
            listOf(12, 8, 13, 7, 11, 12, 11, 8, 9, 12, 13, 11, 10))
        val context = security(peer)
        val result = runPine(code, chart, mes, hour, security = context)

        assertEquals(setOf(peerFeed), context.crossRequested)
        assertTrue(result.overlay)
        assertEquals(listOf(
            listOf(2.0, 7230.0, 6.0, 7228.0),
            listOf(3.0, 7206.0, 7.0, 7204.0),
            listOf(6.0, 7228.0, 10.0, 7231.0),
        ), result.lines().map { it.anchors() })
        assertEquals(List(3) { "SMT - MNQ1!" }, result.labels().map { it.text })
        assertEquals(listOf(PineShape.LABEL_DOWN, PineShape.LABEL_UP, PineShape.LABEL_DOWN), result.labels().map { it.shape })

        val unanimous = chart.map { candle ->
            val offset = 2_080_000L
            candle.copy(open = candle.open + offset, high = candle.high + offset, low = candle.low + offset,
                close = candle.close + offset)
        }
        assertTrue(runPine(code, chart, mes, hour, security = security(unanimous)).drawings.isEmpty())
        assertTrue(runPine(code, chart.take(9), mes, hour, security = security(peer.filterIndexed { index, _ -> index != 5 }))
            .drawings.isEmpty())
    }

    @Test fun aSwingCanConnectToAnOlderExtremeAcrossIntermediateSwings() = runTest {
        val chart = bars(7200, List(17) { 30 }, listOf(18, 14, 5, 16, 18, 15, 11, 15, 18, 16, 12, 15, 18, 14, 4, 15, 18))
        val peer = bars(28000, List(17) { 35 }, listOf(18, 14, 6, 15, 18, 15, 12, 14, 18, 16, 13, 16, 18, 15, 10, 15, 18))
        val result = runPine(script(), chart, mes, hour, security = security(peer))
        assertEquals(listOf(2.0, 7205.0, 14.0, 7204.0), result.lines().single().anchors())
    }

    @Test fun pairedFvgProducesOneSignalOnItsFirstUnmatchedRetest() = runTest {
        val code = script()
        val chart = bars(7200, listOf(20, 24, 28, 26, 27, 25), listOf(10, 14, 22, 21, 19, 18))
        val peer = bars(28000, listOf(30, 35, 38, 39, 35, 33), listOf(20, 23, 32, 33, 30, 29))
        val bull = runPine(code, chart, mes, hour, security = security(peer))
        assertEquals(listOf(2.0, 7222.0, 3.0, 7221.0), bull.lines().single().anchors())
        assertEquals("SMT(F) - MNQ1!", bull.labels().single().text)
        assertEquals(PineShape.LABEL_UP, bull.labels().single().shape)

        fun invert(bars: List<Candle>, pivot: Long) = bars.map { candle ->
            candle.copy(open = pivot - candle.open, high = pivot - candle.low, low = pivot - candle.high, close = pivot - candle.close)
        }
        val bear = runPine(code, invert(chart, 1_440_000L), mes, hour, security = security(invert(peer, 5_600_000L)))
        assertEquals(listOf(2.0, 7178.0, 3.0, 7179.0), bear.lines().single().anchors())
        assertEquals(PineShape.LABEL_DOWN, bear.labels().single().shape)

        val together = peer.toMutableList()
        together[3] = peer[3].copy(low = peer[2].low)
        assertTrue(runPine(code, chart, mes, hour, security = security(together)).drawings.isEmpty())
        assertTrue(runPine(code, chart, mes, hour, security = security(peer.filterIndexed { index, _ -> index != 3 }))
            .drawings.isEmpty())
    }

    @Test fun realtimeAndReplayWaitForTheMatchingHourToClose() = runTest {
        val code = script()
        val chart = bars(7200, listOf(20, 24, 28, 26, 27), listOf(10, 14, 22, 21, 19))
        val peer = bars(28000, listOf(30, 35, 38, 39, 35), listOf(20, 23, 32, 33, 30))
        val openChart = chart.take(4)
        val openPeer = peer.take(4)
        val during = chart[3].timeMs + hour.millis / 2
        val closed = chart[4].timeMs
        val live = PineRealtimeSession(code, mes, hour, 0, 0, emptyMap())
        assertTrue(assertNotNull(live.update(openChart, true, false, security(openPeer, during))).drawings.isEmpty())
        assertTrue(assertNotNull(live.update(openChart, true, true, security(peer.take(3), closed))).drawings.isEmpty())
        val liveClosed = assertNotNull(live.update(openChart, true, true, security(openPeer, closed)))
        assertEquals(1, liveClosed.lines().size)
        val next = assertNotNull(live.update(chart, true, false, security(peer, closed + 1)))
        assertEquals(liveClosed.drawings, next.drawings)

        assertTrue(runPine(code, openChart, mes, hour, security = security(peer, during, replay = true)).drawings.isEmpty())
        val replayClosed = runPine(code, openChart, mes, hour, security = security(peer, closed, replay = true))
        assertEquals(liveClosed.drawings, replayClosed.drawings)
    }
}
