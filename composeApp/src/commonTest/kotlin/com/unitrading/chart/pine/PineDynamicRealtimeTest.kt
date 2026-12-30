package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PineDynamicRealtimeTest {
    private val instrument = Instrument("TEST", "Test", "Stock", 0, tickValueMicrosPerLot = 1)
    private val fifteen = Timeframe.ofMinutes(15)
    private fun bar(minute: Int, price: Long = minute + 100L) =
        Candle(60_000L * minute, price, price, price, price, 1)
    private val minutes = List(10) { bar(it) }
    private val five = listOf(bar(0, 110), bar(5, 550))
    private val feeds = mapOf(Timeframe.M5 to five, fifteen to listOf(bar(0, 1500)))
    private val strict = mapOf(PINE_STRICT_REQUESTS_INPUT to "true")
    private fun compile(body: String) = compilePine("//@version=6\nindicator(\"dynamic\")\n" + body.trimIndent())
    private fun live(body: String, frame: Timeframe = Timeframe.M1, mode: Map<String, String> = strict) =
        PineRealtimeSession(compile(body), instrument, frame, 0, 0, mode)

    @Test fun optionalStrictCheckRejectsNewFrameBeforeSubscribing() {
        val body = """
            tf = barstate.isrealtime ? "15" : "5"
            plot(request.security(syminfo.tickerid, tf, close))
        """
        val normal = live(body, mode = emptyMap())
        val result = normal.update(minutes, true, false, PineSecurityContext(feeds, asOf = 541_000L))
        assertEquals(1500.0, assertNotNull(result).plots.single().values.last())

        val ctx = PineSecurityContext(mapOf(Timeframe.M5 to five), asOf = 541_000L)
        val failure = assertFailsWith<PineException> { live(body).update(minutes, true, false, ctx) }
        assertEquals(4, failure.line)
        assertTrue("历史柱" in failure.detail && "15" in failure.detail)
        assertEquals(setOf(Timeframe.M5), ctx.requested)
    }

    @Test fun strictCheckCoversNewExpressionsLocalShortcutsLowerFramesAndSyntheticPrices() {
        val cases = listOf(
            """
                x = request.security("", "5", close)
                plot(barstate.isrealtime ? request.security("", "5", open) : x)
            """,
            """
                plot(barstate.isrealtime ? request.security("", timeframe.period, close) : close)
            """,
            """
                symbol = barstate.isrealtime ? ticker.heikinashi(syminfo.tickerid) : syminfo.tickerid
                plot(request.security(symbol, "5", close))
            """,
        )
        for (body in cases) {
            val failure = assertFailsWith<PineException> {
                live(body).update(minutes, true, false, PineSecurityContext(feeds, asOf = 541_000L))
            }
            assertTrue("历史柱" in failure.detail)
        }
        val lower = live("""
            tf = barstate.isrealtime ? "1" : "5"
            plot(array.size(request.security_lower_tf("", tf, close)))
        """, Timeframe.M5)
        val ctx = PineSecurityContext(emptyMap(), asOf = 541_000L)
        assertFailsWith<PineException> { lower.update(five, true, false, ctx) }
        assertTrue(ctx.requested.isEmpty())
    }

    @Test fun warmedKeysSurviveUpdatesButDoNotLeakAfterReset() {
        val session = live("""
            tf = bar_index % 2 == 0 ? "5" : "15"
            plot(request.security("", tf, close))
        """)
        fun update(rows: List<Candle>, t: Long) = session.update(rows, true, false, PineSecurityContext(feeds, asOf = t))
        assertEquals(1500.0, assertNotNull(update(minutes, 541_000L)).plots.single().values.last())
        val revised = minutes.dropLast(1) + bar(9, 120)
        assertEquals(1500.0, assertNotNull(update(revised, 550_000L)).plots.single().values.last())
        assertEquals(550.0, assertNotNull(update(revised + bar(10), 601_000L)).plots.single().values.last())
        update(emptyList(), 602_000L)
        assertFailsWith<PineException> { update(listOf(bar(10)), 603_000L) }
    }

    @Test fun waitingForAnotherFeedCannotConsumeTheFirstTargetsVaripTick() {
        val session = live("""
            count() =>
                varip int visits = 0
                if barstate.isnew
                    visits := 0
                visits += 1
                visits
            x = request.security("", "5", count())
            y = close == 901 ? request.security("", "15", close) : 0
            plot(x + y)
        """, mode = emptyMap())
        val cache = PineTargetCache()
        fun update(price: Long, t: Long): Double {
            val rows = minutes.dropLast(1) + bar(9, price)
            val ctx = PineSecurityContext(mapOf(Timeframe.M5 to listOf(five.first(), bar(5, price))), asOf = t, targetCache = cache)
            return assertNotNull(session.update(rows, true, false, ctx)).plots.single().values.last()
        }
        assertEquals(1.0, update(900, 541_000L))
        val saved = cache.checkpointBytes
        assertTrue(saved > 0)
        assertFailsWith<PineSecurityPending> { update(901, 542_000L) }
        assertEquals(saved, cache.checkpointBytes)
        assertEquals(2.0, update(902, 543_000L))
    }

    @Test fun simultaneousAndExplicitClosesKeepTheOldPriceAndBothTickCounts() {
        for (implicit in listOf(false, true)) {
            val session = live("""
                count() =>
                    varip int visits = 0
                    if barstate.isnew
                        visits := 0
                    visits += 1
                    visits
                [p, n] = request.security("", "5", [close, count()])
                plot(p)
                plot(n)
                plot(count())
            """)
            val cache = PineTargetCache()
            fun update(chart: List<Candle>, feed: List<Candle>, time: Long, confirmed: Boolean = false): PineResult {
                val ctx = PineSecurityContext(mapOf(Timeframe.M5 to feed), asOf = time, targetCache = cache)
                return assertNotNull(session.update(chart, true, confirmed, ctx))
            }
            update(minutes, five, 541_000L)
            val second = update(minutes, listOf(five.first(), bar(5, 560)), 550_000L)
            assertEquals(listOf(560.0, 2.0, 2.0), second.plots.map { it.values.last() })
            val next = listOf(five.first(), bar(5, 660), bar(10, 900))
            if (!implicit) {
                val close = update(minutes, next, 600_000L, true)
                assertEquals(listOf(660.0, 3.0, 3.0), close.plots.map { it.values.last() })
            }
            val result = update(minutes + bar(10), next, 600_001L)
            assertEquals(listOf(660.0, 3.0, 3.0), result.plots.map { it.values[9] })
            assertEquals(listOf(900.0, 1.0, 1.0), result.plots.map { it.values.last() })
        }
    }

    @Test fun gapsOnPublishesAtTargetCloseWithoutAnOhlcvChange() {
        val session = live("""plot(request.security("", "5", close, gaps=barmerge.gaps_on))""", Timeframe.ofMinutes(3))
        val chart = List(4) { bar(it * 3) }
        val cache = PineTargetCache()
        fun tick(time: Long) = assertNotNull(session.update(chart, true, false,
            PineSecurityContext(feeds, asOf = time, targetCache = cache))).plots.single().values.last()
        assertTrue(tick(599_999L).isNaN())
        assertEquals(550.0, tick(600_000L))
        assertEquals(550.0, tick(600_001L))
    }
}
