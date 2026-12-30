package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PineExternalDataTest {
    private val stock = Instrument("NYSE:ABC", "Stock", "Stock", 2, tickValueMicrosPerLot = 0)
    private val bars = List(5) { Candle(it * 60_000L, 200, 201, 200, 201, 5) }
    private val na = Double.NaN
    private val actual = PineDataKey("request.earnings", stock.symbol, "earnings.actual")
    private fun compile(body: String, dynamic: Boolean = true) =
        compilePine("//@version=6\nindicator(\"external\", dynamic_requests=$dynamic)\n" + body.trimIndent())
    private fun run(body: String, external: PineExternalData = PineExternalData.Empty, cutoff: Long? = null,
        replay: Boolean = false, dynamic: Boolean = true) =
        runPine(compile(body, dynamic), bars, stock, Timeframe.M1,
            security = PineSecurityContext(emptyMap(), asOf = cutoff, replay = replay, externalData = external))
    private fun values(vararg rows: Pair<Long, Double>, currency: String? = null) =
        PineDataSeries(rows.map { PineObservation(it.first, it.second) }, currency)

    @Test fun eventsUsePublicationTimeAndLookaheadCannotRevealFutureReplayData() {
        val source = PineExternalData(series = mapOf(
            actual to PineDataSeries(listOf(PineObservation(60_000, 1.25), PineObservation(190_000, -0.1, 120_000))),
            actual.copy(field = "earnings.estimate") to values(0L to 1.0),
            PineDataKey("request.dividends", stock.symbol, "dividends.gross") to values(90_000L to 0.50),
            PineDataKey("request.dividends", stock.symbol, "dividends.net") to values(90_000L to 0.45),
            PineDataKey("request.splits", stock.symbol, "splits.denominator") to values(180_000L to 2.0),
        ))
        val body = """
            plot(request.earnings(syminfo.tickerid))
            plot(request.earnings(syminfo.tickerid, earnings.actual, gaps=barmerge.gaps_on))
            plot(request.earnings(syminfo.tickerid, lookahead=barmerge.lookahead_on))
            plot(request.earnings(field=earnings.estimate, ticker=syminfo.tickerid))
            plot(request.dividends(syminfo.tickerid))
            plot(request.dividends(syminfo.tickerid, dividends.net))
            plot(request.splits(syminfo.tickerid, splits.denominator, barmerge.gaps_on))
        """
        val out = run(body, source).plots
        assertContentEquals(doubleArrayOf(na, 1.25, 1.25, -0.1, -0.1), out[0].values)
        assertContentEquals(doubleArrayOf(na, 1.25, na, -0.1, na), out[1].values)
        assertContentEquals(doubleArrayOf(na, 1.25, -0.1, -0.1, -0.1), out[2].values)
        assertTrue(out[3].values.all { it == 1.0 })
        assertEquals(0.5, out[4].values.last())
        assertEquals(0.45, out[5].values.last())
        assertContentEquals(doubleArrayOf(na, na, na, 2.0, na), out[6].values)
        val replay = run(body, source, cutoff = 189_999, replay = true)
        assertEquals(1.25, replay.plots[2].values[2])
        assertTrue(replay.plots[0].values.none { it == -0.1 })
    }

    @Test fun ratesUseConfirmedDataAtTheBarOpenAndConvertOnlyPricedSeries() {
        val source = PineExternalData(series = mapOf(
            PineDataKey("request.currency_rate", "USD", "EUR") to values(0L to 0.5, 90_000L to 0.8),
            PineDataKey("request.financial", stock.symbol, "TOTAL_REVENUE", "FY") to values(0L to 500.0, currency = "USD"),
            PineDataKey("request.economic", "US", "GDPQQ") to values(0L to 1.1, 60_000L to 2.0),
            PineDataKey("request.quandl", "CFTC/SB_FO_ALL", "2") to values(120_000L to 42.0),
        ))
        val out = run("""
            plot(request.currency_rate(currency.USD, "eur"))
            plot(request.currency_rate(to="USD", from="EUR"))
            plot(request.currency_rate("USD", "USD"))
            plot(request.financial(syminfo.tickerid, "TOTAL_REVENUE", "FY", currency=currency.EUR))
            plot(request.economic("us", "GDPQQ", barmerge.gaps_on))
            plot(request.quandl("CFTC/SB_FO_ALL", index=2))
        """, source).plots
        assertContentEquals(doubleArrayOf(0.5, 0.5, 0.8, 0.8, 0.8), out[0].values)
        assertEquals(1.25, out[1].values.last())
        assertTrue(out[2].values.all { it == 1.0 })
        assertContentEquals(doubleArrayOf(250.0, 250.0, 400.0, 400.0, 400.0), out[3].values)
        assertContentEquals(doubleArrayOf(1.1, 2.0, na, na, na), out[4].values)
        assertContentEquals(doubleArrayOf(na, na, 42.0, 42.0, 42.0), out[5].values)
    }

    @Test fun invalidRequestsRaiseUnlessExplicitlyIgnoredAndDoNotReadChartPrices() {
        for (call in listOf(
            """request.dividends("UNKNOWN")""", """request.earnings("UNKNOWN")""",
            """request.splits("UNKNOWN", splits.numerator)""", """request.economic("US", "MISSING")""",
            """request.financial(syminfo.tickerid, "SALES", "FY")""", """request.quandl("UNKNOWN")""",
            """request.seed("repo", "UNKNOWN", close)""", """request.currency_rate("BAD", "BAD")""",
        )) {
            assertFailsWith<PineException>(call) { run("plot($call)") }
            val flag = if (call.startsWith("request.currency_rate")) "ignore_invalid_currency" else "ignore_invalid_symbol"
            val result = run("plot(${call.dropLast(1)}, $flag=true))")
            assertTrue(result.plots.single().values.all { it.isNaN() }, call)
            assertEquals(PineLogLevel.WARNING, result.logs.single().level)
        }
        val ignored = run("""
            [n, b] = request.seed("absent", "id", [close, close > 0], true)
            plot(n)
            plot(b ? 1 : 0)
        """)
        assertTrue(ignored.plots.first().values.all { it.isNaN() })
        assertTrue(ignored.plots.last().values.all { it == 0.0 })
    }

    @Test fun suppressingUnavailableDataDoesNotDisableOtherValidation() {
        for (call in listOf(
            """request.earnings("ABC", splits.numerator, ignore_invalid_symbol=true)""",
            """request.dividends("ABC", gaps=barmerge.lookahead_off, ignore_invalid_symbol=true)""",
            """request.quandl("CFTC", index=-1, ignore_invalid_symbol=true)""",
            """request.seed("x", "y", close, true, -1)""",
        )) assertFailsWith<PineException>(call) { run("plot($call)") }
        for (call in listOf(
            """request.seed(close, "X", close)""", """request.seed("repo", "X", close, close > 0)""",
            """request.economic("US", 1)""", """request.currency_rate("USD", "EUR", 1)""",
            """request.quandl("CFTC", index=1.25)""", """request.financial("X", true, "FY")""",
        )) assertFailsWith<PineException>(call) { compile("plot($call)") }
        assertFailsWith<PineException> {
            compile("""plot(request.currency_rate(bar_index > 0 ? "USD" : "GBP", "EUR"))""", dynamic = false)
        }
    }

    @Test fun seedHistoryTuplesAndCalculationsRunInTheIndependentDataset() {
        val day = Timeframe.D1.millis
        val daily = List(4) { Candle(it * day, 300, 300, 300, 300, 7) }
        fun row(i: Int, price: Long) = PineCalendarBar(Candle(i * day, price, price, price, price, 2),
            PineSecurityWindow(i * day, (i + 1) * day))
        val feed = PineSeedFeed("repo", "ABC", 1, listOf(row(0, 15), row(2, 25), row(3, 45)))
        val script = compile("""
            [v, p, avg] = request.seed("repo", "ABC", [close, close[1], ta.sma(close, 2)])
            plot(v)
            plot(p)
            plot(avg)
            plot(request.seed(symbol="ABC", source="repo", expression=close, calc_bars_count=1))
        """)
        fun result(asOf: Long) = runPine(script, daily, stock, Timeframe.D1, security = PineSecurityContext(
            emptyMap(), asOf = asOf, replay = true, externalData = PineExternalData(seeds = listOf(feed)))).plots
        val out = result(4 * day)
        assertContentEquals(doubleArrayOf(1.5, na, 2.5, 4.5), out[0].values)
        assertContentEquals(doubleArrayOf(na, na, 1.5, 2.5), out[1].values)
        assertContentEquals(doubleArrayOf(na, na, 2.0, 3.5), out[2].values)
        assertContentEquals(doubleArrayOf(na, na, na, 4.5), out[3].values)
        assertContentEquals(doubleArrayOf(1.5, na, na, na), result(3 * day - 1)[0].values)
        assertTrue(result(day - 1)[0].values.all { it.isNaN() })
        // The supplied seed can outlive a historical chart even without a replay clock.
        val early = runPine(script, daily.take(3), stock, Timeframe.D1, security = PineSecurityContext(
            emptyMap(), externalData = PineExternalData(seeds = listOf(feed))))
        assertContentEquals(doubleArrayOf(na, na, 2.5), early.plots.last().values)
    }

    @Test fun publicationsDuringMarketClosuresAreDeliveredExactlyOnce() {
        val chart = listOf(bars[0], bars[3], bars[4])
        val seed = PineSeedFeed("repo", "after_hours", 1, listOf(
            PineCalendarBar(Candle(0, 50, 55, 50, 54, 1), PineSecurityWindow(0, 90_000))))
        val data = PineExternalData(series = mapOf(actual to values(90_000L to 0.75)), seeds = listOf(seed))
        val out = runPine(compile("""
            plot(request.earnings(syminfo.tickerid, gaps=barmerge.gaps_on))
            plot(request.seed("repo", "after_hours", close))
        """), chart, stock, Timeframe.M1, security = PineSecurityContext(emptyMap(), externalData = data)).plots
        assertContentEquals(doubleArrayOf(na, 0.75, na), out[0].values)
        assertContentEquals(doubleArrayOf(na, 5.4, na), out[1].values)
    }

    @Test fun strictDynamicRequestsSeparateDataFieldsAndContexts() {
        val source = PineExternalData(series = mapOf(
            PineDataKey("request.economic", "US", "A") to values(0L to 1.0),
            PineDataKey("request.economic", "US", "B") to values(0L to 2.0),
        ))
        val script = compile("""plot(request.economic("US", barstate.isrealtime ? "B" : "A"))""")
        val error = assertFailsWith<PineException> {
            runPine(script, bars, stock, Timeframe.M1, lastBarConfirmed = false,
                inputOverrides = mapOf(PINE_STRICT_REQUESTS_INPUT to "true"),
                security = PineSecurityContext(emptyMap(), externalData = source))
        }
        assertTrue("严格动态请求" in error.detail)
    }

    @Test fun publicationAndSnapshotChangesDoNotReuseStaleResults() {
        val data = PineExternalData(series = mapOf(actual to values(0L to 1.0, 270_000L to 2.0)))
        val session = PineRealtimeSession(compile("plot(request.earnings(syminfo.tickerid))"), stock, Timeframe.M1, 0, 0, emptyMap())
        fun update(snapshot: PineExternalData, now: Long) = session.update(bars, true, false,
            PineSecurityContext(emptyMap(), externalData = snapshot, asOf = now))!!.plots.single().values.last()
        assertEquals(1.0, update(data, 269_999))
        assertEquals(2.0, update(data, 270_000))
        assertEquals(3.0, update(PineExternalData(series = mapOf(actual to values(0L to 3.0))), 270_000))
        assertFailsWith<IllegalArgumentException> { values(10L to 1.0, 1L to 2.0) }
    }
}
