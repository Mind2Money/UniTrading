package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PineSymbolMetadataTest {
    private val stock = Instrument("TEST:A", "Test", "stock", 2, tickValueMicrosPerLot = 1)
    private val bars = List(2) { Candle(it * 60_000L, 1200, 1300, 1000, 1100, 100) }
    private fun script(body: String) =
        compilePine("//@version=6\nindicator(\"Symbol metadata\")\n" + body.trimIndent())

    @Test fun tickAggressorIsNotInferredFromPricesOrVolume() {
        val code = script("""
            const int buy = aggressor.buy
            const int sell = aggressor.sell
            series int side = aggressor_side
            plot(buy)
            plot(sell)
            plot(side)
            plot(na(aggressor_side[1]) ? 1 : 0)
        """)
        for (frame in listOf(Timeframe.ofSeconds(1), Timeframe.M1)) {
            val result = runPine(code, bars, stock, frame, lastBarConfirmed = false)
            assertEquals(listOf(1.0, 2.0, Double.NaN, 1.0), result.plots.map { it.values.last() })
        }
        val shadowed = runPine(script("int aggressor_side = 8\nplot(aggressor_side)"), bars, stock, Timeframe.M1)
        assertEquals(8.0, shadowed.plots.single().values.last())
    }

    @Test fun missingMetadataPreservesPineMissingValues() {
        val code = script("""
            plot(na(syminfo.industry) and na(syminfo.sector) and syminfo.isin == "" ? 1 : 0)
            plot(syminfo.employees)
            plot(syminfo.recommendations_total)
            plot(syminfo.target_price_average)
            plot(earnings.future_time)
            plot(dividends.future_amount)
            plot(nz(earnings.future_eps, -1))
        """)
        val result = runPine(code, bars, stock, Timeframe.M1)
        assertEquals(listOf(1.0) + List(5) { Double.NaN } + -1.0, result.plots.map { it.values.last() })
    }

    @Test fun snapshotFieldsHaveIndependentValuesAndQualifications() {
        val metadata = PineSymbolMetadata(
            isin = "TEST", sector = "Services", industry = "Software", employees = 1, shareholders = 2,
            sharesOutstandingTotal = 4_000_000_000L, sharesOutstandingFloat = 3.5,
            recommendationsBuy = 4, recommendationsBuyStrong = 5, recommendationsHold = 6,
            recommendationsSell = 7, recommendationsSellStrong = 0, recommendationsTotal = 22,
            recommendationsDate = 9, targetPriceAverage = 10.5, targetPriceDate = 11,
            targetPriceEstimates = 12.0, targetPriceHigh = 13.0, targetPriceLow = 8.0, targetPriceMedian = 10.0,
            futureDividendAmount = 0.25, futureDividendExDate = 17, futureDividendPayDate = 18, futureEps = -1.5,
            futurePeriodEndTime = 20, futureRevenue = 21.5, futureEarningsTime = 22,
        )
        val code = script("""
            simple string identifier = syminfo.isin
            simple int employees = syminfo.employees
            simple int outstanding = syminfo.shares_outstanding_total
            simple float available = syminfo.shares_outstanding_float
            series int date = earnings.future_time
            plot(identifier == "TEST" and syminfo.sector == "Services" and syminfo.industry == "Software" ? 1 : 0)
            plot(employees)
            plot(syminfo.shareholders)
            plot(outstanding)
            plot(available)
            plot(syminfo.recommendations_buy)
            plot(syminfo.recommendations_buy_strong)
            plot(syminfo.recommendations_hold)
            plot(syminfo.recommendations_sell)
            plot(syminfo.recommendations_sell_strong)
            plot(syminfo.recommendations_total)
            plot(syminfo.recommendations_date)
            plot(syminfo.target_price_average)
            plot(syminfo.target_price_date)
            plot(syminfo.target_price_estimates)
            plot(syminfo.target_price_high)
            plot(syminfo.target_price_low)
            plot(syminfo.target_price_median)
            plot(dividends.future_amount)
            plot(dividends.future_ex_date)
            plot(dividends.future_pay_date)
            plot(earnings.future_eps[1])
            plot(earnings.future_period_end_time)
            plot(earnings.future_revenue)
            plot(date)
        """)
        val data = PineExternalData(metadata = mapOf(stock.symbol to metadata))
        val result = runPine(code, bars, stock, Timeframe.M1, security = PineSecurityContext(emptyMap(), externalData = data))
        assertEquals(listOf(1.0, 1.0, 2.0, 4_000_000_000.0, 3.5, 4.0, 5.0, 6.0, 7.0, 0.0, 22.0, 9.0,
            10.5, 11.0, 12.0, 13.0, 8.0, 10.0, 0.25, 17.0, 18.0, -1.5, 20.0, 21.5, 22.0),
            result.plots.map { it.values.last() })
        for (invalid in listOf("simple int v = syminfo.recommendations_buy", "simple float v = earnings.future_eps",
            "const int v = syminfo.employees", "series int v = syminfo.target_price_estimates",
            "simple int v = aggressor_side", "series string v = dividends.future_ex_date")) {
            assertFailsWith<PineException>(invalid) { script("$invalid\nplot(0)") }
        }
    }

    @Test fun changingSnapshotOrPublicationCutoffInvalidatesChartAndCrossSymbolResults() {
        val other = stock.copy(symbol = "TEST:B")
        val code = script("""
            plot(syminfo.employees)
            plot(request.security("TEST:B", "1", syminfo.employees))
        """)
        val session = PineRealtimeSession(code, stock, Timeframe.M1, 0, 0, emptyMap())
        val cache = PineTargetCache()
        fun snapshot(value: Long) = PineExternalData(metadata = mapOf(
            stock.symbol to PineSymbolMetadata(publishedAt = 150_000, employees = value),
            other.symbol to PineSymbolMetadata(publishedAt = 150_000, employees = value + 10),
        ))
        fun read(data: PineExternalData, now: Long) = session.update(bars, false, true,
            PineSecurityContext(emptyMap(), asOf = now, instruments = listOf(other),
                crossFeeds = mapOf((other.symbol to Timeframe.M1) to bars), targetCache = cache, externalData = data)
        )!!.plots.map { it.values.last() }
        val first = snapshot(1)
        assertTrue(read(first, 149_999).all { it.isNaN() })
        assertEquals(listOf(1.0, 11.0), read(first, 150_000))
        assertEquals(listOf(2.0, 12.0), read(snapshot(2), 150_000))
        assertTrue(read(PineExternalData.Empty, 150_000).all { it.isNaN() })
    }

    @Test fun replayNeedsAPublicationTimestampAndHidesLaterSnapshotsOnRewind() {
        val code = script("plot(earnings.future_time)")
        val session = PineRealtimeSession(code, stock, Timeframe.M1, 0, 0, emptyMap())
        fun snapshot(at: Long?) = PineExternalData(metadata = mapOf(
            stock.symbol to PineSymbolMetadata(publishedAt = at, futureEarningsTime = 900_000)
        ))
        fun read(data: PineExternalData, now: Long) = session.update(bars, false, true,
            PineSecurityContext(emptyMap(), replay = true, asOf = now, externalData = data)
        )!!.plots.single().values.last()
        assertTrue(read(snapshot(null), 160_000).isNaN())
        val data = snapshot(150_000)
        assertEquals(900_000.0, read(data, 150_000))
        assertTrue(read(data, 149_999).isNaN())
    }

    @Test fun unchangedExternalClockDoesNotConsumeOrResetIntrabarUpdates() {
        val code = script("""
            count() =>
                varip int ticks = 0
                if barstate.isnew
                    ticks := 0
                ticks += 1
                ticks
            plot(request.security("", "5", count()))
            plot(count())
            plot(syminfo.employees)
        """)
        val session = PineRealtimeSession(code, stock, Timeframe.M1, 0, 0, emptyMap())
        val cache = PineTargetCache()
        val data = PineExternalData(metadata = mapOf(stock.symbol to PineSymbolMetadata(publishedAt = 95_000, employees = 3)))
        fun read(now: Long, close: Long): PineResult {
            val feed = mapOf(Timeframe.M5 to listOf(bars.first().copy(close = close)))
            val chart = listOf(bars.first(), bars.last().copy(close = close))
            return session.update(chart, true, false, PineSecurityContext(feed, asOf = now,
                externalData = data, targetCache = cache))!!
        }
        val first = read(75_000, 1100)
        assertEquals(listOf(1.0, 1.0, Double.NaN), first.plots.map { it.values.last() })
        assertSame(first, read(81_000, 1100))
        assertEquals(listOf(2.0, 2.0, Double.NaN), read(90_000, 1200).plots.map { it.values.last() })
        assertEquals(listOf(3.0, 3.0, 3.0), read(95_000, 1201).plots.map { it.values.last() })
    }

    @Test fun externalClockTracksPublicationAndCloseTimesInBothDirections() {
        val key = PineDataKey("request.economic", "US", "GDP")
        val series = PineDataSeries(listOf(PineObservation(10, 1.0), PineObservation(30, 4.0, effectiveAt = 25)))
        fun row(end: Long) = PineCalendarBar(bars.first(), PineSecurityWindow(0, end))
        val seed = PineSeedFeed("test", "bars", 2, listOf(row(20)))
        val synthetic = PineSyntheticFeed(stock.symbol, PineResolution.fromChart(Timeframe.M1), false,
            PinePriceChart(PineChartType.KAGI, 1.0))
        val data = PineExternalData(metadata = mapOf(stock.symbol to PineSymbolMetadata(publishedAt = 15)),
            series = mapOf(key to series), seeds = listOf(seed), synthetic = mapOf(synthetic to listOf(row(40), row(40))))
        for (instant in listOf(10L, 15L, 20L, 30L, 40L)) {
            assertTrue(data.visibilityChanged(instant - 1, instant))
            assertTrue(data.visibilityChanged(instant, instant - 1))
            assertFalse(data.visibilityChanged(instant, instant + 1))
        }
        assertFalse(data.visibilityChanged(20, 29))
        assertTrue(data.visibilityChanged(35, 5))
    }
}
