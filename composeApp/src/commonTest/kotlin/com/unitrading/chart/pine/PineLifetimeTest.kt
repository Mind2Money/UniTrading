package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PineLifetimeTest {
    private val instrument = Instrument("TEST", "Test", "Futures", 2, tickValueMicrosPerLot = 1)
    private fun candle(i: Int, price: Int = i + 1): Candle {
        val p = price * 100L
        return Candle(i * 60_000L, p, p, p, p, 1)
    }
    private fun bars(n: Int) = List(n) { candle(it) }
    private fun compile(body: String) = compilePine("//@version=6\nindicator(\"Lifetime\", calc_bars_count=20000)\n" +
        body.trimIndent())

    @Test fun sixFreshArraysPerBarDoNotAccumulateInRealtimeForks() {
        val script = compile("""
            var saved = array.new_int(13, 0)
            a = array.new_int()
            b = array.new_int()
            c = array.new_int()
            d = array.new_int()
            e = array.new_int()
            f = array.new_int()
            a.push(bar_index)
            b.push(a.first())
            c.push(b.first())
            d.push(c.first())
            e.push(d.first())
            f.push(e.first())
            saved.set(0, f.first())
            plot(saved.first())
        """)
        val metrics = PineExecutionMetrics()
        val context = PineSecurityContext(emptyMap()).also { it.executionMetrics = metrics }
        val runtime = PineRuntime(script, bars(20_000), instrument, Timeframe.M1, 0, 0, true, emptyMap(), {}, context)
        val plot = runtime.run().plots.single().values
        assertEquals(20_000, plot.size)
        plot.forEachIndexed { i, value -> assertEquals(i.toDouble(), value) }
        val fork = runtime.checkpoint(bars(20_001))
        assertEquals(120_000L, metrics.reclaimedHandles)
        assertEquals(120_000L, metrics.reclaimedElements)
        assertEquals(1L, metrics.copiedArrays)
        assertEquals(13L, metrics.copiedArrayElements)
        fork.step(20_000, PineBarState(last = true))
        assertEquals(20_000.0, fork.result().plots.single().values.last())
        assertEquals(19_999.0, runtime.result().plots.single().values.last())
    }

    @Test fun literalDynamicAndExpressionHistoriesSurviveRingWrapAndIndependentForks() {
        val script = compile("""
            sample(int n) => array.new_int(1, n)
            a = sample(bar_index)
            b = sample(bar_index + 10)
            old = a[1]
            lag = math.min(bar_index, 5000)
            distant = b[lag]
            computed = sample(bar_index + 20)[2]
            if not na(old)
                old.set(0, old.first() + int(close))
            plot(na(old) ? -1 : old.first())
            plot(distant.first())
            plot(na(computed) ? -1 : computed.first())
        """)
        val data = bars(10_200)
        val base = PineRuntime(script, data, instrument, Timeframe.M1, 0, 0, true, emptyMap(), {})
        val plots = base.run().plots
        data.indices.forEach { i ->
            assertEquals(if (i == 0) -1.0 else 2.0 * i, plots[0].values[i])
            assertEquals(maxOf(0, i - 5_000) + 10.0, plots[1].values[i])
            assertEquals(if (i < 2) -1.0 else i + 18.0, plots[2].values[i])
        }
        for (price in listOf(3, 7)) {
            val next = base.checkpoint(data + candle(data.size, price))
            next.step(data.size, PineBarState(realtime = true, confirmed = false, last = true))
            assertEquals(listOf(10_199.0 + price, 5_210.0, 10_218.0), next.result().plots.map { it.values.last() })
        }
    }

    @Test fun unreachableCyclesAreReleasedButMapMatrixAndSliceRootsSurvive() {
        val script = compile("""
            type Node
                array<int> data
                chart.point anchor
                Node peer
            var owners = map.new<int, Node>()
            var cells = matrix.new<Node>(1, 1)
            source = array.new_int(4, bar_index)
            window = source.slice(1, 4).slice(0, 1)
            node = Node.new(window, chart.point.now(close))
            node.peer := node
            if bar_index == 1
                owners.put(1, node)
            if bar_index == 2
                cells.set(0, 0, node)
            for i = 0 to 9
                scratch = chart.point.now(close)
            if bar_index > 2
                stored = owners.get(1)
                stored.peer.data.set(0, stored.data.first() + 1)
            plot(bar_index > 2 ? owners.get(1).data.first() : 0)
            plot(bar_index > 2 ? cells.get(0, 0).peer.anchor.price : 0)
        """)
        val data = bars(10_500)
        val runtime = PineRuntime(script, data, instrument, Timeframe.M1, 0, 0, true, emptyMap(), {})
        val plots = runtime.run().plots
        data.indices.forEach { i ->
            assertEquals(if (i > 2) i - 1.0 else 0.0, plots[0].values[i])
            assertEquals(if (i > 2) 3.0 else 0.0, plots[1].values[i])
        }
        val next = runtime.checkpoint(data + candle(data.size))
        next.step(data.size, PineBarState(last = true))
        assertEquals(listOf(10_499.0, 3.0), next.result().plots.map { it.values.last() })
    }

    @Test fun varipCarriesThroughRepeatedOpenBarTicksWithoutCommittingOrdinaryFields() {
        val script = compile("""
            type Entry
                int regular = 0
                varip int live = 0
            var entry = Entry.new()
            varip slots = array.new<Entry>()
            if barstate.isfirst
                slots.push(entry)
            transient = Entry.new()
            current = slots.first()
            current.regular += 1
            current.live += 1
            plot(entry.regular)
            plot(entry.live)
        """)
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val history = bars(10_010)
        fun tick(i: Int, confirmed: Boolean = false) = assertNotNull(session.update(
            history + candle(history.size, i), true, confirmed)).plots.map { it.values.last() }
        assertEquals(listOf(10_011.0, 10_011.0), tick(1))
        assertEquals(listOf(10_011.0, 10_012.0), tick(2))
        assertEquals(listOf(10_011.0, 10_013.0), tick(3, true))
        val next = assertNotNull(session.update(history + candle(history.size, 3) + candle(history.size + 1), true, false))
        assertEquals(listOf(10_012.0, 10_014.0), next.plots.map { it.values.last() })
    }

    @Test fun lowerTimeframeColumnsRecycleWithNoLossOfIntrabarsOrHistoricalArrays() {
        val script = compile("""
            [a, b, c, d, e, f] = request.security_lower_tf("", "1", [close, high, low, open, volume, time], calc_bars_count=20000)
            prior = a[1]
            plot(a.first() + b.last() + c.first() + d.last() + e.sum() + f.size())
            plot(na(prior) ? -1 : prior.last())
        """)
        val minutes = bars(20_000)
        val chart = minutes.filterIndexed { i, _ -> i % 5 == 0 }
        val feeds = PineSecurityContext(mapOf(Timeframe.M1 to minutes), replay = true, asOf = 20_000 * 60_000L)
        val plots = runPine(script, chart, instrument, Timeframe.M5, security = feeds).plots
        assertEquals(4_000, plots.first().values.size)
        chart.indices.forEach { i ->
            assertEquals(20.0 * i + 22.0, plots[0].values[i])
            assertEquals(if (i == 0) -1.0 else 5.0 * i, plots[1].values[i])
        }
    }

    @Test fun repeatedHigherTimeframeImportsRetainIdentityAcrossCollections() {
        val script = compile("""
            x = request.security("", "5", array.from(0))
            scratch = array.new_int(4500, 0)
            if not na(x)
                x.set(0, x.first() + 1)
            plot(na(x) ? 0 : x.first())
        """)
        val minutes = bars(100)
        val context = PineSecurityContext(mapOf(Timeframe.M5 to minutes.filterIndexed { i, _ -> i % 5 == 0 }))
        val values = runPine(script, minutes, instrument, Timeframe.M1, security = context).plots.single().values
        minutes.indices.forEach { i -> assertEquals(if (i < 4) 0.0 else (i - 4) % 5 + 1.0, values[i]) }
    }

    @Test fun extendedSeriesFitThroughTheLastLiveBarAndRemainBounded() {
        val script = compile("""
            var values = array.new_int()
            values.unshift(bar_index)
            plot(values.first() + values.last() + values.size())
        """)
        val n = MAX_PINE_EXTENDED_BARS + LIVE_HISTORY_HEADROOM
        val runtime = PineRuntime(script, bars(n + 1), instrument, Timeframe.M1, 0, 0, true, emptyMap(), {})
        for (i in 0 until n) runtime.step(i, historicalPineBar)
        assertEquals(2.0 * n - 1, runtime.result().plots.single().values[n - 1])
        val error = assertFailsWith<PineException> { runtime.step(n, PineBarState(last = true)) }
        assertTrue(error.detail.contains("数组容量"))
    }

    @Test fun shortLivedArraysReuseRemainingSpaceNearTheAggregateLimit() {
        val script = compile("""
            type Cell
                array<int> values
            var owners = array.new<Cell>()
            if bar_index < 19
                owners.push(Cell.new(array.new_int(5000, 1)))
            scratch = array.new_int(4000, bar_index)
            plot(owners.first().values.first() + scratch.last())
        """)
        val plots = runPine(script, bars(60), instrument, Timeframe.M1).plots
        assertEquals((1..60).map { it.toDouble() }, plots.single().values.toList())
    }

    @Test fun retainedDataAndExcessiveSingleBarWorkStillHitLimits() {
        val live = compile("""
            type Cell
                array<int> numbers
            var owners = array.new<Cell>()
            owners.push(Cell.new(array.new_int(5000, 1)))
            plot(owners.size())
        """)
        val failure = assertFailsWith<PineException> { runPine(live, bars(21), instrument, Timeframe.M1) }
        assertTrue(failure.detail.contains("数组总量"))
        val loop = compile("while true\n    a = array.new_int(1)\nplot(1)")
        val stopped = assertFailsWith<PineException> { runPine(loop, bars(2), instrument, Timeframe.M1) }
        assertTrue(stopped.detail.contains("计算量"))
    }
}
