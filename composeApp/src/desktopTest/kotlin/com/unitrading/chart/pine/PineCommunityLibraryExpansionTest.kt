package com.unitrading.chart.pine

import com.unitrading.app.PineLibraryPack
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.test.runTest
import kotlin.math.tanh
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PineCommunityLibraryExpansionTest {
    private val instrument = Instrument("TEST", "Test", "Stock", 2, tickValueMicrosPerLot = 1)
    private val bars = List(5) { i ->
        val price = 100L * (i + 1)
        Candle(i * 60_000L, price, price + 50, price - 50, price, 10L * (i + 1))
    }

    private suspend fun fromPack(body: String): PineScript {
        val source = "//@version=6\nindicator(\"Community libraries\")\n" + body.trimIndent()
        return compilePine(source, stagePineLibraries(source, emptyMap(), PineLibraryPack()::source))
    }

    @Test fun distinctConditionalAverageVersionsResolveTheirOwnNamedArguments() = runTest {
        val script = fromPack("""
            import PineCoders/ConditionalAverages/1 as v1
            import PineCoders/ConditionalAverages/2 as v2
            selected = bar_index != 1
            plot(v1.avgWhenLast(src = close, cond = selected, cnt = 2))
            plot(v2.avgWhenLast(source = close, condition = selected, count = 2))
            plot(v2.avgWhen(source = close, condition = selected))
            plot(v2.avgSince(close, bar_index == 3))
            plot(v2.avgWhenInLast(close, selected, 2))
            plot(v2.avgForTimeWhen(close, 120000))
            plot(v2.totalForTimeWhen(close, 120000, bar_index == 0 or bar_index == 4, 0))
        """)
        val plots = runPine(script, bars, instrument, Timeframe.M1).plots.map { it.values.toList() }
        assertEquals(listOf(1.0, 1.0, 2.0, 3.5, 4.5), plots[0])
        assertEquals(plots[0], plots[1])
        assertEquals(listOf(1.0, 1.0, 2.0, 8.0 / 3, 3.25), plots[2])
        assertEquals(listOf(1.0, 1.5, 2.0, 4.0, 4.5), plots[3])
        assertEquals(listOf(Double.NaN, 1.0, 3.0, 3.5, 4.5), plots[4])
        assertEquals(listOf(1.0, 1.5, 2.5, 3.5, 4.5), plots[5])
        assertEquals(listOf(1.0, 1.0, Double.NaN, Double.NaN, 5.0), plots[6])
        assertNull(PineLibraryPack().source("PineCoders/ConditionalAverages/3"))
    }

    @Test fun visibleRangeUsesInclusiveBoundsAndLastOccurrenceOfATiedHigh() = runTest {
        val script = fromPack("""
            import PineCoders/VisibleChart/5 as vc
            [o, h, l, c, v] = vc.ohlcv()
            plot(vc.barIsVisible() ? 1 : 0)
            plot(vc.bars())
            plot(o)
            plot(h)
            plot(l)
            plot(c)
            plot(v)
            plot(vc.highBarTime())
            plot(vc.lowBarTime())
        """)
        val data = bars.toMutableList().apply { this[2] = this[2].copy(high = 450) }
        val window = PineChartContext(leftTime = 60_000L, rightTime = 180_000L)
        val plots = runPine(script, data, instrument, Timeframe.M1, chartContext = window).plots
        assertEquals(listOf(0.0, 1.0, 1.0, 1.0, 0.0), plots[0].values.toList())
        assertEquals(listOf(0.0, 1.0, 2.0, 3.0, 3.0), plots[1].values.toList())
        assertTrue(plots.drop(2).all { it.values.first().isNaN() })
        assertEquals(listOf(2.0, 4.5, 1.5, 3.0, 50.0, 120_000.0, 60_000.0), plots.drop(2).map { it.values[2] })
        assertEquals(listOf(2.0, 4.5, 1.5, 4.0, 90.0, 180_000.0, 60_000.0), plots.drop(2).map { it.values.last() })
    }

    @Test fun unusedStopwatchDoesNotMakeDateFormattingDependOnWallTime() = runTest {
        val script = fromPack("""
            import PineCoders/Time/4 as clock
            plot(clock.formattedTime(time, "HHmm") == "0004" ? 1 : 0)
        """)
        assertFalse(script.usesWallClock)
        val values = runPine(script, bars, instrument, Timeframe.M1).plots.single().values
        assertEquals(listOf(0.0, 0.0, 0.0, 0.0, 1.0), values.toList())
    }

    @Test fun utcFormattingAndRealtimeStopwatchUseSeparateClocks() = runTest {
        val script = fromPack("""
            import PineCoders/Time/4 as clock
            plot(clock.secondsSince(close > open))
            plot(clock.formattedTime(time) == "00:04:00" ? 1 : 0)
            plot(clock.formattedDate(time) == "1970-01-01" ? 1 : 0)
            plot(clock.formattedDay(time) == "Thursday" ? 1 : 0)
        """)
        assertTrue(script.usesWallClock)
        val live = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        fun tick(elapsed: Long, close: Long): Double {
            val updated = bars.dropLast(1) + bars.last().copy(close = close)
            val context = PineSecurityContext(emptyMap(), asOf = bars.last().timeMs + elapsed)
            val plots = assertNotNull(live.update(updated, true, false, context)).plots
            assertEquals(listOf(1.0, 1.0, 1.0), plots.drop(1).map { it.values.last() })
            return plots.first().values.last()
        }
        assertEquals(0.0, tick(100, 501))
        assertEquals(2.0, tick(2_600, 502))
        assertTrue(tick(3_000, 500).isNaN())
        assertEquals(0.0, tick(4_000, 510))
    }

    @Test fun normalizedFeaturesKeepIndependentHistoryAndFiltersRespectTheirSwitches() = runTest {
        val script = fromPack("""
            import jdehorty/MLExtensions/2 as ml
            plot(ml.rescale(close, 1, 5, -1, 1))
            plot(ml.normalize(close, 0, 1))
            plot(ml.normalize(-close, 0, 1))
            plot(ml.n_rsi(close, 2, 1))
            plot(ml.n_cci(close, 2, 1))
            plot(ml.n_wt(close, 2, 2))
            plot(ml.n_adx(high, low, close, 2))
            plot(ml.filter_adx(close, 2, 90, true) ? 1 : 0)
            plot(ml.filter_volatility(1, 3, false) ? 1 : 0)
            plot(ml.regime_filter(ohlc4, 100, false) ? 1 : 0)
            plot(ml.tanh(close))
            plot(ml.filter_adx(length = 2, adxThreshold = 90, useAdxFilter = true) ? 1 : 0)
            plot(ml.filter_volatility(useVolatilityFilter = false) ? 1 : 0)
            plot(ml.regime_filter(threshold = 100, useRegimeFilter = false) ? 1 : 0)
        """)
        val plots = runPine(script, bars, instrument, Timeframe.M1).plots
        assertEquals(listOf(-1.0, -0.5, 0.0, 0.5, 1.0), plots[0].values.toList())
        assertEquals(listOf(0.0, 1.0, 1.0, 1.0, 1.0), plots[1].values.toList())
        assertEquals(List(5) { 0.0 }, plots[2].values.toList())
        assertEquals(1.0, plots[3].values.last())
        assertEquals(0.0, plots[4].values.last())
        // Three length-2 EMAs followed by a length-4 SMA need seven samples.
        assertTrue(plots[5].values.all { it.isNaN() })
        assertTrue(plots.slice(6..9).all { it.values.last() == 1.0 })
        assertEquals(tanh(5.0), plots[10].values.last(), 1e-12)
        assertEquals(plots.slice(7..9).map { it.values.toList() }, plots.drop(11).map { it.values.toList() })

        val reversals = listOf(4L, 2L, 3L, 1L).mapIndexed { i, price ->
            val ticks = price * 100
            Candle((bars.size + i) * 60_000L, ticks, ticks + 50, ticks - 50, ticks, 10)
        }
        val wave = runPine(script, bars + reversals, instrument, Timeframe.M1).plots[5].values
        assertTrue(wave.take(6).all { it.isNaN() })
        assertEquals(0.0, wave[6])
        assertEquals(1.0, wave[7])
        assertEquals(0.6818174181732367, wave[8], 1e-10)
    }
}
