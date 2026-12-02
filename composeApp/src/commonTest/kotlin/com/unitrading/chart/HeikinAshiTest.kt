package com.unitrading.chart

import com.unitrading.broker.Candle
import kotlin.test.Test
import kotlin.test.assertEquals

class HeikinAshiTest {
    @Test fun derivesBarsAndRecalculatesAfterLiveReplacementOrOlderHistory() {
        val first = Candle(1, 100, 120, 90, 110, 5)
        val second = Candle(2, 110, 130, 100, 120, 7)
        val cache = HeikinAshiCache()
        assertEquals(listOf(Candle(1, 105, 120, 90, 105, 5), Candle(2, 105, 130, 100, 115, 7)),
            cache.update(listOf(first, second)).toList())
        val revised = second.copy(high = 150, close = 140)
        assertEquals(Candle(2, 105, 150, 100, 125, 7), cache.update(listOf(first, revised)).last())
        val earlier = Candle(0, 80, 100, 70, 90)
        val withEarlier = cache.update(listOf(earlier, first, revised)).toList()
        val fresh = HeikinAshiCache().update(listOf(earlier, first, revised)).toList()
        assertEquals(fresh, withEarlier)
        assertEquals(first, listOf(first, revised).first(), "market prices must remain unchanged")
    }
}
