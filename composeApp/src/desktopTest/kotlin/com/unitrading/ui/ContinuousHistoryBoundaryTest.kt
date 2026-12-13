package com.unitrading.ui

import com.unitrading.broker.Timeframe
import com.unitrading.tradovate.UnifiedFuturesTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.test.*
import kotlin.time.Instant

/** Exercise the actual desktop loader and broker. Expected timestamps are independent of cache contents. */
@OptIn(ExperimentalCoroutinesApi::class)
class ContinuousHistoryBoundaryTest {
    private val day = 86_400_000L
    private fun midnight(date: String) = Instant.parse(date + "T00:00:00Z").toEpochMilliseconds()
    private val holidays = setOf(midnight("2026-09-07"), midnight("2026-11-26"))
    private val winter = midnight("2026-11-01")

    private fun available(time: Long, frame: Timeframe): Boolean {
        val shift = if (frame.isDaily) 0L else if (time >= winter) 3600000L else 7200000L
        val label = (time + shift) / day * day
        return time + shift - label < 23 * 3600000L && label !in holidays &&
            Instant.fromEpochMilliseconds(label).toLocalDateTime(TimeZone.UTC).dayOfWeek.ordinal < 5
    }

    @Test fun oneDragLoadsTheOriginalWindowAfterTheReportedWeekend() = runTest {
        for (frame in listOf(Timeframe.M1,Timeframe.H1,Timeframe.D1)) {
            val broker = UnifiedFuturesTest().reportedChart(this, frame)
            val recent = broker.history("ES1!", frame)
            assertEquals(2500, recent.size, frame.id.toString())
            val cut = midnight("2026-09-14") - if (frame.isDaily) 0L else 7200000L
            if (frame != Timeframe.M1) {
                assertTrue(recent.first().timeMs < cut)
                assertTrue(recent.last().timeMs >= cut)
            }
            val pager = DesktopOlderHistory(broker, "ES1!", frame, false, backgroundScope)
            val before = recent.first().timeMs
            val start = before - (frame.millis * 3000L).coerceIn(day, 180 * day)
            val expected = (start until before step frame.millis).filter { available(it,frame) }
            pager.request(before)
            // cachedHistory dispatches disk work to Default, outside the virtual clock.
            for (i in 1..500) {
                advanceTimeBy(100)
                if (pager.notice?.startsWith("正在读取") != true) break
                withContext(Dispatchers.Default) { delay(5) }
            }
            assertNull(pager.notice)
            assertEquals(expected, pager.older.map { it.timeMs }, frame.id.toString())
            val joined = pager.displayed(recent)
            assertEquals(recent.size + expected.size, joined.size)
            assertEquals(recent, joined.takeLast(recent.size))
            for (bar in joined) {
                val open = if (bar.timeMs < cut || frame.isDaily) 150000000L else 155000000L
                assertEquals(open, bar.open)
                assertEquals(open + 2000000, bar.high)
                assertEquals(open - 2000000, bar.low)
                assertEquals(open + 1000000, bar.close)
            }
            println("DRAG frame=${frame.id} recent=${recent.size} before=$before from=$start expected=${expected.size} added=${pager.older.size} total=${joined.size}")
            pager.dispose()
            broker.disconnect()
        }
    }
}
