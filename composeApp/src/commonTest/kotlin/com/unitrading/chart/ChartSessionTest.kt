package com.unitrading.chart

import com.unitrading.broker.aggregateRegularMinutes
import com.unitrading.broker.regularBucketEnd
import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import kotlin.test.*
import kotlin.time.Instant

class ChartSessionTest {
    @Test fun electronicCountdownStartsAtChicagoOpenAndStopsAtTheMaintenanceBreak() {
        val four = Timeframe.ofMinutes(240)
        fun at(value: String) = rithmicIntradayCountdown("@MES", four, false, Instant.parse(value).toEpochMilliseconds())
        assertEquals("4:00:00", at("2026-03-05T23:00:00Z"))
        assertEquals("4:00:00", at("2026-03-08T22:00:00Z"))
        assertEquals("00:01", at("2026-03-09T20:59:59Z"))
        assertNull(at("2026-03-09T21:00:00Z"))
    }

    @Test fun dividersFollowSessionOpenAcrossTheWeekendAndNotMidnight() {
        val bars = listOf(candle("2026-03-06T21:00:00Z"), candle("2026-03-08T22:00:00Z"),
            candle("2026-03-09T00:00:00Z"), candle("2026-03-09T22:00:00Z"))
        assertEquals(listOf(1, 3), tradingDayDividerSlots(bars, bars.indices, "@MNQ", regular = false))
        assertEquals(listOf(3), tradingDayDividerSlots(bars, 2..3, "MNQH6", regular = false))
        val regular = listOf(candle("2026-03-06T14:30:00Z"), candle("2026-03-06T18:30:00Z"),
            candle("2026-03-09T13:30:00Z"))
        assertEquals(listOf(2), tradingDayDividerSlots(regular, regular.indices, "@MES", regular = true))
    }

    @Test fun rithmicCountdownFollowsTheLiveBucketAndRegularSessionClose() {
        fun at(time: String, timeframe: Timeframe, regular: Boolean = false) =
            rithmicIntradayCountdown("@MES", timeframe, regular, Instant.parse(time).toEpochMilliseconds())
        assertEquals("00:01", at("2026-12-02T19:29:59Z", Timeframe.M5))
        assertEquals("05:00", at("2026-12-02T19:30:00Z", Timeframe.M5))
        assertEquals("00:10", at("2026-12-02T21:14:50Z", Timeframe.H1, regular = true))
        assertNull(at("2026-12-02T21:15:00Z", Timeframe.H1, regular = true))
        assertNull(at("2026-12-02T19:30:00Z", Timeframe.D1))
    }

    @Test fun backgroundWarmFollowsWeekdaySessionAcrossDaylightSaving() {
        fun warm(value: String) = isRegularWarmTime(Instant.parse(value).toEpochMilliseconds())
        assertFalse(warm("2026-03-06T14:29:59Z"))
        assertTrue(warm("2026-03-06T14:30:00Z"))
        assertTrue(warm("2026-03-06T21:14:59Z"))
        assertFalse(warm("2026-03-06T21:15:00Z"))
        assertFalse(warm("2026-03-07T14:30:00Z"))
        assertFalse(warm("2026-03-08T13:30:00Z"))
        assertFalse(warm("2026-03-09T13:29:59Z"))
        assertTrue(warm("2026-03-09T13:30:00Z"))
        assertTrue(warm("2026-03-09T20:14:59Z"))
        assertFalse(warm("2026-03-09T20:15:00Z"))
    }
    @Test fun priceSessionFollowsChicagoTimeEachDay() {
        fun active(value: String) = isRegularChartTime("@MES", Instant.parse(value).toEpochMilliseconds())
        assertFalse(active("2026-01-15T14:29:59Z"))
        assertTrue(active("2026-01-15T14:30:00Z"))
        assertFalse(active("2026-01-15T21:15:00Z"))
        assertTrue(active("2026-07-15T13:30:00Z"))
        assertTrue(active("2026-07-18T13:30:00Z"))
    }

    @Test fun regularCalendarOverrideStopsReplayAtAnEarlyClose() {
        val beforeClose = candle("2026-11-27T18:14:00Z")
        val atClose = candle("2026-11-27T18:15:00Z")
        assertTrue(isRegularChartTime("@MES", beforeClose.timeMs))
        assertFalse(isRegularChartTime("@MES", atClose.timeMs))
        assertNull(regularChartSession("@MES", atClose.timeMs))
        assertFalse(isRegularChartTime("@MES", Instant.parse("2026-11-26T16:00:00Z").toEpochMilliseconds()))
        assertEquals(listOf(beforeClose), chartSessionCandles(listOf(beforeClose, atClose), "@MES", Timeframe.M1, true).first)
        val session = assertNotNull(regularChartSession("MESZ6", beforeClose.timeMs))
        assertEquals(atClose.timeMs, session.bucketEnd(session.bucketStart(beforeClose.timeMs, Timeframe.H1), Timeframe.H1))
        assertEquals("00:01", rithmicIntradayCountdown("@MES", Timeframe.H1, true, atClose.timeMs - 1_000))
        assertNull(rithmicIntradayCountdown("@MES", Timeframe.H1, true, atClose.timeMs))
        assertTrue(isRegularChartTime("@MCL", atClose.timeMs))
        assertTrue(isRegularChartTime("@MES", candle("2026-11-30T18:15:00Z").timeMs))
    }

    @Test fun skippedRthDateCannotLeakIntoReplayOrDailyAggregation() {
        val skipped = listOf(candle("2026-11-26T14:30:00Z"), candle("2026-11-26T16:00:00Z"),
            candle("2026-11-26T21:14:00Z"))
        for (symbol in listOf("@MES", "CME_MINI:MNQ1!", "ESZ6", "NQ")) {
            assertTrue(skipped.all { regularChartSession(symbol, it.timeMs) == null })
            assertTrue(chartSessionCandles(skipped, symbol, Timeframe.D1, true).first.isEmpty())
            assertTrue(replayChartBars(skipped, skipped.lastIndex, Timeframe.M1, Timeframe.M1, symbol, true).isEmpty())
        }
        assertEquals(skipped, replayChartBars(skipped, skipped.lastIndex, Timeframe.M1, Timeframe.M1, "@MES", false))
    }

    @Test fun earlyClosePreservesTheLastShortHourAndExcludesLaterExtremes() {
        val first = candle("2026-11-27T17:30:00Z")
        val last = candle("2026-11-27T18:14:00Z", high = 17, close = 16)
        val bars = listOf(first, last, candle("2026-11-27T18:15:00Z", high = 90),
            candle("2026-11-27T19:30:00Z", high = 100))
        val expected = listOf(first.copy(high = 17, close = 16, volume = 4))
        assertEquals(expected, replayChartBars(bars, bars.lastIndex, Timeframe.M1, Timeframe.H1, "@MNQ", true))
        assertEquals(expected, chartSessionCandles(bars, "MNQZ6", Timeframe.H1, true).first)
        assertEquals(listOf(first, last), replayChartBars(bars, bars.lastIndex, Timeframe.M1, Timeframe.M1, "@MNQ", true))
    }

    @Test fun offsetsUseTheSuppliedNetworkTimestamp() {
        val winter = Instant.parse("2026-01-15T12:00:00Z").toEpochMilliseconds()
        val summer = Instant.parse("2026-07-15T12:00:00Z").toEpochMilliseconds()
        assertEquals("(UTC-5) 纽约", com.unitrading.app.ChartTimeZone.NEW_YORK.labelAt(winter))
        assertEquals("(UTC-4) 纽约", com.unitrading.app.ChartTimeZone.NEW_YORK.labelAt(summer))
        assertEquals("(UTC-6) 芝加哥", com.unitrading.app.ChartTimeZone.CHICAGO.labelAt(winter))
        assertEquals("(UTC-5) 芝加哥", com.unitrading.app.ChartTimeZone.CHICAGO.labelAt(summer))
        assertEquals("(UTC+0) 伦敦", com.unitrading.app.ChartTimeZone.LONDON.labelAt(winter))
        assertEquals("(UTC+1) 伦敦", com.unitrading.app.ChartTimeZone.LONDON.labelAt(summer))
        assertEquals("纽约（等待行情时间）", com.unitrading.app.ChartTimeZone.NEW_YORK.labelAt(null))
    }
    private fun candle(time: String, open: Long = 10, high: Long = 12, low: Long = 9, close: Long = 11, volume: Long? = 2) =
        Candle(Instant.parse(time).toEpochMilliseconds(), open, high, low, close, volume)

    @Test fun regularSessionUsesChicagoDstAndExcludesOutsideBars() {
        val winter = listOf(candle("2026-01-15T14:29:00Z"), candle("2026-01-15T14:30:00Z"), candle("2026-01-15T21:14:00Z"), candle("2026-01-15T21:15:00Z"))
        val summer = listOf(candle("2026-07-15T13:29:00Z"), candle("2026-07-15T13:30:00Z"), candle("2026-07-15T20:14:00Z"), candle("2026-07-15T20:15:00Z"))
        assertEquals(winter.subList(1, 3), chartSessionCandles(winter, "@MES", Timeframe.M1, true).first)
        assertEquals(summer.subList(1, 3), chartSessionCandles(summer, "CLZ6", Timeframe.M1, true).first)
        assertEquals(winter, chartSessionCandles(winter, "@MES", Timeframe.M1, false).first)
    }
    @Test fun hourBarsAreRebuiltFromMinutesAtSessionOpenAndEnd() {
        val bars = listOf(
            candle("2026-01-15T14:29:00Z", high = 99),
            candle("2026-01-15T14:30:00Z", open = 10, high = 12, low = 8, close = 11, volume = 3),
            candle("2026-01-15T14:31:00Z", open = 11, high = 15, low = 7, close = 14, volume = 4),
            candle("2026-01-15T15:30:00Z", open = 14, high = 16, low = 13, close = 15, volume = null),
            candle("2026-01-15T21:14:00Z", open = 15, high = 17, low = 14, close = 16, volume = 2),
            candle("2026-01-15T21:15:00Z", high = 99))
        val result = chartSessionCandles(bars, "@ES", Timeframe.ofMinutes(60), true).first
        assertEquals(3, result.size)
        assertEquals(candle("2026-01-15T14:30:00Z", 10, 15, 7, 14, 7), result[0])
        assertEquals(candle("2026-01-15T15:30:00Z", 14, 16, 13, 15, null), result[1])
        assertEquals(candle("2026-01-15T20:30:00Z", 15, 17, 14, 16, 2), result[2])
    }
    @Test fun incompleteFirstSessionIsNotPresentedAsComplete() {
        val bars = listOf(candle("2026-01-15T15:00:00Z"), candle("2026-01-16T14:30:00Z"))
        assertEquals(listOf(bars[1]), chartSessionCandles(bars, "@ES", Timeframe.ofMinutes(60), true).first)
    }
    @Test fun partialPageOmitsOnlyItsFirstIncompleteBucketAndRevisionsReplaceVolume() {
        val first = candle("2026-01-15T14:32:00Z")
        val next = candle("2026-01-15T14:35:00Z", volume = 3)
        val revision = next.copy(high = 20, close = 14, volume = 6)
        val tail = candle("2026-01-15T14:36:00Z", open = 14, high = 15, low = 12, close = 13, volume = 2)
        val partial = listOf(first, next, revision, tail)
        for (symbol in listOf("@YM", "MYMH7")) {
            val merged = next.copy(high = 20, close = 13, volume = 8)
            assertEquals(listOf(merged), aggregateRegularMinutes(symbol, Timeframe.M5, partial))
            val open = Instant.parse("2026-01-15T14:30:00Z").toEpochMilliseconds()
            assertEquals(listOf(first.copy(timeMs = open), merged),
                aggregateRegularMinutes(symbol, Timeframe.M5, partial, coverageStartMs = open))
        }
    }

    @Test fun shortenedLastBucketClosesAtSessionEndAndWeekendDataIsSupported() {
        val last = candle("2026-07-17T19:30:00Z")
        val weekend = candle("2026-07-18T13:30:00Z")
        assertEquals(listOf(last, weekend), chartSessionCandles(listOf(last, weekend), "@MYM", Timeframe.H1, true).first)
        assertEquals(Instant.parse("2026-07-17T20:15:00Z").toEpochMilliseconds(), regularBucketEnd(last.timeMs, Timeframe.H1))
    }

    @Test fun multipleSessionsAcrossDaylightSavingAndUnorderedHistory() {
        val bars = listOf(candle("2026-03-06T14:30:00Z"), candle("2026-03-06T21:14:00Z"),
            candle("2026-03-09T13:30:00Z"), candle("2026-03-09T20:14:00Z"), candle("2026-03-09T20:15:00Z"))
        assertEquals(bars.dropLast(1), chartSessionCandles(bars.reversed(), "@MES", Timeframe.M1, true).first)
    }
    @Test fun dailyRegularBarsAreBuiltFromTheSharedSessionForAnySymbol() {
        val bars = listOf(candle("2026-01-15T14:29:00Z", high = 99), candle("2026-01-15T14:30:00Z"),
            candle("2026-01-15T21:14:00Z"), candle("2026-01-15T21:15:00Z", high = 99))
        assertEquals(Timeframe.M1, chartSessionSource("@OTHER", Timeframe.D1, true))
        val daily = chartSessionCandles(bars, "@OTHER", Timeframe.D1, true).first
        assertEquals(1, daily.size)
        assertEquals(bars[1].timeMs, daily.single().timeMs)
        assertNotNull(chartSessionCandles(bars, "@OTHER", Timeframe.ofMinutes(3 * 1440), true).second)
    }
    @Test fun weeklyRegularSessionSkipsThanksgivingAndStopsAtFridaysEarlyClose() {
        val monday = candle("2026-11-23T14:30:00Z")
        val friday = candle("2026-11-27T14:30:00Z", high = 14)
        val bars = listOf(monday, candle("2026-11-26T14:30:00Z", high = 99), friday,
            candle("2026-11-27T18:14:00Z", high = 17, close = 16),
            candle("2026-11-27T18:15:00Z", high = 100), candle("2026-11-30T14:30:00Z"))
        assertEquals(Timeframe.M1, chartSessionSource("@MNQ", Timeframe.W1, true))
        assertEquals(Timeframe.W1, chartSessionSource("@MNQ", Timeframe.W1, false))
        val (weeks, notice) = chartSessionCandles(bars, "@MNQ", Timeframe.W1, true)
        assertNull(notice)
        assertEquals(listOf(candle("2026-11-23T00:00:00Z", high = 17, close = 16, volume = 6),
            candle("2026-11-30T00:00:00Z")), weeks)
        assertEquals(weeks, regularTradingWeeks("@MNQ", listOf(monday, bars[1],
            friday.copy(high = 17, close = 16, volume = 4), bars.last())))
    }
    @Test fun secondBarsAreBuiltWithinTheRegularSession() {
        val bars = listOf(candle("2026-07-15T13:29:59Z", high = 99), candle("2026-07-15T13:30:00Z", volume = 3),
            candle("2026-07-15T13:30:01Z", high = 15, volume = 4), candle("2026-07-15T13:30:05Z"))
        val result = chartSessionCandles(bars, "OTHER", Timeframe.ofSeconds(5), true).first
        assertEquals(2, result.size)
        assertEquals(bars[1].copy(high = 15, volume = 7), result[0])
        assertEquals(bars[3], result[1])
    }
    @Test fun minuteAndSecondSourcesSupportAnySymbol() {
        assertEquals(Timeframe.M1, chartSessionSource("@MES", Timeframe.ofMinutes(120), true))
        assertEquals(Timeframe.M1, chartSessionSource("@MES", Timeframe.D1, true))
        assertNull(chartSessionCandles(emptyList(), "@OTHER", Timeframe.M1, true).second)
        assertEquals(Timeframe.ofSeconds(1), chartSessionSource("@OTHER", Timeframe.ofSeconds(5), true))
        assertNull(chartSessionCandles(emptyList(), "@OTHER", Timeframe.ofSeconds(5), true).second)
        assertNull(chartSessionCandles(emptyList(), "@MES", Timeframe.D1, true).second)
    }
}
