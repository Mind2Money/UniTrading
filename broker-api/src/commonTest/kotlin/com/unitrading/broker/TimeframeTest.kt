package com.unitrading.broker

import kotlin.test.*

class TimeframeTest {
    @Test fun labelsFollowSecondMinuteHourDayUnits() {
        assertEquals("1秒", Timeframe.ofSeconds(1).label)
        assertEquals("30秒", Timeframe.ofSeconds(30).label)
        assertEquals("90秒", Timeframe.ofSeconds(90).label, "not a whole number of minutes, so it stays in seconds")
        assertEquals("1分钟", Timeframe.M1.label)
        assertEquals("45分钟", Timeframe.ofMinutes(45).label)
        assertEquals("90分钟", Timeframe.ofMinutes(90).label)
        assertEquals("1小时", Timeframe.H1.label)
        assertEquals("4小时", Timeframe.ofMinutes(240).label)
        assertEquals("1天", Timeframe.D1.label)
        assertEquals("1周", Timeframe.W1.label)
        assertEquals("10080", Timeframe.W1.id)
        assertEquals(Timeframe.of(7, Timeframe.DAY), Timeframe.W1)
        assertTrue(Timeframe.W1 in Timeframe.presets)
        assertEquals("3天", Timeframe.ofMinutes(3 * 1440).label)
    }

    @Test fun weeklyBarsUseMondayTradeDatesAndReplaceDailyRevisionsAcrossNewYear() {
        val day = Timeframe.D1.millis
        val mon = kotlinx.datetime.LocalDate(2026, 12, 28).toEpochDays() * day
        fun bar(i: Int, p: Long, size: Long?) = Candle(mon + i * day, p, p + 5, p - 3, p + 1, size)
        val rows = listOf(bar(0, 30, 2), bar(1, 100, 99), bar(1, 35, 3), bar(3, 25, 4), bar(7, 20, 1))
        assertEquals(mon, tradingWeekStart(mon + 6 * day))
        assertEquals(mon - 7 * day, tradingWeekStart(mon - 1))
        assertEquals(listOf(Candle(mon, 30, 40, 22, 26, 9), bar(7, 20, 1)), aggregateTradingWeeks(rows))
        assertEquals(listOf(bar(7, 20, 1)), aggregateTradingWeeks(rows.drop(1)))
        assertEquals(2, aggregateTradingWeeks(rows.drop(1), mon).size)
        assertNull(aggregateTradingWeeks(listOf(bar(0, 10, Long.MAX_VALUE), bar(1, 15, 2))).single().volume)
        assertNull(aggregateTradingWeeks(listOf(bar(0, 10, 2), bar(1, 15, null))).single().volume)
    }

    @Test fun weeklyCacheDoesNotCertifyMissingDaysOrPersistThisWeek() {
        val d = Timeframe.D1.millis
        val m = kotlinx.datetime.LocalDate(2026, 11, 23).toEpochDays() * d
        val rows = listOf(0, 1, 2, 4, 7).map { Candle(m + it * d, 50, 60, 40, 54, 10) }
        val empty = CachedCandleHistory()
        val gap = CachedCandleHistory(rows, listOf(CandleHistorySpan(m, m + 2*d), CandleHistorySpan(m + 3*d, m + 8*d)))
        assertEquals(empty, cachedTradingWeeks(gap, empty, m + 9*d))
        val daily = CachedCandleHistory(rows, listOf(CandleHistorySpan(m, m + 8*d)))
        assertEquals(empty, cachedTradingWeeks(daily, empty, m + 4*d))
        assertEquals(CachedCandleHistory(listOf(rows.first().copy(volume = 40)), listOf(CandleHistorySpan(m, m + 7*d))),
            cachedTradingWeeks(daily, empty, m + 9*d))
    }
    @Test fun nextMondaySessionCanStartBeforeTheWeekendWithoutHidingThursdaysClose() {
        val d = Timeframe.D1.millis
        val h = Timeframe.H1.millis
        val thu = kotlinx.datetime.LocalDate(2026, 6, 18)
        val mon = kotlinx.datetime.LocalDate(2026, 6, 22)
        val week = mon.toEpochDays() * d - 7 * d
        val close = thu.toEpochDays() * d + 21 * h
        val schedule = CmeSchedule(listOf(
            CmeTradeDate(thu, listOf(CmeElectronicSession(close - 23 * h, close))),
            CmeTradeDate(mon, listOf(CmeElectronicSession(close + h, close + 20 * h),
                CmeElectronicSession(close + 73 * h, close + 96 * h)))
        ))
        val bars = CachedCandleHistory((0..3).map { Candle(week + it * d, 50, 60, 40, 54, 10) },
            listOf(CandleHistorySpan(week, week + 4 * d)))
        val previous = CmeTradingCalendars.snapshots.value
        try {
            CmeTradingCalendars.install(CmeSnapshot("test", mapOf("MNQ" to schedule)))
            fun cached(at: Long) = cachedTradingWeeks(bars, CachedCandleHistory(), at, "@MNQ").candles
            assertTrue(cached(close - 1).isEmpty())
            assertEquals(listOf(Candle(week, 50, 60, 40, 54, 40)), cached(close))
            assertEquals(cached(close), cached(close + 2 * h))
        } finally {
            CmeTradingCalendars.install(previous)
        }
    }

    @Test fun presetsAreSortedDistinctAndContainTheDefaultFavorites() {
        assertEquals(Timeframe.presets.sortedBy { it.seconds }, Timeframe.presets)
        assertEquals(Timeframe.presets.distinct(), Timeframe.presets)
        assertTrue(Timeframe.defaultFavorites.all { it in Timeframe.presets })
        assertTrue(Timeframe.presets.any { it.isSeconds } && Timeframe.presets.any { !it.isSeconds && it.seconds < Timeframe.HOUR } &&
            Timeframe.presets.any { it.seconds in Timeframe.HOUR until Timeframe.DAY } && Timeframe.presets.any { it.isDaily })
    }
    @Test fun customIntervalsAreBoundedAndEqualByLength() {
        assertEquals(Timeframe.ofMinutes(420), Timeframe.of(7, Timeframe.HOUR))
        assertEquals(Timeframe.ofMinutes(2 * 1440), Timeframe.of(2, Timeframe.DAY))
        assertEquals(Timeframe.M5, Timeframe.of(5, Timeframe.MINUTE))
        assertEquals(Timeframe.ofSeconds(45), Timeframe.of(45, 1))
        assertEquals(Timeframe.M5, Timeframe.ofSeconds(300), "five minutes however they were entered")
        assertNull(Timeframe.of(0, 1))
        assertNull(Timeframe.of(-5, Timeframe.HOUR))
        assertNull(Timeframe.of(400, Timeframe.DAY))
        assertNull(Timeframe.of(Int.MAX_VALUE, Timeframe.MINUTE))
        assertFailsWith<IllegalArgumentException> { Timeframe.ofMinutes(0) }
        assertFailsWith<IllegalArgumentException> { Timeframe.ofSeconds(0) }
        assertFailsWith<IllegalArgumentException> { Timeframe.ofMinutes(Int.MAX_VALUE) }
        assertFailsWith<IllegalArgumentException> { Timeframe.ofSeconds(Timeframe.MAX_SECONDS + 1) }
    }
    @Test fun spansAndKindsFollowTheLength() {
        assertEquals(5_000L, Timeframe.ofSeconds(5).millis)
        assertEquals(300_000L, Timeframe.M5.millis)
        assertTrue(Timeframe.ofSeconds(5).isSeconds && Timeframe.ofSeconds(90).isSeconds)
        assertFalse(Timeframe.M1.isSeconds || Timeframe.ofSeconds(120).isSeconds || Timeframe.D1.isSeconds)
        assertTrue(Timeframe.D1.isDaily && Timeframe.ofMinutes(3 * 1440).isDaily)
        assertFalse(Timeframe.H1.isDaily || Timeframe.ofMinutes(1500).isDaily, "25 hours are not whole days")
    }
    @Test fun wholeMinuteIntervalsKeepTheNameTheyHadBeforeSecondsExisted() {
        assertEquals("5", Timeframe.M5.id)
        assertEquals("240", Timeframe.ofMinutes(240).id)
        assertEquals("1440", Timeframe.D1.id)
        assertEquals("30s", Timeframe.ofSeconds(30).id)
        assertEquals("90s", Timeframe.ofSeconds(90).id)
        assertEquals(Timeframe.presets.size, Timeframe.presets.map { it.id }.distinct().size)
    }
}
