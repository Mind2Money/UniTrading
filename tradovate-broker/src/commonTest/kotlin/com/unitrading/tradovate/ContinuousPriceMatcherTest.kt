package com.unitrading.tradovate

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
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

    private fun bar(at: Long, close: Long) = Candle(at, close, close, close, close)

    @Test fun usesOnlyTwoCompletedFiveMinuteBarsAtTheSameTimes() {
        val now = timestamp("2026-12-01T15:13:00Z")!!
        val window = continuousCloseWindow(now, rollover = false)
        assertEquals(Timeframe.M5, window.frame)
        assertEquals(listOf("15:00", "15:05"), window.times.map { kotlin.time.Instant.fromEpochMilliseconds(it).toString().substring(11, 16) })
        val (first, second) = window.times
        val reference = listOf(bar(first, 100), bar(second, 101), bar(window.end, 199))
        val dated = mapOf(
            "MGCZ6" to listOf(bar(first, 100), bar(second, 101), bar(window.end, 200)),
            "MGCG7" to listOf(bar(first - window.frame.millis, 100), bar(first, 99), bar(second, 101)),
        )
        assertEquals(ContinuousCloseMatch("MGCZ6", false), matchContinuousCloses(window, reference, dated))
        assertNull(matchContinuousCloses(window, reference.drop(1), dated).month)
    }

    @Test fun incompleteOrEqualCandidatesDoNotCreateAUniqueMatch() {
        val window = continuousCloseWindow(timestamp("2026-12-01T15:13:00Z")!!, rollover = false)
        val reference = window.times.mapIndexed { i, time -> bar(time, 100 + i.toLong()) }
        val ambiguous = mapOf("MGCZ6" to reference, "MGCG7" to reference)
        assertNull(matchContinuousCloses(window, reference, ambiguous).month)
        assertNull(matchContinuousCloses(window, reference, ambiguous + ("MGCG7" to emptyList())).month)
        assertEquals("MGCZ6", matchContinuousCloses(window, reference,
            ambiguous + ("MGCG7" to listOf(bar(window.start, 99)))).month)
    }

    @Test fun eitherClosedFiveMinuteBarCanIdentifyTheOnlyMatchingMonth() {
        val window = continuousCloseWindow(timestamp("2026-12-01T15:13:00Z")!!, rollover = false)
        val reference = window.times.mapIndexed { index, time -> bar(time, 100 + index.toLong()) }
        for (matchedIndex in reference.indices) {
            val dated = mapOf(
                "MESZ6" to reference.mapIndexed { index, candle ->
                    if (index == matchedIndex) candle else bar(candle.timeMs, 97)
                },
                "MESH7" to window.times.map { bar(it, 96) },
            )
            val match = ContinuousCloseMatch("MESZ6", false)
            assertEquals(match, matchContinuousCloses(window, reference, dated, previousMonth = "MESZ6"))
            assertEquals(match, matchContinuousCloses(window, listOf(reference[matchedIndex]), dated))
            assertNull(matchContinuousCloses(window, listOf(reference[matchedIndex]),
                dated + ("MESH7" to emptyList())).month)
        }
    }

    @Test fun conflictingFiveMinuteClosesFlagRolloverAndRequireThreeOfFiveMatches() {
        val now = timestamp("2026-12-01T15:13:00Z")!!
        val five = continuousCloseWindow(now, rollover = false)
        val (first, second) = five.times
        val reference = listOf(bar(first, 100), bar(second, 101))
        val crossed = mapOf("MGCZ6" to listOf(bar(first, 100), bar(second, 99)),
            "MGCG7" to listOf(bar(first, 105), bar(second, 101)))
        assertEquals(ContinuousCloseMatch(null, true), matchContinuousCloses(five, reference, crossed))
        assertEquals(ContinuousCloseMatch(null, true), matchContinuousCloses(five, reference,
            crossed + ("MGCJ7" to listOf(bar(first, 108), bar(second, 101)))))
        val rollover = continuousCloseWindow(now, rollover = true)
        assertEquals(Timeframe.M5, rollover.frame)
        assertEquals(5, rollover.times.size)
        assertEquals(3, rollover.requiredCloses)
        val new = rollover.times.mapIndexed { i, time -> bar(time, 105 + i.toLong()) }
        val old = rollover.times.map { bar(it, 100) }
        val threeOfFive = listOf(old.first()) + new.takeLast(3) + bar(rollover.end, 200)
        assertEquals("MGCG7", matchContinuousCloses(rollover, new,
            mapOf("MGCZ6" to emptyList(), "MGCG7" to threeOfFive, "MGCJ7" to old)).month)
        assertNull(matchContinuousCloses(rollover, new,
            mapOf("MGCG7" to threeOfFive, "MGCJ7" to new.take(3))).month)
        assertNull(matchContinuousCloses(rollover, new.take(2), mapOf("MGCG7" to new)).month)
        assertNull(matchContinuousCloses(rollover, new, mapOf("MGCG7" to new.takeLast(2))).month)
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
