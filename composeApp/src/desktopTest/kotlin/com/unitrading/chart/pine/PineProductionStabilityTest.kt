package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PineProductionStabilityTest {
    private val chart = Instrument("STRESS", "Local fixture", "Stock", 2, tickValueMicrosPerLot = 1)
    private val peers = listOf(chart.copy(symbol = "PEER"), chart.copy(symbol = "OTHER"))
    private val frames = listOf(Timeframe.M5, Timeframe.ofMinutes(15))
    private val minute = Timeframe.M1.millis

    private fun sample(count: Int): List<Candle> {
        val random = Random(36_031 + count)
        var price = 520_000L
        return List(count) { i ->
            val open = price
            price += random.nextInt(-4, 5) * 25L
            Candle(i * minute, open, maxOf(price, open) + 25, minOf(price, open) - 25, price, random.nextLong(1, 800))
        }
    }

    private fun compile(limit: Int) = compilePine("""
        //@version=6
        indicator("Production stability", calc_bars_count=$limit, overlay=true, max_labels_count=60)
        type State
            array<float> recent
            map<string, float> sizes
            float mean
        adjustment = input.int(1, "Adjustment", minval=1, maxval=5)
        var State state = State.new(array.new<float>(), map.new<string, float>(), na)
        state.recent.push(close)
        if state.recent.size() > 7
            state.recent.shift()
        state.mean := array.avg(state.recent)
        state.sizes.put("mean", state.mean + adjustment)
        var array<label> retained = array.new<label>()
        if bar_index % 73 == 0
            retained.push(label.new(bar_index, high, "Pivot"))
            if retained.size() > 12
                label.delete(retained.shift())
        symbol = bar_index % 2 == 0 ? "PEER" : "OTHER"
        period = bar_index % 3 == 0 ? "15" : "5"
        other = request.security(symbol, period, close[1], lookahead=barmerge.lookahead_on)
        plot(state.sizes.get("mean"), "Rolling mean")
        plot(other, "Previous target close")
        plot(retained.size(), "Drawings")
    """.trimIndent())

    private fun feeds(bars: List<Candle>) = buildMap {
        for ((i, peer) in peers.withIndex()) for (frame in frames) {
            val offset = (i + 1) * 550_000L
            val values = bars.chunked(frame.seconds / Timeframe.MINUTE).map { group ->
                val first = group.first()
                Candle(first.timeMs, first.open + offset, group.maxOf { it.high } + offset,
                    group.minOf { it.low } + offset, group.last().close + offset, group.sumOf { it.volume ?: 0 })
            }
            put(peer.symbol to frame, values)
        }
    }

    @Test fun seededHistoryReconnectCorrectionsAndReplayStayIsolatedAtProductionSizes() {
        for (count in listOf(5_000, 10_000, 20_000)) {
            val bars = sample(count)
            val script = compile(count)
            val overrides = mapOf(script.inputs.first { it.title == "Adjustment" }.key to "3")
            val feed = feeds(bars)
            val cache = PineTargetCache()
            fun context(asOf: Long? = null, replay: Boolean = false, source: Map<Pair<String, Timeframe>, List<Candle>> = feed) =
                PineSecurityContext(emptyMap(), replay = replay, asOf = asOf, instruments = peers, crossFeeds = source, targetCache = cache)
            val historical = runPine(script, bars, chart, Timeframe.M1, security = context())
            val separateChart = runPine(script, bars, chart.copy(symbol = "SECOND"), Timeframe.M1,
                inputOverrides = overrides, security = PineSecurityContext(emptyMap(), instruments = peers, crossFeeds = feed,
                    targetCache = PineTargetCache()))
            for (index in bars.indices) {
                val mean = (maxOf(0, index - 6)..index).map { bars[it].close / 100.0 }.average()
                assertEquals(mean + 1.0, historical.plots[0].values[index], 1e-8)
                assertEquals(mean + 3.0, separateChart.plots[0].values[index], 1e-8)
                val period = if (index % 3 == 0) 15 else 5
                val preceding = index / period * period - 1
                if (preceding >= 0) {
                    val price = bars[preceding].close + (if (index % 2 == 0) 550_000 else 1_100_000)
                    assertEquals(price / 100.0, historical.plots[1].values[index])
                } else assertTrue(historical.plots[1].values[index].isNaN())
            }
            assertEquals(12, historical.drawings.size)
            assertEquals(historical.drawings, separateChart.drawings)

            val live = PineRealtimeSession(script, chart, Timeframe.M1, 0, 0, emptyMap())
            checkNotNull(live.update(bars.dropLast(6), true, true, context()))
            var last = assertNotNull(live.update(bars, true, false, context(bars.last().timeMs + 200)))
            val before = last.plots[0].values.dropLast(1)
            for (i in 1..24) {
                val price = bars.last().close + i * 25
                val tick = bars.dropLast(1) + bars.last().copy(close = price, high = maxOf(price, bars.last().high))
                last = assertNotNull(live.update(tick, true, false, context(bars.last().timeMs + 200 + i)))
                assertEquals(before, last.plots[0].values.dropLast(1))
                assertEquals(tick.takeLast(7).map { it.close / 100.0 }.average() + 1.0, last.plots[0].values.last(), 1e-8)
                assertEquals(12, last.drawings.size)
            }
            val repair = bars.toMutableList().also { group ->
                val slot = group.lastIndex - 500
                group[slot] = group[slot].copy(close = group[slot].close + 425, high = group[slot].high + 425)
            }
            val repaired = assertNotNull(live.update(repair, true, true, context(bars.last().timeMs + minute)))
            val rebuilt = runPine(script, repair, chart, Timeframe.M1, security = context(bars.last().timeMs + minute))
            assertEquals(rebuilt.plots[0].values.toList(), repaired.plots[0].values.toList())
            assertEquals(rebuilt.drawings, repaired.drawings)

            val limit = (count / 2 / 15) * 15
            val now = bars[limit].timeMs
            val poisonedFuture = feed.mapValues { (_, values) -> values.map { bar ->
                if (bar.timeMs >= now) bar.copy(close = 9_999_999, high = 9_999_999) else bar
            } }
            val replay = runPine(script, bars.take(limit), chart, Timeframe.M1, security = context(now, replay = true))
            val replayAfterSeek = runPine(script, bars.take(limit), chart, Timeframe.M1,
                security = context(now, replay = true, source = poisonedFuture))
            assertEquals(replay.plots[1].values.toList(), replayAfterSeek.plots[1].values.toList())
            assertEquals(replay.drawings, replayAfterSeek.drawings)
            assertNull(live.update(emptyList(), true, false, context(now)))
            cache.clear()
            assertEquals(0L, cache.checkpointBytes)
            val added = assertNotNull(live.update(bars, true, true, context()))
            assertEquals(historical.plots[0].values.toList(), added.plots[0].values.toList())
        }
    }
}
