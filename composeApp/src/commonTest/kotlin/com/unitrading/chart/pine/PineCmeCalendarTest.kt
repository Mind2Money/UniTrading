package com.unitrading.chart.pine

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Instant

class PineCmeCalendarTest {
    // Synthetic dates exercise the schema only. The bundled schedule is checked against the IQFeed archive separately.
    private val fixture = listOf(
        "schema|1", "revision|test.2", "updated|2026-12-09", "source|https://example.invalid/calendar",
        "ES,MES|ETH|America/Chicago|2026-07-06|2026-07-03|2026-07-02T17:00|2026-07-06T16:00|2026-07-05T17:00/2026-07-06T13:00",
        "ES|RTH|America/Chicago|2026-07-06|2026-07-03|2026-07-03T08:30|2026-07-06T15:15|2026-07-06T08:30/2026-07-06T12:00",
        "ES|ETH|America/Chicago|2027-07-06|2027-07-05|2027-07-04T17:00|2027-07-06T16:00|2027-07-05T17:00/2027-07-06T13:00",
    ).joinToString("\n").replace('|', '\t')

    @Test fun aNewRevisionCanSupplyDifferentProductsSessionsAndYears() {
        val data = PineCmeCalendar.parse(fixture)
        assertEquals("test.2", data.revision)
        assertEquals(LocalDate(2026, 12, 9), data.updated)
        val electronic = assertNotNull(data.schedule("ES", false))
        val regular = assertNotNull(data.schedule("ES", true))
        assertEquals(Instant.parse("2026-07-06T18:00:00Z").toEpochMilliseconds(), electronic.date(LocalDate(2026, 7, 6))?.daily?.end)
        assertEquals(Instant.parse("2026-07-06T17:00:00Z").toEpochMilliseconds(), regular.date(LocalDate(2026, 7, 6))?.daily?.end)
        assertEquals(setOf(LocalDate(2026, 7, 3), LocalDate(2027, 7, 5)), electronic.skippedDates)
        val halt = Instant.parse("2026-07-03T18:00:00Z").toEpochMilliseconds()
        assertNotNull(electronic.affectedAt(halt))
        assertNull(electronic.electronicSessionAt(halt))
        assertNull(data.schedule("MES", true))
        assertNull(data.schedule("MNQ", false))
        assertEquals(pineCmeSchedule("MESZ6")?.date(LocalDate(2026, 11, 27))?.daily,
            assertNotNull(pineCmeSchedule("@MES")).date(LocalDate(2026, 11, 27))?.daily)
    }

    @Test fun invalidAndOverlappingRevisionsAreRejected() {
        assertFailsWith<IllegalArgumentException> { PineCmeCalendar.parse(fixture.replaceFirst("\tETH\t", "\tunknown\t")) }
        assertFailsWith<IllegalArgumentException> { PineCmeCalendar.parse(fixture + "\n" + fixture.lines()[4]) }
    }
}
