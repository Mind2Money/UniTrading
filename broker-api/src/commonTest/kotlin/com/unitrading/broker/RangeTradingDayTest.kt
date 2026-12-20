package com.unitrading.broker

import kotlinx.coroutines.test.runTest
import kotlin.test.*

class RangeTradingDayTest {
    private val day = CmeElectronicSession(100_000L, 2_000_000L)
    private fun bar(i: Int) = RangeCandle("id:$i", day.openMs + (i / 3) * 1_000L, 8, 9, 7, 9)
    private val next = listOf(bar(6_000))

    @Test fun manyPagesKeepAllBrokerKeysIncludingSameMillisecond() = runTest {
        val data = List(5_500, ::bar)
        val ends = mutableListOf<Long>()
        val result = readRangeTradingDay(next, day, 2_000) { start, end ->
            assertEquals(day.openMs, start)
            assertTrue(end < day.closeMs)
            ends += end
            data.filter { it.timeMs in start..end }.takeLast(2_000)
        }
        assertEquals(data, result)
        assertEquals(3, ends.size)
        assertTrue(ends.zipWithNext().all { (a,b) -> a > b })
    }

    @Test fun partialDayMustConfirmAnchorBeforePublishing() = runTest {
        val data = List(30, ::bar)
        val edge = data.drop(19).take(2)
        assertEquals(data.take(19), readRangeTradingDay(edge, day, 30) { _,end -> data.filter { it.timeMs <= end } })
        assertNull(readRangeTradingDay(edge, day, 30) { _,_ -> data.take(18) })
        assertNull(readRangeTradingDay(edge, day, 30) { _,_ -> listOf(bar(0), bar(19).copy(volume=1)) })
        assertNull(readRangeTradingDay(edge, day, 30) { _,_ -> listOf(bar(4),bar(4),bar(19)) })
        assertNull(readRangeTradingDay(edge, day, 30) { _,_ -> emptyList() })
        assertEquals(emptyList(), readRangeTradingDay(next, day, 30) { _,_ -> emptyList() })
    }

    @Test fun stuckSecondAndBrokenPageCannotSkipAnInterval() = runTest {
        var calls = 0
        assertNull(readRangeTradingDay(next, day, 3) { _,_ -> calls++; listOf(bar(3),bar(4),bar(5)) })
        assertEquals(2, calls)
        assertNull(readRangeTradingDay(next, day, 20) { _,_ -> listOf(bar(6_000)) })
        assertNull(readRangeTradingDay(next, day, 20) { _,_ -> listOf(bar(4),bar(1)) })
        assertNull(readRangeTradingDay(next, day, 20) { _,_ -> null })
    }
}
