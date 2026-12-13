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

    @Test fun repeatedUserPagesReachBeyondResidentLimitAndAcrossYears() = runTest {
        for ((root,minutes,pages) in listOf(
            Triple("ES",5,30),Triple("NQ",5,17),Triple("ES",15,12),Triple("ES",60,9),
            Triple("ES",240,6),Triple("ES",720,6),Triple("ES",1440,6)
        )) {
            val frame = Timeframe.ofMinutes(minutes)
            val symbol = root+"1!"
            val broker = UnifiedFuturesTest().reportedChart(this,frame,root)
            val recent = broker.history(symbol,frame)
            assertEquals(2500,recent.size)
            val version = broker.seriesVersion(symbol)
            val pager = DesktopOlderHistory(broker,symbol,frame,false,backgroundScope,useCache = false)
            pager.retainDisplaced(recent)
            val cut = midnight("2026-09-14") - if (frame.isDaily) 0 else 7200000L
            var before = recent.first().timeMs
            var total = 0
            repeat(pages) {
                val start = before - (frame.millis * 3000L).coerceIn(day,180*day)
                val expected = (start until before step frame.millis).filter { available(it,frame) }
                pager.request(before)
                advanceTimeBy(95000)
                assertNull(pager.notice,"$symbol $minutes page $it")
                val page = pager.older.takeWhile { it.timeMs < before }
                assertEquals(expected.size,page.size,"$symbol $minutes page $it")
                assertEquals(expected,page.map { bar -> bar.timeMs })
                for (bar in page) {
                    val price = if (bar.timeMs < cut) 150000000L else 155000000L
                    assertEquals(price,bar.open)
                    assertEquals(price+2000000,bar.high)
                    assertEquals(price-2000000,bar.low)
                    assertEquals(price+1000000,bar.close)
                    assertEquals(10L,bar.volume)
                }
                total += page.size
                assertTrue(page.first().timeMs < before)
                before = page.first().timeMs
                assertEquals(before,pager.displayed(recent).first().timeMs)
                assertEquals(version,broker.seriesVersion(symbol))
                assertNull(broker.instruments.first { inst -> inst.symbol == symbol }.executionSymbol)
                assertTrue(pager.older.size <= 50000)
                if (it == pages-1) {
                    val original = broker.historicalRange(symbol,frame,start,page.last().timeMs+1)
                    assertEquals(0,original.requestStatistics?.requests)
                    assertEquals(page,original.candles)
                }
            }
            if (minutes == 5 && root == "ES") {
                assertTrue(total>50000 && pager.detached)
                assertEquals(50000,pager.displayed(recent).size)
                pager.recent()
                assertEquals(recent,pager.displayed(recent))
            }
            if (minutes >= 60) assertTrue(before < midnight("2024-01-01"))
            if (frame.isDaily) assertTrue(before < midnight("2016-01-01"))
            if (root == "NQ") assertTrue(before < cut)
            println("DEEP $symbol $minutes pages=$pages added=$total earliest=$before")
            pager.dispose()
            broker.disconnect()
        }
    }
}
