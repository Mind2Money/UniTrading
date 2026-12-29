package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class PineMappedResumeTest {
    private val symbol = Instrument("TEST", "Test", "Stock", 2, tickValueMicrosPerLot = 1)
    private fun row(i: Int, price: Long = 10_000L + i * 37 % 137) =
        Candle(60_000L * i, price, price + 10, price - 20, price, i + 5L)
    private val minutes = List(840) { row(it) }
    private val five = List(168) { row(it * 5) }
    private fun script(body: String) = compilePine("//@version=6\nindicator(\"repair\")\n" + body.trimIndent())
    private fun code() = script("""
        [x, m] = request.security(syminfo.tickerid, "5", [close, ta.ema(close, 3)], lookahead=barmerge.lookahead_off)
        plot(ta.ema(close + x, 4))
        plot(m)
        plot(barstate.islast ? close : na)
        alertcondition(close > m, "above", "above")
    """)
    private fun session(code: PineScript, frame: Timeframe = Timeframe.M1) =
        PineRealtimeSession(code, symbol, frame, 0, -1, emptyMap())
    private fun context(rows: List<Candle>, now: Long, replay: Boolean = false, cache: PineTargetCache? = null,
        frame: Timeframe = Timeframe.M5, partial: Boolean = false, cap: Int = Int.MAX_VALUE) =
        PineSecurityContext(mapOf(frame to rows), asOf = now, replay = replay, targetCache = cache,
            replayPartialFrames = if (partial) setOf(frame) else emptySet(), chartBarCap = cap).also {
            it.executionMetrics = PineExecutionMetrics()
        }

    private fun same(expected: PineResult?, actual: PineResult?) {
        assertNotNull(expected)
        assertNotNull(actual)
        assertEquals(expected.plots.size, actual.plots.size)
        expected.plots.zip(actual.plots).forEach { (a, b) -> assertContentEquals(a.values, b.values) }
        assertEquals(expected.alerts.size, actual.alerts.size)
        expected.alerts.zip(actual.alerts).forEach { (a, b) -> assertContentEquals(a.values, b.values) }
        assertEquals(expected.alertCalls, actual.alertCalls)
        assertEquals(expected.drawings, actual.drawings)
        assertEquals(expected.logs, actual.logs)
    }

    @Test fun reconnectRepairsOnlyTheSuffixUnlessTheSourcePrefixAlsoChanged() {
        val code = code()
        val cached = session(code)
        val cache = PineTargetCache.forChart(false)
        val clock = 840 * 60_000L
        cached.update(minutes, true, false, context(five, clock - 500, cache = cache))
        for (i in listOf(160, 40)) {
            val chart = minutes.toMutableList().also { it[830] = row(830, 12000) }
            val feed = five.toMutableList().also { it[i] = row(i * 5, 13777) }
            val ctx = context(feed, clock, cache = cache)
            val actual = cached.update(chart, true, false, ctx)
            same(session(code).update(chart, true, false, context(feed, clock)), actual)
            assertEquals(if (i == 160) 128L else 840L, ctx.executionMetrics?.chartBars)
            assertEquals(setOf(Timeframe.M5), ctx.requested.toSet())
        }
    }

    @Test fun insertingMissingCandlesAtReconnectRequiresTheSameWarmupPrefix() {
        val code = code()
        val now = 840 * 60_000L
        for (missing in listOf(820, 120)) {
            val cached = session(code)
            cached.update(minutes.filterIndexed { i, _ -> i != missing }, true, false,
                context(five.filterIndexed { i, _ -> i != missing / 5 }, now))
            val ctx = context(five, now)
            val actual = cached.update(minutes, true, false, ctx)
            same(session(code).update(minutes, true, false, context(five, now)), actual)
            assertEquals(if (missing == 820) 129L else 840L, ctx.executionMetrics?.chartBars)
        }
    }

    @Test fun replayRecomputesPriorEdgeAndAcceptsOnlyAlreadyRevealedTargetData() {
        val code = code()
        val cached = session(code)
        val cache = PineTargetCache.forChart(false)
        for (count in listOf(40, 41, 47, 47, 53, 37)) {
            val chart = minutes.take(count)
            val now = count * 60_000L
            val ctx = context(five, now, replay = true, cache = cache)
            val old = cached.evaluatedBars.size
            val actual = cached.update(chart, false, true, ctx)
            same(session(code).update(chart, false, true, context(five, now, replay = true)), actual)
            val steps = when {
                old == count -> 0L
                old == 0 || count < old -> count.toLong()
                else -> count - old + 1L
            }
            assertEquals(steps, ctx.executionMetrics?.chartBars)
            assertEquals(setOf(Timeframe.M5), ctx.requested.toSet())
        }
    }

    @Test fun changingDevelopingReplayTargetRetainsOnlyConfirmedPrefix() {
        val code = code()
        val cached = session(code)
        val cache = PineTargetCache.forChart(false)
        val chart = minutes.take(43)
        for (i in 0..2) {
            val feed = five.take(9).toMutableList().apply {
                this[8] = row(40, 9900L + 10 * i)
                if (i == 2) this[2] = row(10, 15000)
            }
            fun tick(cache: PineTargetCache?) = context(feed, 42 * 60_000L + 10 * i + 100, true, cache, partial = true)
            val ctx = tick(cache)
            val actual = cached.update(chart, false, true, ctx)
            same(session(code).update(chart, false, true, tick(null)), actual)
            assertEquals(if (i == 1) 1L else 43L, ctx.executionMetrics?.chartBars)
        }
    }

    @Test fun chartReplaySupportsOpenTicksClosesAndADevelopingHigherTimeframe() {
        val code = code()
        val cached = session(code)
        val cache = PineTargetCache.forChart(false)
        for ((count, elapsed) in listOf(42 to 500, 42 to 30_000, 42 to 60_000, 43 to 1_000, 46 to 5_000, 51 to 60_000)) {
            val chart = minutes.take(count)
            val clock = chart.last().timeMs + elapsed
            val confirmed = elapsed == 60_000
            val old = cached.evaluatedBars.size
            val feed = five.take((count + 4) / 5).toMutableList()
            feed[feed.lastIndex] = row(feed.lastIndex * 5, 10000L + elapsed)
            fun tick(cache: PineTargetCache?) = context(feed, clock, true, cache, partial = true)
            val ctx = tick(cache)
            val actual = cached.update(chart, true, confirmed, ctx)
            same(session(code).update(chart, true, confirmed, tick(null)), actual)
            assertEquals(if (old == 0) count.toLong() else count - old + 1L, ctx.executionMetrics?.chartBars)
        }
    }

    @Test fun replayOfLowerTimeframeArraysRecomputesTheOldParent() {
        val code = script("""
            lows = request.security_lower_tf("", "1", low)
            plot(array.sum(lows))
            alertcondition(array.size(lows) == 5, "full", "full")
        """)
        val cached = session(code, Timeframe.M5)
        for (n in listOf(6, 7, 10)) {
            val now = (n * 5 - 2) * 60_000L
            val ctx = context(minutes, now, true, frame = Timeframe.M1)
            val old = cached.evaluatedBars.size
            val actual = cached.update(five.take(n), false, true, ctx)
            same(session(code, Timeframe.M5).update(five.take(n), false, true,
                context(minutes, now, true, frame = Timeframe.M1)), actual)
            assertEquals(if (old == 0) 6L else n - old + 1L, ctx.executionMetrics?.chartBars)
        }
    }

    @Test fun lookaheadDynamicLimitsIntrabarStateAndShiftingFeedsUseFullReplay() {
        fun checkFallback(body: String, cap: Int = Int.MAX_VALUE) {
            val code = script(body)
            val cached = session(code)
            cached.update(minutes.take(40), false, true, context(five, 40 * 60_000L, true, cap = cap))
            val ctx = context(five, 45 * 60_000L, true, cap = cap)
            val actual = cached.update(minutes.take(45), false, true, ctx)
            same(session(code).update(minutes.take(45), false, true, context(five, 45 * 60_000L, true, cap = cap)), actual)
            assertEquals(45L, ctx.executionMetrics?.chartBars, body)
        }
        checkFallback("""plot(request.security("", "5", close, lookahead=barmerge.lookahead_on))""")
        checkFallback("""plot(request.security("", "5", close, calc_bars_count=3))""")
        checkFallback("""plot(request.security("", "5", barstate.islast ? close : 0))""")
        checkFallback("""plot(request.security("", "5", close) + timenow)""")
        checkFallback("""
            varip int ticks = 0
            ticks += 1
            plot(request.security("", "5", close) + ticks)
        """)
        checkFallback("""plot(request.security("", "5", close))""", cap = 4)
    }
    private fun limitedCode() = script("""
        [x, m] = request.security(syminfo.tickerid, "5", [close, ta.ema(close, 3)], lookahead=barmerge.lookahead_on, calc_bars_count=90)
        plot(ta.ema(nz(x) + close, 4))
        plot(barstate.islastconfirmedhistory ? close : na)
        plot(barstate.islast and barstate.isconfirmed ? m : na)
        alertcondition(close > m, "above", "above")
    """)

    @Test fun limitedTargetReplaysBothEdgesAcrossClosesAndValidatesEveryFeed() {
        val code = limitedCode()
        val cached = session(code)
        val cache = PineTargetCache.forChart(false)
        val fixed = five.take(118)
        fun compare(count: Int, rows: List<Candle>, expected: Long) {
            val fresh = session(code)
            val current = minutes.take(count)
            for (phase in 0..2) {
                val clock = current.last().timeMs + listOf(0L, 59_999L, 60_000L)[phase]
                val bars = if (phase == 0) current.dropLast(1) + current.last().copy(close = 9999L) else current
                val ctx = context(rows, clock, cache = cache)
                val actual = cached.update(bars, true, phase == 2, ctx)
                same(fresh.update(bars, true, phase == 2, context(rows, clock)), actual)
                assertEquals(if (phase == 0) expected else 1L, ctx.executionMetrics?.chartBars)
                assertEquals(setOf(Timeframe.M5), ctx.requested.toSet())
            }
        }
        compare(600, fixed, 600)
        compare(601, fixed, 3)
        compare(602, fixed, 4)
        val revised = fixed.toMutableList().apply { this[65] = row(325, 19_000) }
        compare(603, revised, 603)
        compare(604, revised, 3)
        // Even an exact append shifts the target's 90-bar calculation window.
        compare(605, revised + five[118], 605)
    }

    @Test fun aLimitedChartSourceOrTargetCrossingItsCloseRequiresFullHistory() {
        fun counts(code: PineScript, count: Int, rows: List<Candle>): Long {
            val cached = session(code)
            val cache = PineTargetCache.forChart(false)
            cached.update(minutes.take(count), true, false, context(rows, (count - 1) * 60_000L, cache = cache))
            val input = minutes.take(count + 1)
            val clock = count * 60_000L
            val ctx = context(rows, clock, cache = cache)
            same(session(code).update(input, true, false, context(rows, clock)),
                cached.update(input, true, false, ctx))
            return assertNotNull(ctx.executionMetrics).chartBars
        }
        val local = script("""
            plot(request.security(syminfo.tickerid, "1", close, calc_bars_count=10))
        """)
        assertEquals(601L, counts(local, 600, five.take(119)))
        assertEquals(601L, counts(limitedCode(), 600, five.take(120)))
        assertEquals(3L, counts(limitedCode(), 601, five.take(121)))
    }

    @Test fun scalarSlotsKeepDynamicHistoryPersistentBindingsAndForkIsolation() {
        val code = script("""
            Aa = close
            BB = open
            float localValue = high + low
            var float first = close
            offset = bar_index % 4
            read() => Aa[offset] + BB[1]
            [x, y, _] = ta.bb(close, 3, 2.0)
            plot(read())
            plot(localValue + first)
            plot(x[1] + y)
        """)
        val live = session(code)
        val original = minutes.take(512)
        val first = assertNotNull(live.update(original, true, false))
        val initial = first.plots.map { it.values.copyOf() }
        for (delta in 1L..4L) {
            val next = original.dropLast(1) + original.last().copy(close = 11000L + delta)
            same(session(code).update(next, true, delta == 4L), live.update(next, true, delta == 4L))
        }
        first.plots.forEachIndexed { index, plot -> assertContentEquals(initial[index], plot.values) }
        val input = minutes.take(513).toMutableList().apply { this[511] = original.last().copy(close = 11004L) }
        val final = assertNotNull(live.update(input, true, false))
        assertEquals((input[512].close + input[511].open).toDouble() / 100, final.plots[0].values.last(), 1e-9)
        same(session(code).update(input, true, false), final)
    }

    @Test fun limitedPrefixPreservesTheContextLimitForHistoricalOnlyCalls() {
        val code = script(buildString {
            for (i in 1..32) appendLine(
                "v$i = bar_index == 0 ? request.security(syminfo.tickerid, \"5\", high, calc_bars_count=$i) : na")
            appendLine("plot(bar_index >= 600 ? request.security(syminfo.tickerid, \"5\", low) : na)")
        })
        val active = session(code)
        val fixed = five.take(119)
        val start = context(fixed, 600 * 60_000L)
        active.update(minutes.take(600), true, false, start)
        fun checkLimit(current: PineRealtimeSession) = kotlin.test.assertFailsWith<PineException> {
            current.update(minutes.take(601), true, false, context(fixed, 601 * 60_000L))
        }.message
        assertEquals(checkLimit(session(code)), checkLimit(active))
    }

    @Test fun mutableRequestOutputsCannotBeJoinedToOldAliases() {
        val code = script("""
            xs = request.security(syminfo.tickerid, "5", array.from(open, high), calc_bars_count=90)
            plot(na(xs) ? na : array.get(xs, 1))
        """)
        val active = session(code)
        val fixed = five.take(119)
        active.update(minutes.take(600), true, false, context(fixed, 600 * 60_000L))
        val next = context(fixed, 601 * 60_000L)
        same(session(code).update(minutes.take(601), true, false, context(fixed, 601 * 60_000L)),
            active.update(minutes.take(601), true, false, next))
        assertEquals(601L, next.executionMetrics?.chartBars)
    }

    @Test fun offsetMarksAndHistoricalSideEffectsCannotReuseAnOldRightEdge() {
        val fixed = five.take(118)
        for (extra in listOf("barcolor(color.red, offset=3)", "bgcolor(color.blue, 3)",
            "if barstate.islast\n    log.info(\"edge\")")) {
            val code = script("plot(request.security(\"\", \"5\", close, calc_bars_count=90))\n" + extra)
            val cached = session(code)
            cached.update(minutes.take(600), true, false, context(fixed, 600 * 60_000L))
            val ctx = context(fixed, 601 * 60_000L)
            val chart = minutes.take(601)
            val actual = assertNotNull(cached.update(chart, true, false, ctx))
            val expected = assertNotNull(session(code).update(chart, true, false, context(fixed, 601 * 60_000L)))
            same(expected, actual)
            assertEquals(expected.barColors[600], actual.barColors[600])
            assertEquals(601L, ctx.executionMetrics?.chartBars)
        }
    }
}
