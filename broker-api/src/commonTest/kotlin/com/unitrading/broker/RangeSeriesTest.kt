package com.unitrading.broker

import kotlin.test.*

class RangeSeriesTest {
    private fun bar(key: String, time: Long, close: Long = 101) = RangeCandle(key, time, 100, 102, 99, close)

    @Test fun distinctBarsAtTheSameTimeAreNotMergedAndUpdatesReplaceOnlyTheirOwnKey() {
        val book = RangeCandleBook()
        assertTrue(book.replace(listOf(bar("a", 1000), bar("b", 1000))))
        assertTrue(book.update(listOf(bar("b", 1000, 102), bar("c", 1000))))
        assertEquals(listOf("a", "b", "c"), book.candles.map { it.key })
        assertEquals(listOf(101L, 102L, 101L), book.candles.map { it.close })
    }

    @Test fun malformedAndOutOfOrderUpdatesCannotCorruptAnExistingBook() {
        val book = RangeCandleBook(2)
        assertTrue(book.replace(listOf(bar("a", 1000), bar("b", 2000))))
        val before = book.candles
        assertFalse(book.update(listOf(bar("c", 1500))))
        assertFalse(book.update(listOf(bar("b", 2000, 103))))
        assertFalse(book.update(listOf(bar("c", 3000), bar("c", 3000))))
        assertFalse(book.replace(listOf(bar("a", 2000), bar("b", 1000))))
        assertEquals(before, book.candles)
        assertTrue(book.update(listOf(bar("c", 3000))))
        assertEquals(listOf("b", "c"), book.candles.map { it.key })
    }

    @Test fun closingOneDuplicateTabKeepsSubscriptionAndDifferentRangesStayIndependent() {
        val mes4 = RangeSeries("MESZ6", 4)
        val mes8 = RangeSeries("MESZ6", 8)
        val mnq4 = RangeSeries("MNQZ6", 4)
        assertEquals(RangeSubscriptionChange(setOf(mnq4), emptySet()),
            rangeSubscriptionChange(listOf(mes4, mes4, mes8), listOf(mes4, mes8, mnq4)))
        assertEquals(RangeSubscriptionChange(emptySet(), setOf(mes8)),
            rangeSubscriptionChange(listOf(mes4, mes4, mes8), listOf(mes4)))
        assertFailsWith<IllegalArgumentException> { RangeSeries("MESZ6", 0) }
    }
}
