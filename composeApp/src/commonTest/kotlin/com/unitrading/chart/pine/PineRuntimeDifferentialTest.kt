package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class PineRuntimeDifferentialTest {
    private val instrument = Instrument("TEST", "Test", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private val script = compilePine("""
        //@version=6
        indicator("Batch drawing state", overlay=true, max_boxes_count=20, max_lines_count=20, max_labels_count=20)
        type Region
            int visits = 0
            box area = na
            line edge = na
            label tag = na
        var Region region = Region.new()
        Region alias = region
        if bar_index % 4 == 0
            if not na(alias.area)
                box.delete(alias.area)
                line.delete(alias.edge)
                label.delete(alias.tag)
            alias.area := box.new(bar_index, high, bar_index + 1, low)
            alias.edge := line.new(bar_index, open, bar_index + 1, close)
            alias.tag := label.new(bar_index, close, "Start")
        alias.visits += 1
        box.set_top(region.area, high)
        box.set_right(region.area, bar_index + 1)
        line.set_xy2(region.edge, bar_index + 1, close)
        label.set_xy(region.tag, bar_index, close)
        label.set_text(region.tag, str.tostring(region.visits))
        int visits = region.visits
        varip int ticks = 0
        if barstate.isnew
            ticks := 0
        ticks += 1
        plot(visits)
        plot(visits[1])
        plot(ta.ema(close, 3))
        plot(ticks)
    """.trimIndent())

    private fun session() = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())

    private fun candles(): List<Candle> {
        val prices = Random(601)
        var close = 12_000L
        return List(72) { index ->
            val open = close
            close += prices.nextInt(-10, 11) * 25
            Candle(index * Timeframe.M1.millis, open, maxOf(open, close) + 25, minOf(open, close) - 25,
                close, (index + 1).toLong())
        }
    }

    @Test fun randomBatchBoundariesPreserveDrawingLifetimesAndAliasedObjectState() {
        val bars = candles()
        val historical = runPine(script, bars, instrument, Timeframe.M1)
        repeat(24) { seed ->
            val batchSizes = Random(seed)
            val batched = session()
            val sequential = session()
            var count = 5

            fun compare(current: List<Candle>, confirmed: Boolean, context: String): PineResult {
                val reference = assertNotNull(sequential.update(current, true, confirmed))
                val result = assertNotNull(batched.update(current, true, confirmed))
                val message = "seed=$seed rows=${current.size} $context"
                assertEquals(reference.plots.map { it.values.toList() }, result.plots.map { it.values.toList() }, message)
                assertEquals(reference.drawings, result.drawings, message)
                assertEquals(current.size.toDouble(), result.plots[0].values.last(), message)
                assertEquals(1, result.drawings.filterIsInstance<PineDrawing.Box>().size, message)
                assertEquals(1, result.drawings.filterIsInstance<PineDrawing.Line>().size, message)
                val tag = result.drawings.filterIsInstance<PineDrawing.Label>().single()
                assertEquals(current.size.toString(), tag.text, message)
                return result
            }

            compare(bars.take(count), confirmed = false, "initial open")
            while (count < bars.size) {
                val next = minOf(count + batchSizes.nextInt(1, 10), bars.size)
                for (size in count + 1 until next) {
                    assertNotNull(sequential.update(bars.take(size), true, true))
                }
                val open = bars.take(next)
                val first = compare(open, confirmed = false, "batch arrives")
                assertEquals(1.0, first.plots[3].values.last())
                val last = open.last()
                val tick = open.dropLast(1) + last.copy(high = last.high + 75, close = last.close + 25, volume = (last.volume ?: 0L) + 4)
                val updated = compare(tick, confirmed = false, "forming candle tick")
                assertEquals(2.0, updated.plots[3].values.last())
                if (batchSizes.nextBoolean() || next == bars.size) {
                    val closed = compare(open, confirmed = true, "explicit close")
                    assertEquals(3.0, closed.plots[3].values.last())
                }
                count = next
            }
            val restored = compare(bars, confirmed = true, "final result")
            assertEquals(historical.plots.take(3).map { it.values.toList() }, restored.plots.take(3).map { it.values.toList() }, "seed=$seed closed series")
            assertEquals(historical.drawings, restored.drawings, "seed=$seed closed drawings")
        }
    }
}
