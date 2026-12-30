package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PineLowerIncrementalTest {
    private val instrument = Instrument("TEST", "Test", "Stock", 2, tickValueMicrosPerLot = 1)
    private fun candle(i: Int): Candle {
        val price = 10_000L + i % 173
        return Candle(60_000L * i, price, price + 3, price - 2, price + 1, i.toLong() + 10)
    }
    private fun bars(size: Int) = List(size, ::candle)
    private fun chart(rows: List<Candle>) = rows.filterIndexed { index, _ -> index % 5 == 0 }
    private fun revise(rows: List<Candle>, i: Int = rows.lastIndex) =
        rows.toMutableList().also { it[i] = it[i].copy(close = it[i].close + 1, high = it[i].high + 2) }

    private val prices = """
        [o,h,l,c,v] = request.security_lower_tf("", "1", [open, high, low, close, volume])
        plot(o.first() + h.max() + l.min() + c.last() + v.sum())
    """

    private inner class Live(body: String, val cache: PineTargetCache = PineTargetCache()) {
        val script = compilePine("//@version=6\nindicator(\"intrabar\")\n" + body.trimIndent())
        val session = PineRealtimeSession(script, instrument, Timeframe.M5, 0, 0, emptyMap())

        fun check(rows: List<Candle>, parents: List<Candle>, now: Long, expectedChart: Int, expectedTarget: Int,
            closed: Boolean = false, replay: Boolean = false) {
            val metrics = PineExecutionMetrics()
            fun context(store: PineTargetCache?) = PineSecurityContext(mapOf(Timeframe.M1 to rows),
                asOf = now, replay = replay, targetCache = store)
            val actual = assertNotNull(session.update(parents, !replay, closed, context(cache).also { it.executionMetrics = metrics }))
            val reference = runPine(script, parents, instrument, Timeframe.M5, 0, 0, closed, security = context(null))
            assertEquals(reference.plots.size, actual.plots.size)
            for (i in reference.plots.indices) assertContentEquals(reference.plots[i].values, actual.plots[i].values)
            assertEquals(expectedChart.toLong(), metrics.chartBars)
            assertEquals(expectedTarget.toLong(), metrics.targetBars)
        }
    }

    @Test fun sharedPagesSurviveTheOldWeightedCellBoundary() {
        for (n in listOf(3428, 3429, 5000)) {
            val live = Live(prices)
            val rows = PineBarSnapshot(bars(n))
            val parents = chart(rows)
            val t = rows.last().timeMs
            live.check(rows, parents, t + 1000, parents.size, n)
            assertTrue(live.cache.checkpointBytes in 1..8L * 1024 * 1024)
            // The clock alone is not a quote. A parent-only quote should hit the cached data.
            live.check(rows, parents, t + 2000, 0, 0)
            val changed = revise(parents)
            live.check(rows, changed, t + 3000, 1, 0)
            assertEquals(1L, live.cache.hits)
            live.check(PineBarSnapshot(revise(rows), rows), changed, t + 4000, 1, 1)
            assertEquals(2L, live.cache.misses)
            live.cache.clear()
            assertEquals(0L, live.cache.checkpointBytes)
        }
    }

    @Test fun appendWithinParentAndMutableColumnsAreIsolated() {
        val live = Live("""
            [a,b,t] = request.security_lower_tf("", "1", [close, close, time])
            prior = b[1]
            if a.size() > 0
                a.set(0, -7)
            plot(a.sum() + b.sum() + t.size())
            plot(na(prior) ? -1 : prior.last())
        """)
        val rows = bars(259)
        val parents = chart(rows)
        live.check(rows, parents, rows.last().timeMs + 1, parents.size, rows.size)
        val next = rows + candle(259)
        val t = next.last().timeMs
        live.check(next, parents, t + 1, 1, 1)
        live.check(revise(next), parents, t + 2, 1, 1)
        // A full hit must still hand out fresh, independent column arrays.
        live.check(revise(next), revise(parents), t + 3, 1, 0)
        live.check(revise(next), parents, t + 60_000, parents.size, next.size, closed = true)
    }

    @Test fun lateOrRepairedBarsAndMovingRequestLimitsRebuild() {
        val live = Live("""plot(array.sum(request.security_lower_tf("", "1", close)))""")
        val rows = bars(138)
        val parents = chart(rows)
        val t = rows.last().timeMs
        live.check(rows, parents, t + 10, parents.size, rows.size)
        live.check(revise(rows), parents, t + 20, 1, 1)
        live.check(rows, parents, t + 5, parents.size, rows.size)
        val repaired = revise(rows, 124)
        live.check(repaired, parents, t + 30, parents.size, rows.size)
        // A rewind must not reveal a developing child or reuse the later live snapshot.
        live.check(repaired, parents, t - 60_000, parents.size, 136, closed = true, replay = true)

        val limited = Live("""plot(array.size(request.security_lower_tf("", "1", close, calc_bars_count=8)))""")
        limited.check(rows, parents, t + 10, parents.size, 8)
        limited.check(rows + candle(138), parents, t + 60_001, parents.size, 8)
    }

    @Test fun statefulExpressionsStayOnTheFullPathAndTinyBudgetsRetainNoPages() {
        val rows = bars(129)
        val parents = chart(rows)
        val t = rows.last().timeMs
        for (expression in listOf("ta.ema(close, 3)", "close[1]", "bar_index")) {
            val live = Live("""plot(array.last(request.security_lower_tf("", "1", $expression)))""")
            live.check(rows, parents, t + 1, parents.size, rows.size)
            live.check(revise(rows), parents, t + 2, parents.size, rows.size)
        }
        val tiny = Live(prices, PineTargetCache(1))
        tiny.check(rows, parents, t + 1, parents.size, rows.size)
        tiny.check(revise(rows), parents, t + 2, 1, rows.size)
        assertEquals(0L, tiny.cache.checkpointBytes)
    }

    @Test fun clockOnlyChangesPreserveObservableParentStateAndDetectRewinds() {
        val rows = bars(129)
        val parents = chart(rows)
        val t = rows.last().timeMs
        val live = Live("""
            a = request.security_lower_tf(syminfo.tickerid, "1", close)
            varip int count = 0
            if barstate.isnew
                count := 0
            count += 1
            plot(count)
            plot(barstate.isnew ? a.size() : -a.size())
        """)
        fun tick(clock: Long, expected: Int): List<Double> {
            val metrics = PineExecutionMetrics()
            val ctx = PineSecurityContext(mapOf(Timeframe.M1 to rows), asOf = t + clock, targetCache = live.cache)
            ctx.executionMetrics = metrics
            val result = assertNotNull(live.session.update(parents, true, false, ctx))
            assertEquals(expected.toLong(), metrics.chartBars)
            return result.plots.map { it.values.last() }
        }
        assertEquals(listOf(1.0, 4.0), tick(1, parents.size))
        assertEquals(listOf(2.0, -4.0), tick(1001, 1))
        assertEquals(listOf(3.0, -4.0), tick(2001, 1))

        val pure = Live(prices)
        pure.check(rows, parents, t + 1, parents.size, rows.size)
        pure.check(rows, parents, t + 3000, 0, 0)
        pure.check(rows, parents, t + 1500, parents.size, 0)
    }

    @Test fun dynamicTimeframesAndPreviouslyHiddenRowsAreNotSkipped() {
        val rows = bars(129)
        val parents = chart(rows)
        val t = rows.last().timeMs
        val dynamic = Live("""
            period = bar_index >= 0 ? "1" : "2"
            plot(array.size(request.security_lower_tf("", period, close)))
        """)
        dynamic.check(rows, parents, t + 1, parents.size, rows.size)
        dynamic.check(revise(rows), parents, t + 2, parents.size, rows.size)
        val fixed = Live("""plot(array.size(request.security_lower_tf("", "1", close)))""")
        fixed.check(rows, parents, t - 1000, parents.size, rows.size)
        fixed.check(rows, parents, t + 1000, parents.size, 0)
    }
}
