package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class PineWorkBudgetTest {
    private val instrument = Instrument("TEST", "Test", "Futures", 2, tickValueMicrosPerLot = 1)
    private fun bar(minute: Int, volume: Long = 1): Candle {
        val price = (minute + 1) * 100L
        return Candle(minute * 60_000L, price - 1, price, price - 1, price, volume)
    }
    private fun minutes(n: Int) = List(n) { bar(it) }
    private fun script(body: String) = compilePine("//@version=6\nindicator(\"Budget\", overlay=true)\n" + body.trimIndent())
    private fun runtime(body: String, chart: List<Candle>, frame: Timeframe, data: PineSecurityContext,
        budget: PineWorkBudget = PineWorkBudget(), poll: () -> Unit = {}) =
        PineRuntime(script(body), chart, instrument, frame, 0, 0, true, emptyMap(), poll, data, budget = budget)

    @Test fun denseArrayFlagScansPreserveBothDirectionsAndTheWorkBudget() {
        val body = """
            a = array.new_float(276, 10.0)
            n = array.size(a)
            ceiling = 10.0
            floorPrice = 10.0
            array.set(a, 20, na)
            array.set(a, 120, 11.0)
            array.set(a, 180, 9.0)
            int clean = 0
            for i = 0 to n - 2
                highOk = true
                lowOk = true
                for j = i + 1 to n - 1
                    if array.get(a, j) > ceiling
                        highOk := false
                for j = i + 1 to n - 1
                    if array.get(a, j) < floorPrice
                        lowOk := false
                clean += (highOk ? 1 : 0) + (lowOk ? 1 : 0)
            plot(clean)
        """
        val result = runtime(body, minutes(2), Timeframe.M1, PineSecurityContext(emptyMap())).run()
        assertEquals(listOf(250.0, 250.0), result.plots.single().values.toList())
        val limit = assertFailsWith<PineException> {
            runtime(body, minutes(2), Timeframe.M1, PineSecurityContext(emptyMap()), PineWorkBudget(limit = 5_000)).run()
        }
        assertEquals("脚本总计算量超过限制", limit.detail)
    }

    @Test fun flagScansKeepLoopValuesBoundsAndIndexErrors() {
        val result = runtime("""
            a = array.from(1, 2, 3, 4, 5, 6)
            level = 3
            seen = false
            finalHit = for j = 0 to 5
                if array.get(a, j) > level
                    seen := true
            missed = false
            for j = 0 to 5
                if array.get(a, j) > j
                    missed := true
            kept = true
            for j = 0 to 5
                if array.get(a, j) > level
                    kept := false
                else
                    kept := true
            plot((seen and finalHit and missed and not kept) ? 1 : 0)
        """, minutes(1), Timeframe.M1, PineSecurityContext(emptyMap())).run()
        assertEquals(1.0, result.plots.single().values.single())
        val outOfBounds = assertFailsWith<PineException> {
            runtime("""
                a = array.new_float(5, 1.0)
                level = 0.0
                seen = false
                for j = 0 to 5
                    if array.get(a, j) > level
                        seen := true
                plot(seen ? 1 : 0)
            """, minutes(1), Timeframe.M1, PineSecurityContext(emptyMap())).run()
        }
        assertTrue("索引" in outOfBounds.detail)
    }

    @Test fun denseHistoricalBarsFinishAllIterationsWithoutChangingTheInputDepth() {
        for (n in listOf(120, 240)) {
            val metrics = PineExecutionMetrics()
            val data = PineSecurityContext(mapOf(Timeframe.M1 to minutes(n * 2))).also { it.executionMetrics = metrics }
            val budget = PineWorkBudget()
            val app = runtime("""
                a = request.security_lower_tf("", "1", close)
                float total = 0
                for price in a
                    for j = 1 to 70
                        total += price
                plot(total)
            """, listOf(bar(0), bar(n)), Timeframe.ofMinutes(n), data, budget)
            app.step(0, historicalPineBar)
            assertEquals(n.toLong(), metrics.intrabarRows)
            assertTrue(budget.used > 25_000)
            app.step(1, PineBarState(last = true))
            val values = app.result().plots.single().values
            assertEquals(listOf((1..n).sum() * 70.0, (n + 1..n * 2).sum() * 70.0), values.toList())
            assertEquals(n * 2L, metrics.intrabarRows)
            assertEquals(setOf(Timeframe.M1), data.requested)
        }
    }

    @Test fun countOnlyRevealedRowsOnceAcrossColumnsAndRepeatedReads() {
        val metrics = PineExecutionMetrics()
        val feed = listOf(0, 2, 2, 4, 10, 11, 12, 13, 14).map { bar(it) }
        val data = PineSecurityContext(mapOf(Timeframe.M1 to feed), replay = true, asOf = 12 * 60_000L + 1)
            .also { it.executionMetrics = metrics }
        val r = runtime("""
            [a, b, c] = request.security_lower_tf("", "1", [close, close, high])
            fresh = request.security_lower_tf(syminfo.tickerid, "1", close, calc_bars_count=20000)
            if a.size() > 0
                a.set(0, -99)
            plot(b.size())
            plot(array.sum(b) + array.sum(c) + array.sum(fresh))
        """, listOf(bar(0), bar(5), bar(10)), Timeframe.M5, data).run()
        assertEquals(listOf(3.0, 0.0, 2.0), r.plots[0].values.toList())
        assertEquals(27.0, r.plots[1].values[0])
        assertEquals(69.0, r.plots[1].values[2])
        assertEquals(5L, metrics.intrabarRows)
    }

    @Test fun distinctFeedsCountSeparatelyAndDeeperReadsOnlyAddTheDifference() {
        val metrics = PineExecutionMetrics()
        val other = instrument.copy(symbol = "OTHER")
        val data = PineSecurityContext(mapOf(Timeframe.M1 to minutes(5_005), Timeframe.M5 to listOf(bar(0), bar(5))),
            instruments = listOf(other), crossFeeds = mapOf((other.symbol to Timeframe.M1) to minutes(3)))
            .also { it.executionMetrics = metrics }
        val r = runtime("""
            old = request.security_lower_tf("", "1", close)
            deep = request.security_lower_tf("", "1", close, calc_bars_count=20000)
            five = request.security_lower_tf("", "5", close)
            other = request.security_lower_tf("OTHER", "1", close)
            plot(old.size() + deep.size() + five.size() + other.size())
        """, listOf(bar(0), bar(60)), Timeframe.H1, data).run()
        assertEquals(listOf(120.0, 120.0), r.plots.single().values.toList())
        assertEquals(125L, metrics.intrabarRows)
    }

    @Test fun noExtraWorkForMissingInvalidOrSameFrameDataOrALaterEmptyBar() {
        val metrics = PineExecutionMetrics()
        val data = PineSecurityContext(mapOf(Timeframe.M1 to minutes(60))).also { it.executionMetrics = metrics }
        val budget = PineWorkBudget()
        val app = runtime("""
            a = request.security_lower_tf("", "1", close)
            b = request.security_lower_tf("", "60", close)
            c = request.security_lower_tf("", "240", close, ignore_invalid_timeframe=true)
            if bar_index == 1
                while true
                    x = 1
            plot(a.size() + b.size())
        """, listOf(bar(0), bar(60), bar(120)), Timeframe.H1, data, budget)
        app.step(0, historicalPineBar)
        val before = budget.used
        val failure = assertFailsWith<PineException> { app.step(1, historicalPineBar) }
        assertTrue("单根" in failure.detail)
        assertEquals(25_000L, budget.used - before)
        assertEquals(60L, metrics.intrabarRows)
    }

    @Test fun repeatedRequestsCannotKeepALoopAlive() {
        val metrics = PineExecutionMetrics()
        val data = PineSecurityContext(mapOf(Timeframe.M1 to minutes(5))).also { it.executionMetrics = metrics }
        val budget = PineWorkBudget()
        val error = assertFailsWith<PineException> {
            runtime("""
                while true
                    a = request.security_lower_tf("", "1", close)
                plot(close)
            """, listOf(bar(0), bar(5)), Timeframe.M5, data, budget).run()
        }
        assertTrue("单根" in error.detail, error.detail)
        assertEquals(5L, metrics.intrabarRows)
        assertTrue(budget.used in 26_500..26_700)
    }

    @Test fun veryDenseFeedsCannotExceedTheAbsolutePerBarCap() {
        val feed = List(3600) { bar(0).copy(timeMs = it * 1_000L) }
        val data = PineSecurityContext(mapOf(Timeframe.ofSeconds(1) to feed))
        val budget = PineWorkBudget()
        val error = assertFailsWith<PineException> {
            runtime("""
                a = request.security_lower_tf("", "1S", close)
                while true
                    x = 1
                plot(a.size())
            """, listOf(bar(0), bar(60)), Timeframe.H1, data, budget).run()
        }
        assertTrue("单根" in error.detail)
        assertTrue(budget.used in MAX_PINE_BAR_WORK.toLong()..MAX_PINE_BAR_WORK + 50_000L)
    }

    @Test fun nestedTargetExpressionsAndChartBarsShareTheSameTotal() {
        val metrics = PineExecutionMetrics()
        val data = PineSecurityContext(mapOf(Timeframe.M1 to minutes(240))).also { it.executionMetrics = metrics }
        val error = assertFailsWith<PineException> {
            runtime("""
                a = request.security_lower_tf("", "1", close * 2 + 3)
                plot(array.sum(a))
            """, listOf(bar(0), bar(120)), Timeframe.ofMinutes(120), data, PineWorkBudget(limit = 120)).run()
        }
        assertEquals("脚本总计算量超过限制", error.detail)
        assertTrue(metrics.targetBars in 1L..239L)
        assertEquals(1L, metrics.chartBars)
        val plain = assertFailsWith<PineException> {
            runtime("plot(close + 1)", minutes(50), Timeframe.M1, PineSecurityContext(emptyMap()), PineWorkBudget(limit = 70)).run()
        }
        assertEquals(error.detail, plain.detail)
    }

    @Test fun elapsedTimeAndCancellationStopWorkEvenAfterReceivingIntrabars() {
        val body = """
            a = request.security_lower_tf("", "1", close)
            while true
                x = 1
            plot(a.size())
        """
        val clock = TestTimeSource()
        for (cancel in listOf(false, true)) {
            val metrics = PineExecutionMetrics()
            val data = PineSecurityContext(mapOf(Timeframe.M1 to minutes(60))).also { it.executionMetrics = metrics }
            val budget = PineWorkBudget(timeout = 1.seconds, clock = clock)
            val app = runtime(body, listOf(bar(0), bar(60)), Timeframe.H1, data, budget) {
                if (metrics.intrabarRows > 0) {
                    if (cancel) throw CancellationException("stop")
                    clock += 2.seconds
                }
            }
            if (cancel) assertFailsWith<CancellationException> { app.run() }
            else assertEquals("脚本计算超时", assertFailsWith<PineException> { app.run() }.detail)
            assertTrue(budget.used < 2_000)
        }
    }

    @Test fun updatesResetDeadlineAndTotalWithoutLosingCommittedState() {
        val clock = TestTimeSource()
        val budget = PineWorkBudget(limit = 100, timeout = 1.seconds, clock = clock)
        val session = PineRealtimeSession(script("""
            var float total = 0
            total += close
            plot(total)
        """), instrument, Timeframe.M1, 0, 0, emptyMap(), budget = budget)
        repeat(40) { tick ->
            clock += 2.seconds
            val open = bar(1).copy(close = 200L + tick * 100L)
            val r = assertNotNull(session.update(listOf(bar(0), open), realtime = true, lastConfirmed = false))
            assertEquals(3.0 + tick, r.plots.single().values.last())
            assertTrue(budget.used in 1..100)
        }
    }

    @Test fun redundantSettersStillRunTheirArgumentsAndPreserveCopiesAndReadBack() {
        val metrics = PineExecutionMetrics()
        val data = PineSecurityContext(emptyMap()).also { it.executionMetrics = metrics }
        val r = runtime("""
            var visits = array.new_int(1, 0)
            same() =>
                visits.set(0, visits.get(0) + 1)
                10.0
            l = line.new(0, 10, 1, 20)
            copy = line.copy(l)
            b = box.new(0, 20, 1, 10)
            t = label.new(1, 10, "A")
            for i = 1 to 10
                line.set_y1(l, same())
                line.set_xy2(l, 1, 20)
                box.set_top(b, 20)
                label.set_text(t, "A")
            line.set_y1(l, 12)
            line.set_y1(l, 12)
            plot(visits.first() + l.get_y1() + copy.get_y1() + b.get_top())
        """, listOf(bar(0)), Timeframe.M1, data).run()
        assertEquals(52.0, r.plots.single().values.single())
        assertEquals(4, r.drawings.size)
        assertEquals(1L, metrics.drawingUpdates)
        assertEquals(41L, metrics.unchangedDrawings)
    }

    @Test fun footprintCountsAcceptedLowerBarsOnlyAndSharesThemWithArrayRequests() {
        for (alsoArray in listOf(false, true)) {
            val metrics = PineExecutionMetrics()
            val data = PineSecurityContext(mapOf(Timeframe.M1 to minutes(10))).also { it.executionMetrics = metrics }
            val request = if (alsoArray) "n = request.security_lower_tf(\"\", \"1\", close)" else ""
            val r = runtime("""
                f = request.footprint(100)
                $request
                plot(f.total_volume())
            """, listOf(bar(0, 5), bar(5, 6)), Timeframe.M5, data).run()
            assertEquals(5.0, r.plots.single().values.first())
            assertTrue(r.plots.single().values.last().isNaN())
            assertEquals(if (alsoArray) 10L else 5L, metrics.intrabarRows)
        }
    }

    @Test fun occasionalHistoryRebuildCompletesAndRaisesTheSameSignal() {
        val budget = PineWorkBudget()
        val app = runtime("""
            var total = 0
            if bar_index % 12 == 0
                counts = array.new_int(64, 0)
                for row = 0 to 59
                    for col = 0 to 63
                        counts.set(col, counts.get(col) + 1)
                total += array.sum(counts)
            plot(total)
            alertcondition(total > nz(total[1]), "rebuilt", "rebuilt")
        """, minutes(50), Timeframe.M1, PineSecurityContext(emptyMap()), budget)
        val out = app.run()
        for (i in 0..49) {
            assertEquals(3840.0 * (1 + i / 12), out.plots.single().values[i])
            assertEquals(i % 12 == 0, out.alerts.single().values[i])
        }
        assertTrue(budget.used > 5 * 25_000)
    }

    @Test fun aCheckedLoopAllowanceIsNeverCarriedIntoTheNextBarOrItsFork() {
        val budget = PineWorkBudget()
        val bars = minutes(3)
        val app = runtime("""
            if bar_index == 0
                total = 0
                for i = 1 to 9000
                    total += 1
            else
                while true
                    x = 1
            plot(close)
        """, bars, Timeframe.M1, PineSecurityContext(emptyMap()), budget)
        app.step(0, historicalPineBar)
        assertTrue(budget.used > 25_000L)
        val fork = app.checkpoint(bars)
        for (instance in listOf(app, fork)) {
            val before = budget.used
            val error = assertFailsWith<PineException> { instance.step(1, historicalPineBar) }
            assertTrue("单根" in error.detail)
            assertEquals(25_000L, budget.used - before)
        }
    }

    @Test fun countedBurstsCannotHideUnboundedOrSustainedWork() {
        fun run(body: String, n: Int = 3, budget: PineWorkBudget = PineWorkBudget()) =
            runtime(body, minutes(n), Timeframe.M1, PineSecurityContext(emptyMap()), budget).run()
        val repeated = """
            total = 0
            for i = 1 to 9000
                total += 1
            plot(total)
        """
        assertEquals(9000.0, run(repeated).plots.single().values.last())
        assertTrue("单根" in assertFailsWith<PineException> { run(repeated, 80) }.detail)
        val absolute = PineWorkBudget()
        assertTrue("单根" in assertFailsWith<PineException> {
            run(repeated.replace("9000", "900000"), budget = absolute)
        }.detail)
        assertTrue(absolute.used in 499_990L..500_000L)
        assertEquals("脚本总计算量超过限制", assertFailsWith<PineException> {
            run(repeated, budget = PineWorkBudget(limit = 30_000))
        }.detail)
    }
}
