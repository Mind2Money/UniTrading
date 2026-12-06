package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import com.unitrading.chart.pine.pineSecurityWindow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

class ReplayPineSecurityTest {
    private fun t(value: String) = Instant.parse(value).toEpochMilliseconds()

    @Test fun developingDayContainsOnlyRevealedMinutes() {
        val open = t("2026-03-08T22:00:00Z") // Sunday 17:00 Chicago after DST starts
        val previous = Candle(t("2026-03-06T00:00:00Z"), 90, 110, 80, 100, 100)
        val futureDaily = Candle(t("2026-03-09T00:00:00Z"), 100, 999, 1, 900, 900)
        val revealed = listOf(Candle(open, 100, 110, 95, 105, 5), Candle(open + 60_000, 105, 115, 103, 112, 7))
        val output = requireNotNull(replaySecurityDailyBars(listOf(previous, futureDaily), revealed, "@MES", open + 120_000))
        assertEquals(2, output.size)
        assertEquals(Candle(futureDaily.timeMs, 100, 115, 95, 112, 12), output.last())
        assertNull(replaySecurityDailyBars(listOf(previous, futureDaily), revealed.drop(1), "@MES", open + 120_000))
    }

    @Test fun cmeDailyWindowFollowsChicagoSummerAndWinterTime() {
        val summer = Candle(t("2026-03-09T00:00:00Z"), 1, 1, 1, 1)
        val winter = Candle(t("2026-11-02T00:00:00Z"), 1, 1, 1, 1)
        val a = pineSecurityWindow(summer, Timeframe.D1, "@MES", false, false)
        val b = pineSecurityWindow(winter, Timeframe.D1, "@MES", false, false)
        assertEquals(t("2026-03-08T22:00:00Z"), a.start); assertEquals(t("2026-03-09T21:00:00Z"), a.end)
        assertEquals(t("2026-11-01T23:00:00Z"), b.start); assertEquals(t("2026-11-02T22:00:00Z"), b.end)
    }
}
