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
        assertEquals(10.0 + 2.0 / 3.0 + (14.0 - (10.0 + 2.0 / 3.0)) * 2.0 / 3.0, changed.last(6), 1e-9)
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
