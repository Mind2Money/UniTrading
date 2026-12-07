package com.unitrading.ui

import com.unitrading.app.ChartTimeZone
import com.unitrading.broker.Timeframe
import com.unitrading.chart.parseChartTime
import kotlinx.datetime.LocalDate
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReplayDateRangeTest {
    @Test fun endDateIncludesTheWholeDayAndDailyBarsUseTradingDates() {
        val range = assertNotNull(replayDateRange("2026-01-01", "2026-11-24", ChartTimeZone.SHANGHAI))
        assertEquals(parseChartTime("2026-01-01 00:00", "Asia/Shanghai"), range.start)
        assertEquals(parseChartTime("2026-11-25 00:00", "Asia/Shanghai"), range.end)
        assertEquals(parseChartTime("2026-01-01 00:00", "UTC"), range.forFrame(Timeframe.D1).first)
        assertEquals(parseChartTime("2026-11-25 00:00", "UTC"), range.forFrame(Timeframe.D1).second)
    }

    @Test fun invalidOrReversedDatesAreRejected() {
        assertNull(replayDateRange("2026-02-30", "2026-03-01", ChartTimeZone.UTC))
        assertNull(replayDateRange("2026-12-01", "2026-11-01", ChartTimeZone.UTC))
    }

    @Test fun startMinuteUsesTheSelectedZoneOnTheReplayDate() {
        val summer = assertNotNull(replayDateRange("2026-07-06", "2026-07-06", ChartTimeZone.CHICAGO, 9 * 60 + 30))
        val winter = assertNotNull(replayDateRange("2026-12-07", "2026-12-07", ChartTimeZone.CHICAGO, 9 * 60 + 30))
        val fixed = assertNotNull(replayDateRange("2026-07-06", "2026-07-06", ChartTimeZone.UTC_PLUS_5, 9 * 60 + 30))
        assertEquals(parseChartTime("2026-07-06 14:30", "UTC"), summer.start)
        assertEquals(parseChartTime("2026-12-07 15:30", "UTC"), winter.start)
        assertEquals(parseChartTime("2026-07-06 04:30", "UTC"), fixed.start)
        assertEquals(parseChartTime("2026-07-07 05:00", "UTC"), summer.end)
        assertEquals(parseChartTime("2026-07-06 00:00", "UTC"), summer.dailyStart)
    }

    @Test fun invalidAndAmbiguousLocalStartMinutesAreRejected() {
        assertNull(replayDateRange("2026-03-08", "2026-03-08", ChartTimeZone.CHICAGO, 2 * 60 + 30))
        assertNull(replayDateRange("2026-11-01", "2026-11-01", ChartTimeZone.CHICAGO, 1 * 60 + 30))
        assertNull(replayDateRange("2026-07-06", "2026-07-06", ChartTimeZone.UTC, 24 * 60))
    }

    @Test fun randomReplayDatesAlwaysAdvanceWithinTheFullCalendarBounds() {
        val limit = LocalDate(2008, 1, 2)..LocalDate(2026, 12, 3)
        val random = Random(30)
        repeat(500) {
            val dates = assertNotNull(randomReplayDates(limit, random))
            assertTrue(dates.start < dates.endInclusive)
            assertTrue(dates.start in limit && dates.endInclusive in limit)
        }
        val twoDays = LocalDate(2024, 2, 29)..LocalDate(2024, 3, 1)
        assertEquals(twoDays, randomReplayDates(twoDays, random))
        assertNull(randomReplayDates(twoDays.start..twoDays.start, random))
    }

    @Test fun warmupKeepsUpToThreeCalendarMonthsAndStopsAtTheFirstArchiveMinute() {
        val start = LocalDate(2025, 7, 1)
        val zone = ChartTimeZone.SHANGHAI
        val old = assertNotNull(parseChartTime("2008-08-01 08:00", zone.zoneId))
        val short = assertNotNull(parseChartTime("2025-06-20 08:00", zone.zoneId))
        val onStart = assertNotNull(parseChartTime("2025-07-01 08:00", zone.zoneId))
        assertEquals(parseChartTime("2025-04-01 00:00", zone.zoneId), replayHistoryStart(start, zone, old))
        assertEquals(short, replayHistoryStart(start, zone, short))
        assertEquals(onStart, replayHistoryStart(start, zone, onStart))
    }
}
