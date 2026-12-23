package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PineRealtimeTest {
    private val instrument = Instrument("TEST", "Test", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private fun candle(index: Int, price: Long) = Candle(index * 60_000L, price, price, price, price, 1)
    private fun session(body: String) = PineRealtimeSession(
        compilePine("//@version=6\nindicator(\"Realtime\", overlay=true)\n${body.trimIndent()}"),
        instrument, Timeframe.M1, 0xFF363A45.toInt(), 0xFFFFFFFF.toInt(), emptyMap(),
    )
    private fun PineResult.last(plot: Int) = plots[plot].values.last()

    @Test fun sparseNeighborsRespectMasksRewritesAndCheckpointTruncation() {
        val samples = PinePlotSamples(1_024)
        for (i in 0..1023) samples.write(i, if (i == 127 || i == 896) i.toDouble() else Double.NaN, 0)
        val masked = samples.checkpoint(first = 128)
        samples.write(896, Double.NaN, null)
        assertEquals(127, samples.lastFinite())
        assertEquals(-1, samples.firstFinite(128))
        assertEquals(896, masked.firstFinite(0))
        assertEquals(-1, masked.lastFinite(895))
        val short = masked.checkpoint(896).checkpoint(1024)
        assertEquals(-1, short.lastFinite())
        short.write(512, 2.0, -1)
        assertEquals(512, short.firstFinite(512))
        assertEquals(-1, short.firstFinite(513))
    }

    @Test fun cachedLiteralInputsStayLocalAndSourceInputsFollowEachCandle() {
        val code = compilePine("""
            //@version=6
            indicator("Inputs")
            n = input.int(2, "Offset")
            c = input.color(#12345680, "Ink")
            src = input.source(close, "Source")
            plot(src + n, color = c)
        """.trimIndent())
        val first = listOf(candle(0, 100), candle(1, 200))
        fun run(n: String) = PineRealtimeSession(code, instrument, Timeframe.M1, 0, 0,
            mapOf(code.inputs.first().key to n)).let { session ->
            session.update(first, true, false)
            assertNotNull(session.update(first + candle(2, 500), true, false)).plots.single()
        }
        val a = run("4")
        assertEquals(listOf(5.0, 6.0, 9.0), a.values.toList())
        assertTrue(a.colors.all { it == 0x80123456.toInt() })
        assertEquals(listOf(3.0, 4.0, 7.0), run("2").values.toList())
    }

    @Test fun plotPagesIsolateBothBranchesAndForgetTruncatedBars() {
        val samples = PinePlotSamples(260)
        repeat(samples.size) { samples.write(it, it.toDouble(), it) }
        val sibling = samples.checkpoint()
        val mask = samples.checkpoint(first = 128)
        samples.write(129, 10.5, -1)
        sibling.write(259, 7.5, -2)
        assertTrue(mask[127].isNaN())
        assertEquals(null, mask.color(127))
        assertEquals(129.0, mask[129])
        assertEquals(129, mask.color(129))
        assertEquals(129.0, sibling[129])
        assertEquals(259.0, samples[259])
        assertEquals(259, samples.color(259))
        val grown = samples.checkpoint(129).checkpoint(260)
        assertEquals(128, grown.lastFinite())
        assertTrue(grown[129].isNaN())
        assertEquals(null, grown.color(259))
    }

    @Test fun showLastAcrossPageBoundariesPreservesAlreadyPublishedValuesAndColors() {
        val worker = session("plot(close, color=close > 12 ? color.green : color.red, show_last=2, offset=-1, trackprice=true)")
        val bars = List(128) { candle(it, 1000L) }
        fun step(data: List<Candle>) = assertNotNull(worker.update(data, true, false)).plots.single()
        val first = step(bars)
        val second = step(bars.dropLast(1) + candle(127, 1300))
        val third = step(bars.dropLast(1) + candle(127, 1300) + candle(128, 1400))
        assertEquals(127, first.trackIndex)
        assertEquals(128, third.trackIndex)
        assertEquals(10.0, first.samples[127])
        assertEquals(13.0, second.samples[127])
        assertTrue(first.colorAt(127) != second.colorAt(127))
        assertEquals(second.colorAt(127), third.colorAt(127))
        assertTrue(third.samples[126].isNaN())
        assertTrue(third.values[126].isNaN())
        assertEquals(null, third.colorAt(126))
        assertEquals(null, third.colors[126])
        assertEquals(10.0, first.values[126])
        assertEquals(listOf(13.0, 14.0), third.values.takeLast(2))
    }

    @Test fun alertCallsOnlyDescribeTheCurrentLiveExecution() {
        val body = """
            plot(close)
            if close > 10
                alert("tick")
                alert(message="close", freq=alert.freq_once_per_bar_close)
        """
        val bars = List(3) { candle(it, 1200) }
        val replay = PineSecurityContext(emptyMap(), replay = true)
        assertTrue(assertNotNull(session(body).update(bars, false, true)).alertCalls.isEmpty())
        assertTrue(assertNotNull(session(body).update(bars, true, false, replay)).alertCalls.isEmpty())
        val worker = session(body)
        val open = assertNotNull(worker.update(bars, true, false))
        assertEquals(listOf(PineAlertCall("tick", "freq_once_per_bar")), open.alertCalls)
        assertTrue(assertNotNull(worker.update(bars.dropLast(1) + candle(2, 800), true, false)).alertCalls.isEmpty())
        val closed = assertNotNull(worker.update(bars, true, true))
        assertEquals(listOf("tick", "close"), closed.alertCalls.map { it.message })
    }

    @Test fun intrabarFieldsPersistOnlyOnTheSameObjectAcrossTicks() {
        val worker = session("""
            type Counter
                int bars = 0
                varip int ticks = 0
            var Counter counter = Counter.new()
            var Counter copied = counter.copy()
            Counter alias = counter
            Counter fresh = Counter.new()
            counter.bars += 1
            alias.ticks += 1
            fresh.ticks += 1
            plot(counter.bars)
            plot(counter.ticks)
            plot(copied.ticks)
            plot(fresh.ticks)
        """)
        val bars = List(3) { candle(it, (it + 10) * 100L) }
        assertEquals(listOf(3.0, 3.0, 0.0, 1.0), assertNotNull(worker.update(bars, true, false)).plots.map { it.values.last() })
        val tick = bars.dropLast(1) + bars.last().copy(volume = 2)
        assertEquals(listOf(3.0, 4.0, 0.0, 1.0), assertNotNull(worker.update(tick, true, false)).plots.map { it.values.last() })
        assertEquals(listOf(3.0, 5.0, 0.0, 1.0), assertNotNull(worker.update(tick, true, true)).plots.map { it.values.last() })
        assertEquals(listOf(4.0, 6.0, 0.0, 1.0),
            assertNotNull(worker.update(tick + candle(3, 1300), true, false)).plots.map { it.values.last() })
    }

    @Test fun replacingAnIntrabarArrayFieldPreservesTheOldAlias() {
        val worker = session("""
            type Container
                varip array<float> items = na
            var Container holder = Container.new(array.from(1.0))
            var array<float> original = holder.items
            if barstate.isrealtime and barstate.isnew
                holder.items := array.from(9.0)
            if barstate.isrealtime
                holder.items.push(close)
            plot(holder.items.size())
            plot(original.size())
        """)
        val bars = List(3) { candle(it, (it + 10) * 100L) }
        assertEquals(listOf(2.0, 1.0), assertNotNull(worker.update(bars, true, false)).plots.map { it.values.last() })
        val tick = bars.dropLast(1) + bars.last().copy(volume = 2)
        assertEquals(listOf(3.0, 1.0), assertNotNull(worker.update(tick, true, false)).plots.map { it.values.last() })
    }

    @Test fun liveBatchAppendPreservesOpenBarStateAndEvaluatesEachNewBarInOrder() {
        val worker = session("""
            varip int visits = 0
            visits += 1
            plot(visits)
            plot(barstate.isrealtime ? 1 : 0)
        """)
        val bars = List(8) { candle(it, (it + 10) * 100L) }
        val start = bars.take(5)
        assertEquals(5.0, assertNotNull(worker.update(start, true, false)).last(0))
        val tick = start.dropLast(1) + start.last().copy(volume = 2)
        assertEquals(6.0, assertNotNull(worker.update(tick, true, false)).last(0))
        val appended = assertNotNull(worker.update(tick + bars.drop(5), true, false))
        assertEquals(listOf(7.0, 8.0, 9.0, 10.0), appended.plots[0].values.takeLast(4))
        assertEquals(listOf(1.0, 0.0, 0.0, 1.0), appended.plots[1].values.takeLast(4))
    }

    @Test fun liveBatchAppendKeepsClosedBarsWhenTheLastBarUpdates() {
        val body = """
            var int n = 0
            varip int ticks = 0
            n += 1
            if barstate.isnew
                ticks := 0
            ticks += 1
            plot(n)
            plot(n[1])
            plot(ta.ema(close, 3))
            plot(ticks)
        """
        val batched = session(body)
        val sequential = session(body)
        val bars = List(8) { candle(it, (it + 10) * 100L) }
        val start = bars.take(5)
        assertNotNull(batched.update(start, realtime = true, lastConfirmed = false))
        assertNotNull(sequential.update(start, realtime = true, lastConfirmed = false))
        for (size in start.size + 1 until bars.size) {
            assertNotNull(sequential.update(bars.take(size), realtime = true, lastConfirmed = true))
        }

        fun checkUpdate(feed: List<Candle>, confirmed: Boolean, ticks: Double, stage: String) {
            val reference = assertNotNull(sequential.update(feed, realtime = true, lastConfirmed = confirmed))
            val result = assertNotNull(batched.update(feed, realtime = true, lastConfirmed = confirmed))
            assertEquals(
                reference.plots.take(3).map { it.values.toList() },
                result.plots.take(3).map { it.values.toList() },
                "$stage: var count, history and EMA",
            )
            assertEquals(ticks, reference.last(3), "$stage: sequential varip ticks")
            assertEquals(ticks, result.last(3), "$stage: batched varip ticks")
        }

        checkUpdate(bars, confirmed = false, ticks = 1.0, stage = "append")
        val tick = bars.dropLast(1) + bars.last().copy(high = 1800, close = 1800, volume = 2)
        checkUpdate(tick, confirmed = false, ticks = 2.0, stage = "tick")
        val closed = tick.dropLast(1) + tick.last().copy(low = 1650, close = 1650, volume = 3)
        checkUpdate(closed, confirmed = true, ticks = 3.0, stage = "close")
        checkUpdate(closed + candle(8, 1900), confirmed = false, ticks = 1.0, stage = "next bar")
    }

    @Test fun sameContextForwardReplayReusesThePrefixAndReevaluatesTheFormerLastBar() {
        val code = compilePine("""
            //@version=6
            indicator("Replay")
            var float total = 0.0
            total += request.security("", timeframe.period, close)
            if barstate.islastconfirmedhistory
                total += 1000
            plot(total)
            plot(barstate.islast ? 1 : 0)
        """.trimIndent())
        var checks = 0
        val session = PineRealtimeSession(code, instrument, Timeframe.M1, 0, 0, emptyMap(), checkCancelled = { checks++ })
        val bars = List(123) { candle(it, (it + 10) * 100L) }
        fun context(through: Int) = PineSecurityContext(emptyMap(), replay = true, asOf = through * 60_000L)
        assertNotNull(session.update(bars.take(120), true, true, context(120)))
        checks = 0
        val next = assertNotNull(session.update(bars, true, true, context(123)))
        assertTrue(checks < 25, "Only the former last bar and newly appended bars should run")
        val full = runPine(code, bars, instrument, Timeframe.M1, security = context(123))
        assertEquals(full.plots.map { it.values.toList() }, next.plots.map { it.values.toList() })
        val corrected = bars.toMutableList().apply { this[20] = candle(20, 2_000) }
        checks = 0
        val rebuilt = assertNotNull(session.update(corrected, true, true, context(123)))
        assertTrue(checks >= 120)
        assertEquals(runPine(code, corrected, instrument, Timeframe.M1, security = context(123)).last(0), rebuilt.last(0))
    }

    @Test fun volumeIndicesAndExtremaForkFromTheLastClosedBar() {
        val worker = session("""
            plot(ta.accdist)
            plot(ta.nvi)
            plot(ta.pvi)
            plot(ta.nvi[1])
            plot(ta.highestbars(close, 3))
        """)
        val bars = listOf(
            candle(0, 10000).copy(high = 11000, low = 9000, volume = 100),
            candle(1, 11000).copy(low = 10000, volume = 80),
            candle(2, 9900).copy(high = 11000, volume = 120),
        )
        val first = assertNotNull(worker.update(bars, realtime = true, lastConfirmed = false))
        val changed = bars.dropLast(1) + bars.last().copy(close = 11000)
        val tick = assertNotNull(worker.update(changed, realtime = true, lastConfirmed = false))
        assertEquals(-40.0, first.last(0))
        assertEquals(1.1, first.last(1), 1e-12)
        assertEquals(0.9, first.last(2), 1e-12)
        assertEquals(-1.0, first.last(4))
        assertEquals(200.0, tick.last(0))
        assertEquals(1.1, tick.last(1), 1e-12)
        assertEquals(1.0, tick.last(2), 1e-12)
        assertEquals(1.1, tick.last(3), 1e-12)
        assertEquals(0.0, tick.last(4))
    }

    @Test fun calculatedBarsLimitsStartupHistoryWhileNewLiveBarsAccumulate() {
        val code = compilePine("""
            //@version=6
            indicator("Limited history", calc_bars_count=2)
            plot(bar_index)
            plot(close[1])
        """.trimIndent())
        val bars = List(4) { candle(it, it * 100L) }
        val history = runPine(code, bars, instrument, Timeframe.M1)
        assertEquals(listOf(0.0, 1.0), history.plots[0].values.toList())
        assertTrue(history.plots[1].values.first().isNaN())
        val withOpenBar = runPine(code, bars, instrument, Timeframe.M1, lastBarConfirmed = false)
        assertEquals(listOf(0.0, 1.0, 2.0), withOpenBar.plots[0].values.toList())
        val setting = code.inputs.single()
        assertEquals("2", setting.defaultValue)
        val overrides = mapOf(setting.key to "0")
        assertEquals(4, runPine(code, bars, instrument, Timeframe.M1, inputOverrides = overrides).plots[0].values.size)
        assertFailsWith<PineException> { compilePine("//@version=6\nindicator(\"Bad\", calc_bars_count=-1)\nplot(close)") }
        assertFailsWith<PineException> { compilePine("//@version=6\nindicator(\"Bad\", calc_bars_count=2.0)\nplot(close)") }

        val live = PineRealtimeSession(code, instrument, Timeframe.M1, 0, 0, emptyMap())
        assertEquals(2.0, assertNotNull(live.update(bars, true, false)).last(0))
        assertEquals(1L, live.evaluatedBars.first().timeMs / 60_000L)
        val advanced = assertNotNull(live.update(bars + candle(4, 400), true, false))
        assertEquals(listOf(0.0, 1.0, 2.0, 3.0), advanced.plots[0].values.toList())
        assertEquals(3.0, advanced.last(1))
    }

    @Test fun realtimeUpdatesRollBackVarButKeepVaripAndCommittedHistory() {
        val session = session("""
            var int committedCount = 0
            varip int updates = 0
            committedCount += 1
            updates += 1
            plot(committedCount)
            plot(updates)
            plot(barstate.isnew ? 1 : 0)
            plot(barstate.isrealtime ? 1 : 0)
            plot(barstate.isconfirmed ? 1 : 0)
            plot(close[1])
            plot(ta.ema(close, 2))
        """)
        val firstBars = listOf(candle(0, 1000), candle(1, 1100), candle(2, 1300))
        val first = assertNotNull(session.update(firstBars, realtime = true, lastConfirmed = false))
        assertEquals(3.0, first.last(0)); assertEquals(3.0, first.last(1))
        assertEquals(1.0, first.last(2)); assertEquals(1.0, first.last(3)); assertEquals(0.0, first.last(4))
        assertEquals(11.0, first.last(5))
        val changedBars = firstBars.dropLast(1) + candle(2, 1400)
        val changed = assertNotNull(session.update(changedBars, true, false))
        assertEquals(3.0, changed.last(0)); assertEquals(4.0, changed.last(1))
        assertEquals(0.0, changed.last(2)); assertEquals(1.0, changed.last(3)); assertEquals(0.0, changed.last(4))
        assertEquals(10.5 + (14.0 - 10.5) * 2.0 / 3.0, changed.last(6), 1e-9)
        assertEquals(3.0, first.last(1), "old frames must not change on a background update")
        val closing = assertNotNull(session.update(changedBars, true, true))
        assertEquals(3.0, closing.last(0)); assertEquals(5.0, closing.last(1))
        assertEquals(1.0, closing.last(3)); assertEquals(1.0, closing.last(4))
        val next = assertNotNull(session.update(changedBars + candle(3, 1500), true, false))
        assertEquals(4.0, next.last(0)); assertEquals(6.0, next.last(1))
        assertEquals(1.0, next.last(2)); assertEquals(14.0, next.last(5))
    }

    @Test fun drawingsAndOrdinaryArraysRollBackWhileVaripArraysPersist() {
        val session = session("""
            var box area = na
            var samples = array.new<float>(0)
            varip intrabar = array.new<float>(0)
            if barstate.isfirst
                area := box.new(bar_index, high, bar_index + 2, low)
            if barstate.isrealtime
                samples.push(close)
                intrabar.push(close)
                box.set_top(area, high)
                label.new(bar_index, close, "tick")
            plot(samples.size())
            plot(intrabar.size())
        """)
        val bars = listOf(candle(0, 1000), candle(1, 1100))
        val first = assertNotNull(session.update(bars, true, false))
        assertEquals(1.0, first.last(0)); assertEquals(1.0, first.last(1))
        assertEquals(1, first.drawings.filterIsInstance<PineDrawing.Label>().size)
        val changedBars = bars.dropLast(1) + candle(1, 1300)
        val next = assertNotNull(session.update(changedBars, true, false))
        assertEquals(1.0, next.last(0)); assertEquals(2.0, next.last(1))
        assertEquals(1, next.drawings.filterIsInstance<PineDrawing.Label>().size)
        assertEquals(11.0, first.drawings.filterIsInstance<PineDrawing.Box>().single().top)
        assertEquals(13.0, next.drawings.filterIsInstance<PineDrawing.Box>().single().top)
        val closed = assertNotNull(session.update(changedBars, true, true))
        assertEquals(1.0, closed.last(0)); assertEquals(3.0, closed.last(1))
        val newBar = assertNotNull(session.update(changedBars + candle(2, 1400), true, false))
        assertEquals(2.0, newBar.last(0)); assertEquals(4.0, newBar.last(1))
        assertEquals(2, newBar.drawings.filterIsInstance<PineDrawing.Label>().size)
    }


    @Test fun aFiveThousandBarFeedCanRollWithoutRebuildingLiveHistory() {
        val session = session("""
            plot(bar_index)
            plot(ta.sma(close, 2))
        """)
        val original = List(MAX_PINE_BARS) { candle(it, 10_000L + it * 25) }
        val first = assertNotNull(session.update(original, true, false))
        assertEquals(4_999.0, first.last(0))
        val nextBar = candle(original.size, 10_000L + original.size * 25)
        val trimmedFeed = original.drop(1) + nextBar
        val result = assertNotNull(session.update(trimmedFeed, true, false))
        assertEquals(5_000.0, result.last(0))
        assertEquals((original.last().close + nextBar.close) / 200.0, result.last(1))
        assertEquals(original.first(), session.evaluatedBars.first())
        assertEquals(5_001, session.evaluatedBars.size)

        val jumped = List(MAX_PINE_BARS) { candle(it + 20_000, 2_000) }
        assertEquals(4_999.0, assertNotNull(session.update(jumped, true, false)).last(0))
        assertEquals(jumped.first(), session.evaluatedBars.first())
    }

    @Test fun historyAcrossTheRingBoundaryPreservesValuesAndArrayAliasesOnRollback() {
        val session = session("""
            var samples = array.new<float>(1, 0)
            if barstate.isrealtime
                samples.set(0, samples.get(0) + close)
            float price = close
            plot(price[5000])
            plot((price * 2)[5000])
            plot(bar_index >= 5000 ? array.get(samples[5000], 0) : na)
        """)
        val history = List(MAX_PINE_BARS) { candle(it, 10_000L + it * 25) }
        assertNotNull(session.update(history, true, false))
        val boundaryBars = history + candle(5_000, 11_000)
        val boundary = assertNotNull(session.update(boundaryBars, true, false))
        val previousClose = history.last().close / 100.0
        assertEquals(100.0, boundary.last(0))
        assertEquals(200.0, boundary.last(1))
        assertEquals(previousClose + 110.0, boundary.last(2))

        val nextBars = boundaryBars + candle(5_001, 12_000)
        val next = assertNotNull(session.update(nextBars, true, false))
        assertEquals(100.25, next.last(0))
        assertEquals(200.5, next.last(1))
        assertEquals(previousClose + 110.0 + 120.0, next.last(2))
        val revised = assertNotNull(session.update(boundaryBars + candle(5_001, 13_000), true, false))
        assertEquals(previousClose + 110.0 + 130.0, revised.last(2))
        assertEquals(previousClose + 110.0 + 120.0, next.last(2))
    }

    @Test fun unrelatedSecurityFeedsDoNotReplayAnUnchangedOpenBar() {
        val session = session("""
            varip int calls = 0
            if barstate.isrealtime
                calls += 1
            plot(calls)
            plot(request.security(syminfo.tickerid, timeframe.period, close))
        """)
        val bars = listOf(candle(0, 1000), candle(1, 1200))
        val first = session.update(bars, true, false, PineSecurityContext(emptyMap()))
        val unrelated = PineSecurityContext(mapOf(Timeframe.M5 to listOf(candle(0, 500))))
        assertSame(first, session.update(bars, true, false, unrelated))
    }

    @Test fun correctionToClosedHistoryRebuildsInsteadOfKeepingStaleValues() {
        val session = session("plot(ta.sma(close, 2))")
        val bars = listOf(candle(0, 1000), candle(1, 1100), candle(2, 1200))
        val before = assertNotNull(session.update(bars, true, false))
        assertEquals(11.5, before.last(0))
        val revised = listOf(candle(0, 1000), candle(1, 1300), candle(2, 1200))
        val after = assertNotNull(session.update(revised, true, false))
        assertEquals(12.5, after.last(0))
    }

    @Test fun replayAdvancesHistoricalLastBarAndLiveShowLastWindow() {
        val flags = session("""
            plot(barstate.islast ? 1 : 0)
            plot(barstate.islastconfirmedhistory ? 1 : 0)
        """)
        val bars = listOf(candle(0, 1000), candle(1, 1100))
        assertNotNull(flags.update(bars, false, true))
        val replay = assertNotNull(flags.update(bars + candle(2, 1200), false, true))
        assertEquals(listOf(0.0, 0.0, 1.0), replay.plots[0].values.toList())
        assertEquals(listOf(0.0, 0.0, 1.0), replay.plots[1].values.toList())

        val window = session("""
            plot(close, show_last=2)
            plotshape(true, show_last=2)
        """)
        assertNotNull(window.update(bars, true, false))
        val advanced = assertNotNull(window.update(bars + candle(2, 1200), true, false))
        assertTrue(advanced.plots.single().values.first().isNaN())
        assertEquals(listOf(11.0, 12.0), advanced.plots.single().values.takeLast(2))
        assertEquals(listOf(1, 2), advanced.marks.map { it.index })
    }

    @Test fun booleanHistoryDefaultsToFalseInV6() {
        val state = session("""
            bool valid = true
            plot(valid[1] == false ? 1 : 0)
            plot(barstate.isrealtime[1] == false ? 1 : 0)
        """)
        val result = assertNotNull(state.update(listOf(candle(0, 1000)), true, false))
        assertEquals(1.0, result.last(0)); assertEquals(1.0, result.last(1))
    }

    @Test fun localVaripSurvivesUpdatesWhereItsBranchDoesNotRunAndAnImplicitClose() {
        val state = session("""
            var int visible = 0
            if close >= 12
                varip int count = 0
                count += 1
                visible := count
            plot(visible)
        """)
        val bars = listOf(candle(0, 1000), candle(1, 1200))
        assertEquals(1.0, assertNotNull(state.update(bars, true, false)).last(0))
        val below = bars.dropLast(1) + candle(1, 1100)
        assertEquals(0.0, assertNotNull(state.update(below, true, false)).last(0))
        val next = assertNotNull(state.update(below + candle(2, 1200), true, false))
        assertEquals(2.0, next.last(0))
    }

    @Test fun multipleSessionsKeepIntrabarStateIndependent() {
        val body = "varip int n = 0\nn += 1\nplot(n)"
        val a = session(body)
        val b = session(body)
        val bars = listOf(candle(0, 1000), candle(1, 1100))
        assertEquals(2.0, assertNotNull(a.update(bars, true, false)).last(0))
        assertEquals(2.0, assertNotNull(b.update(bars, true, false)).last(0))
        val changed = bars.dropLast(1) + candle(1, 1200)
        assertEquals(3.0, assertNotNull(a.update(changed, true, false)).last(0))
        assertEquals(2.0, assertNotNull(b.update(bars, true, false)).last(0))
    }

    @Test fun replayUpdatesCanKeepAHigherTimeframeBarUnconfirmedUntilItsClose() {
        val replay = session("""
            plot(barstate.isconfirmed ? 1 : 0)
            plot(barstate.isrealtime ? 1 : 0)
        """)
        val history = listOf(candle(0, 1000), candle(1, 1100))
        assertEquals(1.0, assertNotNull(replay.update(history, true, true)).last(0))
        val partial = history + candle(2, 1200)
        val open = assertNotNull(replay.update(partial, true, false))
        assertEquals(0.0, open.last(0)); assertEquals(1.0, open.last(1))
        val closed = assertNotNull(replay.update(partial, true, true))
        assertEquals(1.0, closed.last(0)); assertEquals(1.0, closed.last(1))
        val nextClosed = assertNotNull(replay.update(partial + candle(3, 1300), true, true))
        assertEquals(1.0, nextClosed.last(0)); assertEquals(1.0, nextClosed.last(1))
    }

    @Test fun v5ScriptsReceiveAnExplicitMigrationMessage() {
        val failure = assertFailsWith<PineException> { compilePine("//@version=5\nindicator(\"Old\")\nplot(close)") }
        assertTrue(failure.message.orEmpty().contains("转换为 v6"))
    }
}
