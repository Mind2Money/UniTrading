package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

class PineCalendarSecurityTest {
    private val instrument = Instrument("TEST", "Test", "期货", 2, tickValueMicrosPerLot = 1)
    private fun time(s: String) = Instant.parse("${s}T00:00:00Z").toEpochMilliseconds()
    private fun daily(date: String, price: Long) = Candle(time(date), price * 100, price * 100, price * 100, price * 100, 1)
    private fun code(body: String) = compilePine("//@version=6\nindicator(\"calendar\")\n${body.trimIndent()}")
    private fun period(text: String) = requireNotNull(pineParseResolution(text))

    @Test fun aWeeklyChartUsesThePublishedFinalSessionEvenWhenTheNextWeekHasNotStarted() {
        assertEquals(period("1W"), PineResolution.fromChart(Timeframe.W1))
        val week = daily("2026-11-23", 12)
        val symbol = instrument.copy(symbol = "@NQ")
        val context = PineSecurityContext(emptyMap(), electronic = true)
        val window = context.chartWindow(listOf(week), 0, Timeframe.W1, symbol)
        assertEquals(Instant.parse("2026-11-22T23:00:00Z").toEpochMilliseconds(), window.start)
        assertEquals(Instant.parse("2026-11-27T18:15:00Z").toEpochMilliseconds(), window.end)
        assertEquals(window.end, pineSecurityWindow(week, Timeframe.W1, "@NQ", true, false).end)
        assertEquals(Instant.parse("2026-03-08T22:00:00Z").toEpochMilliseconds(),
            pineSecurityWindow(daily("2026-03-09", 12), Timeframe.W1, "@MNQ", false, true).start)
    }

    @Test fun extraHolidayLabelDoesNotDisplacePreviousDayOrBreakDailyTuples() {
        val script = code("""
            [t, prev, c] = request.security(syminfo.tickerid, "D", [time, high[1], close], lookahead=barmerge.lookahead_off)
            plot(prev)
            plot(c)
            plot(request.security("", "D", low[1], lookahead=barmerge.lookahead_on))
        """)
        val days = listOf(daily("2026-11-25", 25), daily("2026-11-26", 999), daily("2026-11-27", 27))
        val chart = listOf(daily("2026-11-27", 1).copy(timeMs = Instant.parse("2026-11-27T18:14:00Z").toEpochMilliseconds()))
        for (symbol in listOf("ES", "@MES", "NQ1!", "MNQZ6")) {
            val context = PineSecurityContext(mapOf(Timeframe.D1 to days.reversed()), electronic = true, targetCache = PineTargetCache())
            val result = runPine(script, chart, instrument.copy(symbol = symbol), Timeframe.M1, security = context)
            assertEquals(listOf(25.0, 27.0, 25.0), result.plots.map { it.values.single() })
            assertEquals(1, context.targetWarnings.size)
        }
    }

    @Test fun replaySkipsExtraHolidayLabelAndWaitsForTheCombinedSessionClose() {
        val script = code("""plot(request.security("", "D", close))""")
        val days = listOf(daily("2026-11-25", 25), daily("2026-11-26", 999), daily("2026-11-27", 27))
        val close = Instant.parse("2026-11-27T18:15:00Z").toEpochMilliseconds()
        fun at(end: Long, feed: List<Candle>) = runPine(script, listOf(days.first().copy(timeMs = close - 60_000)),
            instrument.copy(symbol = "MES"), Timeframe.M1, security = PineSecurityContext(
                mapOf(Timeframe.D1 to feed), replay = true, electronic = true, asOf = end)).plots.single().values.single()
        assertEquals(25.0, at(close - 1, days))
        assertEquals(25.0, at(close - 1, days.dropLast(1)))
        assertEquals(27.0, at(close, days))
        assertEquals(27.0, at(close, listOf(days.first(), days.last())))
    }

    @Test fun ordinaryDailyFeedsKeepTheSameDate() {
        val script = code("""plot(request.security("", "D", close))""")
        val days = listOf(daily("2026-11-25", 25), daily("2026-11-26", 26))
        val context = PineSecurityContext(mapOf(Timeframe.D1 to days))
        val result = runPine(script, listOf(daily("2026-11-27", 1)), instrument, Timeframe.M1, security = context)
        assertEquals(26.0, result.plots.single().values.single())
        assertTrue(context.targetWarnings.isEmpty())
    }

    @Test fun multiDayCountsTradingDaysAndRestartsAtTheYearBoundary() {
        val start = LocalDate(2025, 1, 1)
        val days = (0..371).map { start.plus(it, DateTimeUnit.DAY) }.filter { it.dayOfWeek.ordinal < 5 }
            .mapIndexed { i, day -> daily(day.toString(), (i + 1).toLong()) }
        val out = pineAggregateCalendar(days, period("2D"), "TEST", false, time("2026-01-08"), 1)
        val lastYear = out.single { it.candle.timeMs == time("2025-12-31") }
        val newYear = out.single { it.candle.timeMs == time("2026-01-01") }
        assertEquals(1L, lastYear.candle.volume); assertEquals(time("2026-01-01"), lastYear.window.end)
        assertEquals(2L, newYear.candle.volume)
        assertEquals((days.indexOfFirst { it.timeMs == time("2026-01-02") } + 1) * 100L, newYear.candle.close)
    }

    @Test fun monthAndQuarterUseCalendarMonthsIncludingLeapDay() {
        val days = listOf("2024-01-01", "2024-01-31", "2024-02-01", "2024-02-29", "2024-03-01", "2024-03-31", "2024-04-01")
            .mapIndexed { i, day -> daily(day, (i + 1).toLong()) }
        val months = pineAggregateCalendar(days, period("1M"), "TEST", false, time("2024-04-02"), 1)
        assertEquals(listOf(200L, 400L, 600L, 700L), months.map { it.candle.close })
        assertEquals(time("2024-03-01"), months[1].window.end)
        assertEquals(time("2024-05-01"), months.last().window.end)
        val quarter = pineAggregateCalendar(days, period("3M"), "TEST", false, time("2024-04-02"), 1)
        assertEquals(listOf(600L, 700L), quarter.map { it.candle.close })
        assertEquals(time("2024-04-01"), quarter.first().window.end)
    }

    @Test fun multiWeekAlignmentSpansNewYearsLeadingPartialWeek() {
        val days = listOf("2025-12-22", "2025-12-29", "2025-12-31", "2026-01-02", "2026-01-05")
            .mapIndexed { i, day -> daily(day, (i + 1).toLong()) }
        val out = pineAggregateCalendar(days, period("2W"), "TEST", false, time("2026-01-06"), 1)
        assertEquals(listOf(400L, 500L), out.map { it.candle.close })
        assertEquals(time("2026-01-03"), out.first().window.end)
    }

    @Test fun cmeWeeklyBoundariesFollowChicagoDaylightSaving() {
        val days = listOf("2026-03-02", "2026-03-03", "2026-03-04", "2026-03-05", "2026-03-06", "2026-03-09")
            .mapIndexed { i, day -> daily(day, (i + 1).toLong()) }
        val out = pineAggregateCalendar(days, period("1W"), "@MES", false, time("2026-03-10"), 1)
        assertEquals(2, out.size)
        assertEquals(Instant.parse("2026-03-01T23:00:00Z").toEpochMilliseconds(), out[0].window.start)
        assertEquals(Instant.parse("2026-03-06T22:00:00Z").toEpochMilliseconds(), out[0].window.end)
        assertEquals(Instant.parse("2026-03-08T22:00:00Z").toEpochMilliseconds(), out[1].window.start)
        assertEquals(Instant.parse("2026-03-13T21:00:00Z").toEpochMilliseconds(), out[1].window.end)
    }

    @Test fun incompleteBeginningOfARequiredCalendarPeriodIsNotInvented() {
        val days = listOf(daily("2026-02-10", 10), daily("2026-02-11", 11))
        assertFailsWith<PineException> { pineAggregateCalendar(days, period("2D"), "TEST", false, time("2026-02-12"), 1) }
        assertFailsWith<PineException> { pineAggregateCalendar(days, period("1M"), "TEST", false, time("2026-02-12"), 1) }
        val missing = listOf(daily("2026-01-01", 1), daily("2026-01-20", 2))
        assertFailsWith<PineException> { pineAggregateCalendar(missing, period("2D"), "TEST", false, time("2026-01-21"), 1) }
    }

    @Test fun calendarExpressionsRunInsideTheRequestedResolution() {
        val days = listOf("2026-01-01", "2026-01-02", "2026-01-03", "2026-01-04", "2026-01-05", "2026-01-06")
            .mapIndexed { i, day -> daily(day, (i + 1).toLong()) }
        val script = code("""
            plot(request.security(syminfo.tickerid, "2D", ta.sma(close, 2)))
            plot(request.security(syminfo.tickerid, "1M", timeframe.ismonthly ? close : 0, lookahead=barmerge.lookahead_on))
        """)
        val result = runPine(script, days, instrument, Timeframe.D1,
            security = PineSecurityContext(mapOf(Timeframe.D1 to days)))
        assertTrue(result.plots[0].values.take(3).all { it.isNaN() })
        assertEquals(3.0, result.plots[0].values[3])
        assertEquals(5.0, result.plots[0].values[5])
        assertEquals(List(6) { 6.0 }, result.plots[1].values.toList())
    }

    @Test fun lowerTimeframesSelectFirstOrLastIntrabarAndEvaluateTheirOwnSeries() {
        val source = List(15) { i -> Candle(i * 60_000L, (i + 1) * 100L, (i + 1) * 100L, (i + 1) * 100L, (i + 1) * 100L, 1) }
        val chart = source.chunked(5).map { group -> Candle(group.first().timeMs, group.first().open, group.last().high, group.first().low, group.last().close, 5) }
        val result = runPine(code("""
            plot(request.security(syminfo.tickerid, "1", close))
            plot(request.security(syminfo.tickerid, "1", close, lookahead=barmerge.lookahead_on))
            plot(request.security(syminfo.tickerid, "1", ta.sma(close, 2)))
        """), chart, instrument, Timeframe.M5, security = PineSecurityContext(mapOf(Timeframe.M1 to source)))
        assertEquals(listOf(5.0, 10.0, 15.0), result.plots[0].values.toList())
        assertEquals(listOf(1.0, 6.0, 11.0), result.plots[1].values.toList())
        assertEquals(listOf(4.5, 9.5, 14.5), result.plots[2].values.toList())
    }

    @Test fun lowerDailyBarsFollowTheActualMultiDayChartBoundariesAcrossAWeekend() {
        val daily = listOf("2026-01-01", "2026-01-02", "2026-01-05", "2026-01-06")
            .mapIndexed { i, day -> daily(day, (i + 1).toLong()) }
        val chart = listOf(Candle(time("2026-01-01"), 100, 200, 100, 200, 2),
            Candle(time("2026-01-05"), 300, 300, 300, 300, 1))
        val script = code("""
            plot(request.security(syminfo.tickerid, "1D", close))
            plot(request.security(syminfo.tickerid, "1D", close, lookahead=barmerge.lookahead_on))
        """)
        val context = PineSecurityContext(mapOf(Timeframe.D1 to daily), replay = true,
            asOf = Instant.parse("2026-01-06T12:00:00Z").toEpochMilliseconds())
        val result = runPine(script, chart, instrument, requireNotNull(Timeframe.of(2, Timeframe.DAY)),
            lastBarConfirmed = false, security = context)
        assertEquals(listOf(2.0, 3.0), result.plots[0].values.toList())
        assertEquals(listOf(1.0, 3.0), result.plots[1].values.toList())
    }

    @Test fun lowerRealtimeUsesLatestAvailableAndReplayDoesNotSeeFuture() {
        val source = List(15) { i -> Candle(i * 60_000L, (i + 1) * 100L, (i + 1) * 100L, (i + 1) * 100L, (i + 1) * 100L, 1) }
        val chart = listOf(Candle(0, 100, 500, 100, 500, 5), Candle(300_000, 600, 800, 600, 800, 3))
        val script = code("""
            plot(request.security(syminfo.tickerid, "1", close))
            plot(request.security(syminfo.tickerid, "1", close, lookahead=barmerge.lookahead_on))
        """)
        val context = PineSecurityContext(mapOf(Timeframe.M1 to source), asOf = 450_000)
        val live = runPine(script, chart, instrument, Timeframe.M5, lastBarConfirmed = false, security = context)
        assertEquals(8.0, live.plots[0].values.last()); assertEquals(8.0, live.plots[1].values.last())
        val replay = PineSecurityContext(mapOf(Timeframe.M1 to source), replay = true, asOf = 450_000)
        val safe = runPine(script, chart, instrument, Timeframe.M5, lastBarConfirmed = false, security = replay)
        assertEquals(7.0, safe.plots[0].values.last()); assertEquals(7.0, safe.plots[1].values.last())
    }

    @Test fun replayFiltersFutureDailyAndSecondBarsBeforeEvaluatingExpressions() {
        val days = (1..6).map { daily("2026-01-0$it", it.toLong()) }
        val month = code("plot(request.security(syminfo.tickerid, \"1M\", close, lookahead=barmerge.lookahead_on))")
        val monthly = runPine(month, days.take(2), instrument, Timeframe.D1,
            security = PineSecurityContext(mapOf(Timeframe.D1 to days), replay = true, asOf = time("2026-01-03")))
        assertEquals(listOf(2.0, 2.0), monthly.plots.single().values.toList())

        val seconds = List(120) { i -> Candle(i * 1_000L, (i + 1) * 100L, (i + 1) * 100L, (i + 1) * 100L, (i + 1) * 100L, 1) }
        val chart = listOf(Candle(0, 100, 6000, 100, 6000, 60), Candle(60_000, 6100, 9000, 6100, 9000, 30))
        val secondScript = code("plot(request.security(syminfo.tickerid, \"1S\", close))")
        val result = runPine(secondScript, chart, instrument, Timeframe.M1, lastBarConfirmed = false,
            security = PineSecurityContext(mapOf(Timeframe.ofSeconds(1) to seconds), replay = true, asOf = 90_000))
        assertEquals(90.0, result.plots.single().values.last())
    }

    @Test fun replayClockReevaluatesPreloadedIntrabarsEvenWhenTheChartBarIsUnchanged() {
        val source = List(15) { i -> Candle(i * 60_000L, (i + 1) * 100L, (i + 1) * 100L, (i + 1) * 100L, (i + 1) * 100L, 1) }
        val chart = listOf(Candle(0, 100, 500, 100, 500, 5), Candle(300_000, 600, 600, 600, 600, 1))
        val script = code("plot(request.security(syminfo.tickerid, \"1\", close))")
        val session = PineRealtimeSession(script, instrument, Timeframe.M5, 0, 0, emptyMap())
        val feeds = mapOf(Timeframe.M1 to source)
        val a = assertNotNull(session.update(chart, true, false, PineSecurityContext(feeds, replay = true, asOf = 360_000)))
        val b = assertNotNull(session.update(chart, true, false, PineSecurityContext(feeds, replay = true, asOf = 420_000)))
        assertEquals(6.0, a.plots.single().values.last()); assertEquals(7.0, b.plots.single().values.last())
        assertFailsWith<PineException> { runPine(script, chart, instrument, Timeframe.M5,
            security = PineSecurityContext(feeds, replay = true)) }
    }

    @Test fun lowerGapsAndUnavailableSourcesAreReported() {
        val source = (0..4).map { i -> Candle(i * 60_000L, (i + 1) * 100L, (i + 1) * 100L, (i + 1) * 100L, (i + 1) * 100L, 1) }
        val chart = listOf(Candle(0,100,500,100,500), Candle(300_000,500,500,500,500))
        val script = code("""
            plot(request.security(syminfo.tickerid, "1", close))
            plot(request.security(syminfo.tickerid, "1", close, gaps=barmerge.gaps_on))
        """)
        val result = runPine(script, chart, instrument, Timeframe.M5, security = PineSecurityContext(mapOf(Timeframe.M1 to source)))
        assertEquals(5.0, result.plots[0].values.last()); assertTrue(result.plots[1].values.last().isNaN())
        val blocked = PineSecurityContext(emptyMap(), unavailable = mapOf(Timeframe.M1 to "缺少分钟历史"))
        val error = assertFailsWith<PineException> { runPine(script, chart, instrument, Timeframe.M5, security = blocked) }
        assertTrue(error.message.orEmpty().contains("缺少分钟历史"))
    }
}
