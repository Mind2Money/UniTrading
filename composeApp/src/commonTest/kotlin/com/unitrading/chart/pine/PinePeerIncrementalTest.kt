package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PinePeerIncrementalTest {
    private val main = Instrument("TEST", "Chart", "Futures", 2, tickValueMicrosPerLot = 1)
    private val one = main.copy(symbol = "AUX")
    private val two = main.copy(symbol = "ALT")
    private val chart = List(75) { i ->
        val price = 1_000L + i * 79L % 127L
        Candle(i * 60_000L, price, price + 100, price - 100, price, i + 10L)
    }
    private val start = chart.last().timeMs
    private fun feed(price: Long) = chart.dropLast(1) + chart.last().copy(close = price, high = maxOf(1300L, price))
    private fun code(text: String) = compilePine("//@version=6\nindicator(\"peers\")\n" + text.trimIndent())
    private fun session(script: PineScript) = PineRealtimeSession(script, main, Timeframe.M1, 0, -1, emptyMap())
    private fun context(first: List<Candle>, time: Long, cache: PineTargetCache? = null, second: List<Candle> = chart,
        meter: PineExecutionMetrics = PineExecutionMetrics(), replay: Boolean = false) =
        PineSecurityContext(emptyMap(), asOf = time, targetCache = cache, replay = replay,
            instruments = listOf(one, two), crossFeeds = mapOf((one.symbol to Timeframe.M1) to first,
                (two.symbol to Timeframe.M1) to second)).also { it.executionMetrics = meter }

    private fun sameSeries(expected: PineResult, actual: PineResult) {
        assertEquals(expected.plots.size, actual.plots.size)
        expected.plots.zip(actual.plots).forEach { (a, b) -> assertContentEquals(a.values, b.values) }
        assertEquals(expected.alerts.size, actual.alerts.size)
        expected.alerts.zip(actual.alerts).forEach { (a, b) -> assertContentEquals(a.values, b.values) }
        assertEquals(expected.drawings, actual.drawings)
        assertEquals(expected.marks, actual.marks)
    }

    @Test fun simultaneousSymbolsAndRepeatedRequestsStayIndependent() {
        val script = code("""
            a = request.security("AUX", timeframe.period, ta.ema(close, 4))
            b = request.security("ALT", timeframe.period, ta.sma(volume + close, 7))
            c = request.security("AUX", timeframe.period, high - low)
            plot(a - b)
            plot(c)
            alertcondition(a > c, "above", "above")
        """)
        val cache = PineTargetCache.forChart(phone = false)
        val live = session(script)
        for (i in 0..5) {
            val left = feed(1400L + i * 6)
            val right = feed(if (i < 2) 1040L else 1040L + i * 2)
            val now = start + 1000L * i
            val m = PineExecutionMetrics()
            val result = assertNotNull(live.update(chart, true, false, context(left, now, cache, right, m)))
            sameSeries(runPine(script, chart, main, Timeframe.M1, lastBarConfirmed = false,
                security = context(left, now, second = right)), result)
            if (i > 0) {
                assertEquals(1L, m.chartBars)
                assertEquals(if (i == 1) 2L else 3L, m.targetBars)
            }
        }
    }

    @Test fun conditionalFunctionRollsBackLocalRecordsArraysAndPivotsBeforeCommit() {
        val script = code("""
            type Stats
                array<float> values
            sample() =>
                var Stats state = Stats.new(array.new_float())
                array.push(state.values, close)
                if array.size(state.values) > 5
                    array.shift(state.values)
                [array.avg(state.values), ta.pivothigh(high, 2, 1), time_close]
            usePeer = input.bool(true, "Peer")
            [avg, peak, endTime] = if usePeer
                request.security("AUX", timeframe.period, sample(), gaps=barmerge.gaps_on, lookahead=barmerge.lookahead_off)
            else
                [float(na), float(na), int(na)]
            hit = barstate.isconfirmed and endTime == time_close and avg > 0
            plot(avg)
            plot(peak)
            alertcondition(hit, "close", "close")
            if hit
                alert("confirmed", alert.freq_once_per_bar_close)
        """)
        val cache = PineTargetCache.forChart(phone = true)
        val live = session(script)
        for (i in 0..5) {
            val data = feed(1050L + 6L * i)
            val now = start + if (i == 5) 60000L else i * 1000L
            val m = PineExecutionMetrics()
            val out = assertNotNull(live.update(chart, true, i == 5, context(data, now, cache, meter = m)))
            sameSeries(runPine(script, chart, main, Timeframe.M1, lastBarConfirmed = i == 5,
                security = context(data, now)), out)
            if (i > 0) {
                assertEquals(1L, m.chartBars)
                assertEquals(1L, m.targetBars)
            }
            assertEquals(i == 5, out.alerts.single().values.last())
            assertEquals(if (i == 5) listOf("confirmed") else emptyList(), out.alertCalls.map { it.message })
        }
        assertTrue(cache.checkpointBytes > 0)
    }

    @Test fun lateSnapshotsRepairsMissingBarsAndMisalignedClocksRebuildSafely() {
        val script = code("""
            x = request.security("AUX", timeframe.period, ta.rsi(close, 8))
            plot(ta.sma(x, 3))
        """)
        val live = session(script)
        val cache = PineTargetCache.forChart(false)
        fun check(data: List<Candle>, time: Long, full: Boolean) {
            val m = PineExecutionMetrics()
            val out = assertNotNull(live.update(chart, true, false, context(data, start + time, cache, meter = m)))
            sameSeries(runPine(script, chart, main, Timeframe.M1, lastBarConfirmed = false,
                security = context(data, start + time)), out)
            assertEquals(if (full) chart.size.toLong() else 1L, m.chartBars)
        }
        check(feed(1090), 1000, true)
        check(feed(1010), 2000, false)
        check(feed(1030), 1500, true)
        check(feed(1010).toMutableList().also { it[62] = it[62].copy(close = 980) }, 3000, true)
        check(chart.dropLast(1), 4000, true)
        check(feed(1040), 5000, true)
        check(chart.dropLast(1) + chart.last().copy(timeMs = start + 500), 6000, true)
        check(chart.dropLast(1) + chart.last().copy(timeMs = start + 500, close = 1025), 7000, true)
    }

    @Test fun sensitiveSitesAndReplayCannotUseTheSameFrameShortcut() {
        for (body in listOf(
            """plot(request.security("AUX", "1", barstate.islast ? close : low))""",
            """plot(request.security("AUX", "1", close, lookahead=barmerge.lookahead_on))""",
            """plot(request.security("AUX", "1", close, calc_bars_count=8))""",
            """f() =>
                |    varip int ticks = 0
                |    ticks += 1
                |    ticks
                |plot(request.security("AUX", "1", f()))""".trimMargin(),
            """plot(request.security("AUX", "1", ta.sma(close, 2)))""",
        )) {
            val replay = body.contains("ta.sma")
            val script = code(body)
            val cache = PineTargetCache.forChart(false)
            val live = session(script)
            for (i in 1..2) {
                val m = PineExecutionMetrics()
                val now = start + if (replay) 60_000L else i * 500L
                live.update(chart, !replay, replay, context(feed(1050L + i), now, cache, meter = m, replay = replay))
                assertEquals(chart.size.toLong(), m.chartBars, body)
            }
        }
    }

    @Test fun evictionAndExplicitSmallBudgetsKeepTheFallbackNumericallyIdentical() {
        val script = code("""plot(request.security("AUX", "1", ta.ema(close, 7)))""")
        for (cache in listOf(PineTargetCache(1), PineTargetCache.forChart(false))) {
            val live = session(script)
            for (i in 1..3) {
                if (i == 3) cache.clear()
                val data = feed(1020L + i)
                val now = start + 1000L * i
                val m = PineExecutionMetrics()
                val sec = context(data, now, cache, meter = m)
                val out = assertNotNull(live.update(chart, true, false, sec))
                sameSeries(runPine(script, chart, main, Timeframe.M1, lastBarConfirmed = false,
                    security = context(data, now)), out)
                if (i == 3 || cache.checkpointBytes == 0L) assertEquals(chart.size.toLong(), m.targetBars)
                assertTrue(sec.targetWarnings.isEmpty())
            }
        }
    }
}
