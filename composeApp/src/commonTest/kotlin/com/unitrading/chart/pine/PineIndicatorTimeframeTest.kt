package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class PineIndicatorTimeframeTest {
    private val instrument = Instrument("TEST", "Test", "Futures", 2, tickValueMicrosPerLot = 1)
    private val minutes = List(15) { i ->
        val value = (i + 1) * 100L
        Candle(i * Timeframe.M1.millis, value, value, value, value, 1)
    }
    private val five = minutes.chunked(5).map {
        Candle(it.first().timeMs, it.first().open, it.last().high, it.first().low, it.last().close, 5)
    }
    private val data = PineSecurityContext(mapOf(Timeframe.M5 to five, Timeframe.M1 to minutes))

    private fun script(gaps: Boolean, period: String = "5", body: String) =
        compilePine("//@version=6\nindicator(\"MTF\", timeframe=\"$period\", timeframe_gaps=$gaps)\n${body.trimIndent()}")

    @Test fun phoneLimitsDeclaredAndRequestedTimeframesToTheLatestTargetBars() {
        val fiveMinutes = List(2_100) { i -> Candle(i * 300_000L, 100, 100, 100, 100, 1) }
        val recent = List(15) { i -> Candle((10_485 + i) * 60_000L, 100, 100, 100, 100, 1) }
        val cap = com.unitrading.chart.PHONE_PINE_BARS
        val requested = compilePine("//@version=6\nindicator(\"MTF\")\nplot(request.security(syminfo.tickerid, \"5\", bar_index))")
        for (compiled in listOf(script(false, body = "plot(bar_index)"), requested)) {
            val session = PineRealtimeSession(compiled, instrument, Timeframe.M1, 0, 0, emptyMap(), chartBarCap = cap)
            val context = PineSecurityContext(mapOf(Timeframe.M5 to fiveMinutes), chartBarCap = cap)
            val result = assertNotNull(session.update(recent, false, true, context))
            assertEquals(1_999.0, result.plots.single().values.last())
        }
    }

    @Test fun higherDeclarationExecutesHistoryAndVisualSeriesOnTheTargetBars() {
        val body = """
            plot(close, offset=1)
            plot(ta.sma(close, 2))
            plot(timeframe.multiplier)
            bgcolor(color.blue)
            plotshape(close > 0)
        """
        val gaps = runPine(script(true, body = body), minutes, instrument, Timeframe.M1, security = data)
        assertEquals(listOf(4, 9, 14), gaps.backgrounds.indices.filter { gaps.backgrounds[it] != null })
        assertEquals(listOf(4, 9, 14), gaps.marks.map { it.index })
        assertEquals(listOf(5.0, 10.0), gaps.plots[0].values.filter { it.isFinite() })
        assertEquals(listOf(7.5, 12.5), gaps.plots[1].values.filter { it.isFinite() })
        assertEquals(listOf(5.0, 5.0, 5.0), gaps.plots[2].values.filter { it.isFinite() })
        val joined = runPine(script(false, body = body), minutes, instrument, Timeframe.M1, security = data)
        assertContentEquals(DoubleArray(15) { when (it) { in 0..8 -> Double.NaN; in 9..13 -> 7.5; else -> 12.5 } },
            joined.plots[1].values)
    }

    @Test fun liveAndReplayUseOnlyTheAvailableStateOfTheHigherBar() {
        fun context(now: Long, replay: Boolean, partial: Boolean) = PineSecurityContext(
            mapOf(Timeframe.M5 to if (partial) five.take(1) + five[1].copy(high = 650, close = 650) else five),
            replay = replay, asOf = now, replayPartialFrames = if (partial) setOf(Timeframe.M5) else emptySet())
        val body = "plot(barstate.isconfirmed ? close : -close)"
        val session = PineRealtimeSession(script(false, body = body), instrument, Timeframe.M1, 0, 0, emptyMap())
        val chart = minutes.take(6)
        assertEquals(-6.5, assertNotNull(session.update(chart, true, false, context(330_000, false, true))).plots.single().values.last())
        val unsafe = runPine(script(false, body = body), chart, instrument, Timeframe.M1, security = context(360_000, true, false))
        assertEquals(5.0, unsafe.plots.single().values.last())
        val safe = runPine(script(false, body = body), chart, instrument, Timeframe.M1, security = context(360_000, true, true))
        assertEquals(-6.5, safe.plots.single().values.last())
        val gaps = runPine(script(true, body = body), chart, instrument, Timeframe.M1, security = context(360_000, true, true))
        assertTrue(gaps.plots.single().values.last().isNaN())
        val closed = runPine(script(true, body = body), minutes.take(10), instrument, Timeframe.M1, security = context(600_000, true, false))
        assertEquals(10.0, closed.plots.single().values.last())
    }

    @Test fun lowerDeclarationSelectsTheLastIntrabarAndMissingFeedsAreRequested() {
        val lower = runPine(script(true, "1", "plot(close[1])"), five, instrument, Timeframe.M5, security = data)
        assertEquals(listOf(4.0, 9.0, 14.0), lower.plots.single().values.toList())
        val noData = PineSecurityContext(emptyMap())
        assertFailsWith<PineSecurityPending> {
            runPine(script(false, body = "plot(close)"), minutes, instrument, Timeframe.M1, security = noData)
        }
        assertEquals(setOf(Timeframe.M5), noData.requested)
    }

    @Test fun calculatedBarsCountsTheDeclaredTimeframeAndLeavesEarlierChartBarsEmpty() {
        val code = compilePine("""
            //@version=6
            indicator("Limited target history", timeframe="5", calc_bars_count=2)
            plot(bar_index)
            plot(close[1])
        """.trimIndent())
        val result = runPine(code, minutes, instrument, Timeframe.M1, security = data)
        assertEquals(listOf(9, 14), result.plots[0].values.indices.filter { result.plots[0].values[it].isFinite() })
        assertEquals(listOf(0.0, 1.0), result.plots[0].values.filter { it.isFinite() })
        assertEquals(listOf(10.0), result.plots[1].values.filter { it.isFinite() })
    }

    @Test fun sessionTimesFollowTheCmeDailyBoundaryAcrossDaylightSaving() {
        fun time(text: String) = Instant.parse(text).toEpochMilliseconds()
        val cme = instrument.copy(symbol = "@MES")
        val before = time("2026-03-06T20:59:00Z")
        val after = time("2026-03-08T22:00:00Z")
        val source = listOf(before, after, after + 60_000).map { Candle(it, 100, 100, 100, 100) }
        val code = compilePine("""
            //@version=6
            indicator("Session clock")
            plot(time("D"))
            plot(time_close("D"))
            plot(ta.change(time("D")) != 0 ? 1 : 0)
        """.trimIndent())
        val result = runPine(code, source, cme, Timeframe.M1)
        assertEquals(listOf(time("2026-03-05T23:00:00Z").toDouble(), after.toDouble(), after.toDouble()),
            result.plots[0].values.toList())
        assertEquals(listOf(time("2026-03-06T22:00:00Z").toDouble(), time("2026-03-09T21:00:00Z").toDouble(),
            time("2026-03-09T21:00:00Z").toDouble()), result.plots[1].values.toList())
        assertEquals(1.0, result.plots[2].values[1])
        assertEquals(0.0, result.plots[2].values[2])
    }
}
