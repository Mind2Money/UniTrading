package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PineOfficialAdditionsTest {
    private val instrument = Instrument("TEST", "Test", "Test", 0, tickValueMicrosPerLot = 1)
    private val minutes = List(6) { i -> Candle(i * 60_000L, i + 1L, i + 1L, i + 1L, i + 1L, 1) }

    private fun run(body: String, bars: List<Candle> = minutes) = runPine(
        compilePine("//@version=6\nindicator(\"Official library APIs\")\n${body.trimIndent()}"),
        bars, instrument, Timeframe.M1,
    ).plots.map { it.values.toList() }

    @Test fun relativeValueUsesOnlyPriorPeriodsAndResetsTheCumulativeSeries() {
        for (version in 3..4) {
            val plots = run("""
                import TradingView/RelativeValue/$version as rv
                reset = bar_index % 2 == 0
                plot(rv.calcCumulativeSeries(close, reset))
                plot(rv.averageAtTime(close, 2, anchor = reset, isCumulative = false))
                plot(rv.averageAtTime(close, 2, reset))
                plot(rv.averageAtTime(close, 1, "2", false))
            """)
            assertEquals(listOf(1.0, 3.0, 3.0, 7.0, 5.0, 11.0), plots[0])
            assertTrue(plots[1].take(2).all { it.isNaN() })
            assertEquals(listOf(1.0, 2.0, 2.0, 3.0), plots[1].drop(2))
            assertEquals(listOf(1.0, 3.0, 2.0, 5.0), plots[2].drop(2))
            assertEquals(listOf(1.0, 2.0, 3.0, 4.0), plots[3].drop(2))
        }
    }

    @Test fun riskRatiosUseThePeriodicTargetAndRespectForceCalc() {
        for (version in 2..3) {
            val plots = run("""
                import TradingView/RiskMetrics/$version as risk
                samples = array.from(-2.0, 4.0)
                plot(risk.sharpeRatio(samples, 0.0))
                plot(samples.sortinoRatio(0.0, forceCalc = true))
                plot(risk.sharpeRatio(samples, 6.0, true, periodsPerYear = 4))
            """)
            assertTrue(plots[0].first().isNaN())
            assertEquals(1.0 / 3, plots[0].last(), 1e-9)
            assertEquals(1.0 / sqrt(2.0), plots[1].first(), 1e-9)
            assertEquals(-0.5 / 3, plots[2].first(), 1e-9)
        }
    }

    @Test fun compoundedReturnsKeepTheRequestedNumberOfMonths() {
        val bars = listOf(1L, 2L, 32L, 60L).map { day -> Candle(day * 86_400_000L, 1, 1, 1, 1, 1) }
        val plots = run("""
            import TradingView/RiskMetrics/3 as risk
            gains = risk.getPeriodicReturns(10.0, 1)
            excess = risk.getPeriodicReturns(10.0, 5.0, 2)
            plot(gains.size())
            plot(gains.size() > 0 ? gains.last() : na)
            plot(excess.size() > 0 ? excess.last() : na)
        """, bars)
        assertEquals(listOf(0.0, 0.0, 1.0, 1.0), plots[0])
        assertEquals(33.1, plots[1][2], 1e-9)
        assertEquals(10.0, plots[1].last(), 1e-9)
        assertEquals(17.3375, plots[2][2], 1e-9)
        assertEquals(5.0, plots[2].last(), 1e-9)
    }

    @Test fun valueAtTimeResolvesAnEarlierBarAndSupportsSharedCollections() {
        for (version in 1..2) {
            val plots = run("""
                import TradingView/ValueAtTime/$version as vat
                vat.Data samples = vat.collectData(close)
                [v, t] = samples.valueAtTime(125000)
                [prior, stamp, current] = vat.valueAtTimeOffset(close, 90000)
                [values, times, src, desc] = vat.getDataAtTimes(array.from(0, 180000), close)
                plot(v)
                plot(t)
                plot(prior)
                plot(stamp)
                plot(current)
                plot(values.last())
                plot(times.first())
            """)
            assertEquals(listOf(3.0, 120000.0, 4.0, 180000.0, 6.0, 4.0, 0.0), plots.map { it.last() })
        }
    }

    @Test fun valueAtTimeHasVersionSpecificOffsetArguments() {
        val plots = run("""
            import TradingView/ValueAtTime/1 as v1
            import TradingView/ValueAtTime/2 as v2
            [a, at, ac] = v1.valueAtTimeOffset(close, 300000, 120000)
            [b, bt, bc] = v2.valueAtTimeOffset(close, 60000, referenceTime = 120000)
            [values, times, current, desc] = v2.getDataAtTimeOffsets(array.from(0, 60000), close, 180000)
            plot(a)
            plot(b)
            plot(values.first())
            plot(times.last())
            plot(v2.getArrayFromString("a, b, ,d").size())
        """)
        assertEquals(listOf(5.0, 2.0, 4.0, 120000.0, 3.0), plots.map { it.last() })
    }

    @Test fun colorConversionsPreserveChannelsAndUseLinearLightForContrast() {
        val plots = run("""
            import TradingView/Color/2 as c
            src = color.rgb(255, 128, 0, 20)
            [lr, lg, lb, t] = c.getLRGB(src)
            [r, g, b, a] = c.getRGB(c.lrgbToColor(lr, lg, lb, t))
            [red, green, blue, alpha] = c.getLRGB(255, 0, 0)
            [sr, sg, sb, st] = c.lrgbToRGB(red, green, blue)
            plot(r)
            plot(g)
            plot(b)
            plot(a)
            plot(lg)
            plot(c.contrastRatio(#000000, #FFFFFF))
            plot(c.isLightTheme(src) ? sr : sg)
            plot(color.g(c.grayscale(#FF0000)))
        """)
        assertEquals(listOf(255.0, 128.0, 0.0, 20.0), plots.take(4).map { it.last() })
        assertEquals(0.2158605, plots[4].last(), 1e-7)
        assertEquals(21.0, plots[5].last(), 1e-9)
        assertEquals(255.0, plots[6].last())
        assertEquals(127.0, plots[7].last())
    }
}
