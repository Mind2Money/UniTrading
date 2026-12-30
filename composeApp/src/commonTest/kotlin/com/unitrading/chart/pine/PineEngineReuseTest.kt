package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.ui.ChartPlatform
import kotlinx.coroutines.Job
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PineEngineReuseTest {
    private val symbol = Instrument("REUSE", "Test", "Test", 2, tickValueMicrosPerLot = 1)
    private fun candle(i: Int, price: Long = 100L + i) = Candle(60_000L * i, price, price, price, price, 1)
    private val chart = List(18) { candle(it) }
    private val five = List(4) { candle(it * 5) }
    private fun compile(body: String) = compilePine("//@version=6\nindicator(\"reuse\")\n${body.trimIndent()}")
    private fun session(code: PineScript) = PineRealtimeSession(code, symbol, Timeframe.M1, 0, 0, emptyMap())
    private fun context(rows: List<Candle>, clock: Long, cache: PineTargetCache? = null) =
        PineSecurityContext(mapOf(Timeframe.M5 to rows), asOf = clock, targetCache = cache).also {
            it.executionMetrics = PineExecutionMetrics()
        }

    @Test fun delayedSitesIgnoreOnlyCurrentPricesAndRepairClosedHistory() {
        val code = compile("""
            delayed() =>
                var float v = na
                v := high[1] + low[1]
                v
            plot(request.security("", "5", delayed(), lookahead=barmerge.lookahead_on))
        """)
        val live = session(code)
        val cache = PineTargetCache.forChart(false)
        val clock = chart.last().timeMs + 500
        live.update(chart, true, false, context(five, clock, cache))
        val changed = five.dropLast(1) + candle(15, 900)
        val next = context(changed, clock + 1, cache)
        val tick = assertNotNull(live.update(chart, true, false, next))
        assertEquals(1L, next.executionMetrics?.chartBars)
        assertEquals(0L, next.executionMetrics?.targetBars)
        assertEquals(1L, cache.delayedHits)
        val repaired = changed.toMutableList().also { it[2] = candle(10, 700) }
        val after = context(repaired, clock + 2, cache)
        val fixed = assertNotNull(live.update(chart, true, false, after))
        val fresh = assertNotNull(session(code).update(chart, true, false, context(repaired, clock + 2)))
        assertEquals(chart.size.toLong(), after.executionMetrics?.chartBars)
        assertNotEquals(tick.plots.single().values.last(), fixed.plots.single().values.last())
        assertContentEquals(fresh.plots.single().values, fixed.plots.single().values)
    }

    @Test fun oneUnsafeSiteOrDynamicOffsetInvalidatesTheFrame() {
        for (expr in listOf("high", "close[0]", "ta.atr(2)", "close[close > 3 ? 0 : 1]")) {
            val code = compile("""
                plot(request.security("", "5", close[1], lookahead=barmerge.lookahead_on))
                plot(request.security("", "5", $expr, lookahead=barmerge.lookahead_on))
            """)
            val live = session(code)
            val cache = PineTargetCache.forChart(false)
            live.update(chart, true, false, context(five, 1_020_100, cache))
            val changed = five.dropLast(1) + candle(15, 900)
            val next = context(changed, 1_020_200, cache)
            val actual = assertNotNull(live.update(chart, true, false, next))
            val expected = assertNotNull(session(code).update(chart, true, false, context(changed, 1_020_200)))
            assertEquals(chart.size.toLong(), next.executionMetrics?.chartBars, expr)
            assertContentEquals(expected.plots.last().values, actual.plots.last().values)
        }
    }

    @Test fun deterministicFunctionOnlyExecutesOpenTargetRow() {
        val code = compile("""
            f(float src, int n = 3) =>
                var float v = 0.0
                v := nz(v[1]) + ta.ema(src, n)
                v
            plot(request.security("", "5", f(n=2, src=close)))
        """)
        val cache = PineTargetCache.forChart(false)
        repeat(4) { i ->
            val rows = five.dropLast(1) + candle(15, 120L + i)
            val ctx = context(rows, 1_020_000L + i, cache)
            val result = runPine(code, chart, symbol, Timeframe.M1, security = ctx)
            val ref = runPine(code, chart, symbol, Timeframe.M1, security = context(rows, 1_020_000L + i))
            assertContentEquals(ref.plots.single().values, result.plots.single().values)
            assertEquals(if (i == 0) 4L else 1L, ctx.executionMetrics?.targetBars)
        }
    }

    @Test fun independentWorkersShareOnlyIdenticalImmutableRows() {
        val code = compile("""plot(request.security("", "5", hlc3))""")
        fun run(rows: List<Candle>): Pair<Long, Double> {
            val ctx = context(rows, 1_020_001, PineTargetCache.forChart(false))
            val result = runPine(code, chart, symbol, Timeframe.M1, security = ctx)
            return ctx.executionMetrics!!.sharedHits to result.plots.single().values.last()
        }
        val first = run(five)
        val second = run(five.toList())
        assertEquals(first.second, second.second)
        assertEquals(1L, second.first)
        assertEquals(0L, run(five.toMutableList().also { it[1] = candle(5, 1000) }).first)
    }

    @Test fun sameSizeRepairUsesBoundedPrefixAndEarlierChangesRebuild() {
        val code = compile("plot(ta.ema(close, 17))")
        val bars = List(840) { candle(it) }
        for (replay in listOf(false, true)) {
            val live = session(code)
            for (i in listOf(839, 800, 160)) {
                val data = bars.toMutableList().also { it[i] = candle(i, 7777) }
                val ctx = PineSecurityContext(emptyMap(), replay = replay, asOf = data.last().timeMs + 60_000)
                ctx.executionMetrics = PineExecutionMetrics()
                val actual = assertNotNull(live.update(data, false, true, ctx))
                val expected = runPine(code, data, symbol, Timeframe.M1)
                assertContentEquals(expected.plots.single().values, actual.plots.single().values)
                assertEquals(if (i == 800) 128L else 840L, ctx.executionMetrics?.chartBars)
            }
        }
    }

    @Test fun arraySliceAndMapWritesArePrivateToEachFork() {
        val code = compile("""
            var a = array.new_float(128, 1.0)
            var b = array.slice(a, 1, 3)
            var m = map.new<int, float>()
            if barstate.isfirst
                m.put(1, 10.0)
            if barstate.isrealtime
                b.set(0, a.get(1) + close)
                m.put(1, m.get(1) + close)
            plot(a.get(1) + m.get(1))
        """)
        val session = session(code)
        for (price in listOf(200L, 300L, 400L)) {
            val ctx = context(emptyList(), 1_020_000L + price)
            val actual = assertNotNull(session.update(chart.dropLast(1) + candle(17, price), true, false, ctx))
            assertEquals(11.0 + price / 50.0, actual.plots.single().values.last())
            assertTrue(ctx.executionMetrics!!.sharedArrayElements >= 128)
        }
    }

    @Test fun chartCacheHoldsThirteenSitesAndReleasesExpandedLeases() {
        val workers = PineWorkers(8, ChartPlatform.DESKTOP)
        val jobs = List(5) { Job() }
        val caches = jobs.map { workers.chartCache(false, true, it) }
        val code = compile((1..13).joinToString("\n") { """plot(request.security("", "5", close[1] + $it))""" })
        fun fill(cache: PineTargetCache): Int {
            runPine(code, chart, symbol, Timeframe.M1, security = context(five, 1_020_000, cache))
            assertTrue(cache.estimatedBytes in 1..56L * 1024 * 1024)
            return cache.size
        }
        assertEquals(13, fill(caches.first()))
        assertEquals(8, fill(caches.last()))
        jobs.first().cancel()
        val owner = Job()
        assertEquals(13, fill(workers.chartCache(false, true, owner)))
        owner.cancel()
        jobs.forEach { it.cancel() }
    }

    @Test fun calendarCacheInvalidatesOnCorrectionsAndNeverLeaksLiveRowsIntoReplay() {
        val code = compile("""
            plot(request.security("", "W", high, lookahead=barmerge.lookahead_on))
            plot(request.security("", "M", high, lookahead=barmerge.lookahead_on))
        """)
        val days = List(90) { i -> candle(i).copy(timeMs = 1_704_067_200_000L + 86_400_000L * i) }
        val base = days.takeLast(14)
        val cache = PineTargetCache.forChart(false)
        fun check(rows: List<Candle>, replay: Boolean = false): PineExecutionMetrics {
            fun ctx(store: PineTargetCache?) = PineSecurityContext(mapOf(Timeframe.D1 to rows),
                replay = replay, asOf = days[if (replay) 82 else 89].timeMs + 30_000, targetCache = store)
            val context = ctx(cache).also { it.executionMetrics = PineExecutionMetrics() }
            val actual = runPine(code, base, symbol, Timeframe.M1, security = context)
            val expected = runPine(code, base, symbol, Timeframe.M1, security = ctx(null))
            expected.plots.indices.forEach { assertContentEquals(expected.plots[it].values, actual.plots[it].values) }
            return context.executionMetrics!!
        }
        check(days)
        val duplicate = check(days.toList())
        assertEquals(0L, duplicate.targetBars)
        assertEquals(2L, duplicate.sharedHits)
        val changed = days.toMutableList().also { it[80] = it[80].copy(high = 10000) }
        assertTrue(check(changed).targetBars > 0)
        assertEquals(0L, check(changed, replay = true).sharedHits)
    }

    @Test fun drawingSettersAndDeletionDoNotMutateOlderSnapshots() {
        val code = compile("""
            var line l = line.new(0, close, 1, close)
            var label text = label.new(0, close, "start")
            if barstate.islast
                l.set_xy2(bar_index, close)
                if close > 5
                    text.delete()
                else
                    text.set_text("visible")
        """)
        val live = session(code)
        fun update(price: Long) = assertNotNull(live.update(chart.dropLast(1) + candle(17, price), true, false))
        val original = update(200)
        val saved = original.drawings.toList()
        assertEquals(2, saved.size)
        val hidden = update(600)
        assertEquals(1, hidden.drawings.size)
        assertEquals(saved, original.drawings)
        assertEquals(saved, update(200).drawings)
        assertEquals(1, hidden.drawings.size)
    }

    @Test fun functionBindingPreservesLocalBooleanHistoryAndOptionalArguments() {
        val code = compile("""
            compare(bool enabled, string tag = "up") =>
                enabled[1] and tag[1] == "up" ? 1 : 0
            plot(compare(bar_index % 2 == 0))
            plot(compare(tag="down", enabled=true))
        """)
        val actual = runPine(code, chart, symbol, Timeframe.M1)
        assertContentEquals(DoubleArray(chart.size) { (it % 2).toDouble() }, actual.plots[0].values)
        assertContentEquals(DoubleArray(chart.size), actual.plots[1].values)
    }
}
