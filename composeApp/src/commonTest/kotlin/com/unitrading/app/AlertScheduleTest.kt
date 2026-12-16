package com.unitrading.app

import com.unitrading.broker.Timeframe
import kotlinx.serialization.json.Json
import kotlin.test.*
import kotlin.time.Instant

class AlertScheduleTest {
    private fun ms(utc: String) = Instant.parse(utc).toEpochMilliseconds()
    private val rule = AlertRule("id", "test", "MNQ", 2, 25, Timeframe.M1, "High", AlertCondition.UP, 2660000)
    private val ny = AlertSchedule()
    private fun AlertSchedule.containsUtc(utc: String): Boolean = ms(utc).let { it in currentOrNext(it) }

    @Test fun sameNewYorkClockTracksBothSeasonalOffsetsAndNextWeekday() {
        assertFalse(ny.containsUtc("2026-03-06T14:29:59.999Z"))
        assertTrue(ny.containsUtc("2026-03-06T14:30:00Z"))
        assertTrue(ny.containsUtc("2026-03-06T20:59:59.999Z"))
        assertFalse(ny.containsUtc("2026-03-06T21:00:00Z"))
        assertEquals(ms("2026-03-09T13:30:00Z"), ny.currentOrNext(ms("2026-03-07T15:00:00Z")).start)
        assertTrue(ny.containsUtc("2026-03-09T13:30:00Z"))
        assertFalse(ny.containsUtc("2026-03-09T20:00:00Z"))
        assertFalse(ny.containsUtc("2026-11-02T13:30:00Z"))
        assertTrue(ny.containsUtc("2026-11-02T14:30:00Z"))
        assertTrue(ny.copy(zone = ChartTimeZone.UTC_MINUS_5).containsUtc("2026-07-06T20:00:00Z"))
        assertFalse(ny.containsUtc("2026-07-06T20:00:00Z"))
    }

    @Test fun overnightBelongsToStartDayEvenWhenMonthChanges() {
        val friday = AlertSchedule(ChartTimeZone.SHANGHAI, setOf(5), 22 * 60, 2 * 60)
        assertTrue(friday.containsUtc("2026-07-31T14:00:00Z"))
        assertTrue(friday.containsUtc("2026-07-31T17:59:59Z"))
        assertFalse(friday.containsUtc("2026-07-31T18:00:00Z"))
        assertFalse(friday.containsUtc("2026-08-01T15:00:00Z"))
        assertFalse(friday.containsUtc("2026-07-30T17:00:00Z"))
    }

    @Test fun springGapSkipsMissingWindowsAndAutumnUsesOneBoundary() {
        val sunday = AlertSchedule(ChartTimeZone.NEW_YORK, setOf(7), 135, 165)
        assertEquals(ms("2026-03-15T06:15:00Z"), sunday.currentOrNext(ms("2026-03-08T06:00:00Z")).start)
        assertFalse(sunday.containsUtc("2026-03-08T07:30:00Z"))
        assertTrue(sunday.copy(endMinute = 195).containsUtc("2026-03-08T07:00:00Z"))
        val fall = sunday.copy(startMinute = 75, endMinute = 105)
        assertTrue(fall.containsUtc("2026-11-01T05:30:00Z"))
        assertFalse(fall.containsUtc("2026-11-01T06:30:00Z"))
        val night = AlertSchedule(ChartTimeZone.CHICAGO, setOf(6), 22 * 60, 4 * 60)
        fun hours(utc: String) = night.currentOrNext(ms(utc)).let { (it.end - it.start) / 3_600_000L }
        assertEquals(5L, hours("2026-03-08T05:00:00Z"))
        assertEquals(7L, hours("2026-11-01T05:00:00Z"))
    }

    @Test fun fullDaysDoNotResetAtAdjacentMidnights() {
        val week = AlertSchedule(ChartTimeZone.UTC, alertWeekdays, 0, 1440)
        val window = week.currentOrNext(ms("2026-12-16T09:00:00Z"))
        assertEquals(ms("2026-12-14T00:00:00Z"), window.start)
        assertEquals(ms("2026-12-19T00:00:00Z"), window.end)
        assertEquals(window, week.currentOrNext(ms("2026-12-14T10:00:00Z")))
        assertFalse(week.containsUtc("2026-12-20T00:00:00Z"))
        assertTrue(week.copy(days = alertEveryDay).containsUtc("2026-12-20T00:00:00Z"))
    }

    @Test fun invalidTimesAndEmptyDaysAreRejected() {
        for (value in listOf("9:30", "09:30", "09：30", "930", "0930")) assertEquals(570, alertMinute(value))
        for (value in listOf("9", "09:", "99:00", "23:60", "24:01", "-1:30", "1:2:3", "12:3")) assertNull(alertMinute(value))
        assertEquals("24:00", clockText(checkNotNull(alertMinute("24:00"))))
        for (invalid in listOf(ny.copy(days = emptySet()), ny.copy(days = setOf(0)), ny.copy(startMinute = 1440),
            ny.copy(endMinute = -1), ny.copy(endMinute = ny.startMinute)))
            assertNotNull(rule.copy(schedule = invalid).validation())
    }

    @Test fun oldRulesRemainUnrestrictedAndColdTemplatesRetainOnlyTheSettings() {
        val encoded = Json.encodeToString(rule)
        assertFalse("schedule" in encoded)
        assertTrue(Json.decodeFromString<AlertRule>(encoded).monitoring(ms("2026-12-20T03:00:00Z")))
        val timed = rule.copy(schedule = ny)
        val saturday = ms("2026-12-19T18:00:00Z")
        assertTrue(timed.active(saturday))
        assertFalse(timed.monitoring(saturday))
        assertFalse(timed.canFire(AlertSample(saturday, 2660100, AlertBounds(2660000.0), saturday)))
        assertNull(AlertWatchdog().check(saturday, listOf(timed), mapOf(rule.id to "指标暂不可用"), emptyMap()))
        val restored = Json.decodeFromString<AlertRule>(Json.encodeToString(timed))
        assertEquals(ny, restored.fresh().schedule)
        assertFalse("cached" in Json.encodeToString(restored))
    }
}
