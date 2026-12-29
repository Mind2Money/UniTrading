package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PineTaLibraryExpansionTest {
    private val market = Instrument("TEST", "Test", "Futures", 2, tickValueMicrosPerLot = 1)
    private val bars = List(12) { i ->
        val price = 1_000L + i * 200L
        Candle(i * Timeframe.M1.millis, price, price + 100, price - 100, price, 10)
    }

    private fun compile(version: Int, body: String) = compilePine(
        "//@version=6\nindicator(\"TA releases\")\nimport TradingView/ta/$version as tv\n${body.trimIndent()}"
    )

    private fun run(version: Int, body: String, data: List<Candle> = bars) =
        runPine(compile(version, body), data, market, Timeframe.M1).plots

    @Test fun releasesKeepTheirOwnExportsAndSmoothingRules() {
        for (version in 7..12) {
            val plots = run(version, """
                [u, d] = tv.aroon(3)
                [top, bottom, middle] = tv.donchian(length = 3)
                plot(d)
                plot(top)
                plot(bottom)
                plot(middle)
            """)
            assertEquals(if (version < 11) 100.0 / 3 else 0.0, plots[0].values[3], 1e-8)
            assertEquals(17.0, plots[1].values[3])
            assertEquals(11.0, plots[2].values[3])
            assertEquals(14.0, plots[3].values[3])
        }
        assertFailsWith<PineException> { compile(7, "[u, d, net] = tv.requestUpAndDownVolume(\"1\")\nplot(net)") }
        assertFailsWith<PineException> { compile(10, "plot(tv.kama(close, 3, 2, 5))") }
        assertFailsWith<PineException> { compile(11, "[a, b, c] = tv.ppo2(close, 2, 3, 4)\nplot(a)") }
        assertFailsWith<PineException> { compile(12, "[a, b, c] = tv.ppo(close, 1, bar_index + 1, 2)\nplot(a)") }
        assertEquals(12.0, run(10, "plot(tv.ema2(close, 0))").single().values[1])
        assertFailsWith<PineException> { run(11, "plot(tv.ema2(close, 0))") }
    }

    @Test fun twoReleasesCanShareAScriptWithNativeTaCallsAndSeparateVolumeDependencies() {
        val plots = run(7, """
            import TradingView/ta/12 as ta
            [_, oldDown] = tv.aroon(3)
            [_, newDown] = ta.aroon(3)
            [_, _, ratio] = tv.relativeVolume(2, anchorTimeframe = "3")
            [_, _, ratio2] = ta.relativeVolume(2, anchorTimeframe = "3")
            plot(oldDown - newDown)
            plot(ta.sma(close, 2))
            plot(ratio)
            plot(ratio2)
        """)
        assertEquals(100.0 / 3, plots[0].values[4], 1e-8)
        assertEquals(17.0, plots[1].values[4])
        assertEquals(1.0, plots[2].values[4])
        assertEquals(1.0, plots[3].values[4])
    }

    @Test fun dynamicLengthsAndResetsHaveIndependentHistory() {
        val plots = run(11, """
            length = bar_index == 0 ? 1 : 2
            [upper, lower] = tv.chandelier2(length, length, 1)
            plot(upper)
            plot(lower)
            plot(tv.rma2(close, length))
            plot(tv.ema2(close, length + 1))
            plot(tv.highestSince(bar_index == 3, -close))
            plot(tv.lowestSince(bar_index == 3))
            plot(tv.trima(close, 3))
        """)
        assertEquals(12.25, plots[0].values[2])
        assertEquals(13.75, plots[1].values[2])
        assertEquals(12.5, plots[2].values[2])
        assertEquals(12.5, plots[3].values[2])
        assertEquals(listOf(-10.0, -10.0, -10.0, -16.0, -16.0), plots[4].values.take(5))
        assertEquals(listOf(9.0, 9.0, 9.0, 15.0, 15.0), plots[5].values.take(5))
        assertEquals(12.0, plots[6].values[2])
    }

    @Test fun versionTwelveReturnsMacdAndPpoInLineSignalHistogramOrder() {
        val flatStart = bars.mapIndexed { i, bar -> bar.copy(close = bars[(i - 4).coerceAtLeast(0)].close) }
        val plots = run(12, """
            dynamic = bar_index == 0 ? 1 : 3
            [m, ms, mh] = tv.macd2(close, 1, dynamic, dynamic)
            [p, ps, ph] = tv.ppo(close, 1, 3, 3)
            [p2, ps2, ph2] = tv.ppo2(close, fastLen = 1, slowLen = dynamic, sigLen = dynamic)
            plot(m)
            plot(ms)
            plot(mh)
            plot(p)
            plot(ps)
            plot(ph)
            plot(p2)
            plot(ps2)
            plot(ph2)
        """, flatStart)
        assertEquals(1.0, plots[0].values[5])
        assertEquals(0.5, plots[1].values[5])
        assertEquals(0.5, plots[2].values[5])
        for (offset in listOf(3, 6)) {
            assertEquals(100.0 / 11, plots[offset].values[5], 1e-9)
            assertEquals(50.0 / 11, plots[offset + 1].values[5], 1e-9)
            assertEquals(50.0 / 11, plots[offset + 2].values[5], 1e-9)
        }
    }

    @Test fun volumeDeltaUsesIntrabarExtremesAndThePreviousCumulativeClose() {
        val minutes = listOf(10L, 20L, -30L, -40L, 50L, -5L, 10L, 15L, 20L, -25L).mapIndexed { i, signed ->
            Candle(i * Timeframe.M1.millis, 1000, 1100, 900, if (signed > 0) 1100 else 900, kotlin.math.abs(signed))
        }
        val chart = minutes.chunked(5).map {
            Candle(it.first().timeMs, 1000, 1100, 900, it.last().close, it.sumOf { minute -> minute.volume ?: 0L })
        }
        for (version in 8..12) {
            val script = compile(version, """
                [up, down, total] = tv.requestUpAndDownVolume("1")
                [o, h, l, c] = tv.requestVolumeDelta("1", cumulativePeriod = "1D")
                [_, _, _, reset] = tv.requestVolumeDelta("1")
                plot(up)
                plot(down)
                plot(total)
                plot(o)
                plot(h)
                plot(l)
                plot(c)
                plot(reset)
            """)
            val plots = runPine(script, chart, market, Timeframe.M5,
                security = PineSecurityContext(mapOf(Timeframe.M1 to minutes))).plots
            assertEquals(listOf(80.0, -70.0, 10.0, 0.0, 30.0, -40.0, 10.0, 10.0), plots.map { it.values[0] }, "ta/$version")
            assertEquals(listOf(45.0, -30.0, 15.0, 10.0, 50.0, 5.0, 25.0, 15.0), plots.map { it.values[1] }, "ta/$version")
        }
    }

    @Test fun movingAveragesAndGrowthHaveKnownValues() {
        val plots = run(7, """
            plot(tv.dema2(close, 3))
            plot(tv.tema2(close, 3))
            plot(tv.t3Alt(close, 3, vf = 0))
            plot(tv.dema(close, 1))
            plot(tv.tema(close, 1))
            plot(tv.t3(close, 1))
            plot(tv.cagr(0, 10, 31536000000, 12))
            plot(tv.cagr(0, 10, 86399999, 12))
        """)
        assertEquals(11.5, plots[0].values[1])
        assertEquals(11.75, plots[1].values[1])
        assertEquals(10.25, plots[2].values[1])
        for (index in 3..5) assertEquals(12.0, plots[index].values[1])
        assertEquals(20.0, plots[6].values[1], 1e-10)
        assertTrue(plots[7].values.all { it.isNaN() })
    }

    @Test fun trendAndOscillatorTuplesRunOnAnAscendingSeries() {
        val plots = run(12, """
            [plus, minus] = tv.vi(2)
            [rwHigh, rwLow] = tv.rwi(2)
            [klinger, trigger] = tv.kvo(2, 3, 2)
            [base, direction] = tv.supertrend(1, 2)
            [dyn, dynDirection] = tv.supertrend2(1, 2, wicks = true)
            [stop, up] = tv.vStop(close, 2)
            [stop2, up2] = tv.vStop2(close, 2)
            [buy, sell] = tv.williamsFractal(2)
            [rate, signal, hist] = tv.trix(close, 2, 2)
            plot(plus)
            plot(minus)
            plot(tv.dm(2))
            plot(tv.vhf(close, 2))
            plot(tv.ift(0.0))
            plot(up and up2 and not buy and not sell ? 1 : 0)
            plot(direction)
            plot(dynDirection)
            plot(rate - signal - hist)
            plot(tv.eom(2))
            plot(tv.ht(close))
            plot(tv.ft(close, 3))
            plot(tv.frama(close, 4))
            plot(tv.pzo(3))
            plot(tv.vzo(3))
            plot(tv.szo(close, 3))
            plot(tv.wpo(3))
            plot(tv.coppock(close, 3, 2, 2))
            plot(tv.stc(close, 2, 3, 2, 2, 2))
            plot(rwHigh + rwLow + klinger + trigger + base + dyn + stop + stop2)
        """)
        val last = plots.map { it.values.last() }
        assertEquals(4.0 / 3, last[0], 1e-8)
        assertEquals(0.0, last[1])
        assertEquals(1.0, last[2])
        assertEquals(0.5, last[3])
        assertEquals(0.0, last[4])
        assertEquals(1.0, last[5])
        assertEquals(-1.0, last[6])
        assertEquals(-1.0, last[7])
        assertEquals(0.0, last[8], 1e-8)
        assertEquals(4000.0, last[9])
        assertTrue(last.all { it.isFinite() }, last.toString())
    }
}
