package com.unitrading.tradovate

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import com.unitrading.broker.Candle
import kotlin.test.*

class ContinuousPriceMatcherTest {
    private fun maturity(id: Long, expiration: String) = Json.parseToJsonElement(
        """{"id":$id,"productId":400,"expirationDate":"$expiration"}""").jsonObject

    @Test fun choosesOnlyTheNearestThreeUnexpiredMonthsByExpiration() {
        val rows = listOf(maturity(4, "2027-06-20T00:00:00Z"), maturity(2, "2027-02-20T00:00:00Z"),
            maturity(5, "2026-10-20T00:00:00Z"), maturity(3, "2027-04-20T00:00:00Z"), maturity(1, "2026-12-20T00:00:00Z"))
        val now = timestamp("2026-11-25T00:00:00Z")!!
        assertEquals(listOf(1L, 2L, 3L), nearestThreeMaturities(rows, 400, now).map { it.long("id") })
    }

    @Test fun scopeIncludesIndicesOilMetalsAndCrypto() {
        for (root in listOf("GC", "MGC", "SI", "SIL", "SL", "CL", "MCL", "BTC", "MBT", "ES", "MES", "NQ", "MNQ", "YM", "MYM")) assertTrue(usesContinuousPriceMatching("@$root"))
        assertFalse(usesContinuousPriceMatching("MESZ6"))
    }

    @Test fun closedClosesNeedTheSameCompleteTradingDateAndUniquePrice() {
        val day = 20261127L
        val time = dailyBarTimestamp(day)
        fun bars(value: Long, t: Long = time) = listOf(Candle(t, value, value, value, value))
        val months = mapOf("MCLF7" to bars(8332), "MCLG7" to bars(8196), "MCLH7" to bars(8081))
        assertEquals("MCLF7", matchCompletedCloses(day, bars(8332), months))
        assertNull(matchCompletedCloses(day, bars(8332), months - "MCLF7" + ("MCLF7" to emptyList())))
        assertNull(matchCompletedCloses(day, bars(8332), months + ("MCLG7" to bars(8332))))
        assertNull(matchCompletedCloses(day, bars(8332, time - 86_400_000), months))
        assertNull(matchCompletedCloses(day, bars(8332), months + ("MCLF7" to bars(8332, time - 86_400_000))))
    }
}
