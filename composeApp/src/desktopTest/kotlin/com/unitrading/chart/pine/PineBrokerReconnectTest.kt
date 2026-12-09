package com.unitrading.chart.pine

import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.rithmic.RithmicBrokerTest
import com.unitrading.tradovate.HistoryPreloadTest
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/** The broker decodes and backfills the feed, then the existing Pine session consumes it with a warm target cache. */
class PineBrokerReconnectTest {
    private val minute = Timeframe.M1.millis
    private val anchor = Instant.parse("2026-12-01T15:00:00Z").toEpochMilliseconds()
    private val from = anchor - 25 * minute
    private val symbol = "MESZ6"
    private val script = compilePine("""
        //@version=6
        indicator("Reconnect recovery", overlay=true, max_boxes_count=80, max_lines_count=80, max_labels_count=80)
        completed = request.security("", "5", close, gaps=barmerge.gaps_on)
        var float confirmed = na
        if not na(completed)
            confirmed := completed
        developing = request.security("", "5", close)
        plot(confirmed)
        plot(ta.ema(confirmed, 3))
        plot(developing)
        if barstate.isconfirmed and not na(confirmed)
            box.new(time, confirmed + 0.25, time + 60000, confirmed - 0.25, xloc=xloc.bar_time)
            line.new(time, confirmed, time + 60000, confirmed, xloc=xloc.bar_time)
            label.new(time, confirmed, str.tostring(confirmed), xloc=xloc.bar_time)
    """.trimIndent())

    @Test fun tradovateBackfillRestoresConfirmedPineStateWithoutFreezingLiveValues() = runTest {
        val timeline = Timeline(electronic = false)
        HistoryPreloadTest().capturePineReconnect(this, symbol, anchor, timeline::capture)
        timeline.verify()
    }

    @Test fun rithmicBackfillRestoresConfirmedPineStateWithoutFreezingLiveValues() = runTest {
        val timeline = Timeline(electronic = true)
        RithmicBrokerTest().capturePineReconnect(this, symbol, anchor, timeline::capture)
        timeline.verify()
    }

    private data class Frame(val chart: List<Candle>, val higher: List<Candle>, val clock: Long,
        val lastConfirmed: Boolean, val result: PineResult)

    private inner class Timeline(private val electronic: Boolean) {
        private lateinit var instrument: Instrument
        private val session by lazy { PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap()) }
        private val targetCache = PineTargetCache()
        private val frames = linkedMapOf<String, Frame>()

        private fun security(feed: List<Candle>, clock: Long, cache: PineTargetCache? = null) =
            PineSecurityContext(mapOf(Timeframe.M5 to feed), electronic = electronic, asOf = clock, targetCache = cache)

        fun capture(phase: String, broker: BrokerPlugin, clock: Long) {
            if (frames.isEmpty()) instrument = broker.instruments.single { it.symbol == symbol }
            val chart = broker.history(symbol, Timeframe.M1).filter { it.timeMs >= from }
            val higher = broker.history(symbol, Timeframe.M5).filter { it.timeMs >= from - 4 * Timeframe.M5.millis }
            assertTrue(chart.isNotEmpty() && higher.isNotEmpty(), "$phase must supply both broker series")
            val confirmed = pineSecurityWindow(chart.last(), Timeframe.M1, instrument, false, electronic).end <= clock
            val result = assertNotNull(session.update(chart, true, confirmed, security(higher, clock, targetCache)), phase)
            frames[phase] = Frame(chart, higher, clock, confirmed, result)
        }

        fun verify() {
            val before = frames.getValue("before")
            val recovered = frames.getValue("recovered")
            val firstTick = frames.getValue("first tick")
            val secondTick = frames.getValue("second tick")
            val missing = (1L..6L).map { anchor + it * minute }
            assertTrue(before.chart.none { it.timeMs in missing }, "The recovery fixture must actually miss these bars")
            assertEquals(missing, recovered.chart.filter { it.timeMs in missing }.map { it.timeMs }, "Every missing minute must be backfilled once")
            for (time in missing) {
                val expected = if (time < anchor + Timeframe.M5.millis) "5501.50" else "5500.25"
                assertEquals(instrument.parsePrice(expected), recovered.chart.single { it.timeMs == time }.close, "Recovered close at $time")
            }

            // The target close becomes visible on the final minute of its five-minute window.
            val confirmedAt = anchor + Timeframe.M5.millis - minute
            val revealedIndex = recovered.chart.indexOfFirst { it.timeMs == confirmedAt }
            assertTrue(revealedIndex >= 0)
            assertEquals(instrument.parsePrice("5501.50"), recovered.higher.single { it.timeMs == anchor }.close)
            val offlineMtf = runPine(script, recovered.chart, instrument, Timeframe.M1,
                security = security(before.higher, recovered.clock), lastBarConfirmed = recovered.lastConfirmed)
            assertNotEquals(5501.50, offlineMtf.plots[0].values[revealedIndex], "A stale target feed must miss the newly confirmed value")
            assertEquals(5501.50, recovered.result.plots[0].values[revealedIndex], "The warmed target cache must see the recovered bar")

            val stablePrefix = before.chart.takeWhile { it.timeMs + minute <= before.clock }
            assertTrue(stablePrefix.isNotEmpty())
            assertEquals(stablePrefix, recovered.chart.take(stablePrefix.size))
            assertEquals(confirmedPlots(before.result, stablePrefix.size), confirmedPlots(recovered.result, stablePrefix.size))
            assertEquals(before.result.drawings, recovered.result.drawings.filter { drawingTime(it) <= stablePrefix.last().timeMs })

            val fresh = runPine(script, recovered.chart, instrument, Timeframe.M1,
                security = security(recovered.higher, recovered.clock), lastBarConfirmed = recovered.lastConfirmed)
            assertEquals(confirmedPlots(fresh), confirmedPlots(recovered.result))
            assertEquals(fresh.drawings, recovered.result.drawings)
            assertTrue(recovered.result.drawings.any { it is PineDrawing.Box && it.left == confirmedAt.toDouble() && it.top == 5501.75 })
            assertTrue(recovered.result.drawings.any { it is PineDrawing.Line && it.x1 == confirmedAt.toDouble() && it.y1 == 5501.50 })
            assertTrue(recovered.result.drawings.any { it is PineDrawing.Label && it.x == confirmedAt.toDouble() && it.y == 5501.50 })

            assertEquals(firstTick.chart.last().timeMs, secondTick.chart.last().timeMs)
            assertFalse(firstTick.lastConfirmed)
            assertFalse(secondTick.lastConfirmed)
            assertEquals(firstTick.chart.dropLast(1), secondTick.chart.dropLast(1))
            val developingBefore = firstTick.result.plots[2].values
            val developingAfter = secondTick.result.plots[2].values
            assertEquals(developingBefore.dropLast(1), developingAfter.dropLast(1), "A quote must not repaint earlier chart bars")
            assertEquals(5500.50, developingBefore.last())
            assertEquals(5501.75, developingAfter.last(), "The unconfirmed MTF value may follow the latest tick")
            assertEquals(confirmedPlots(firstTick.result), confirmedPlots(secondTick.result))
            assertEquals(firstTick.result.drawings, secondTick.result.drawings)
        }
    }

    private fun confirmedPlots(result: PineResult, size: Int = result.plots[0].values.size) =
        result.plots.take(2).map { it.values.take(size) }

    private fun drawingTime(drawing: PineDrawing): Double = when (drawing) {
        is PineDrawing.Box -> drawing.left
        is PineDrawing.Line -> drawing.x1
        is PineDrawing.Label -> drawing.x
        else -> error("Unexpected drawing in reconnect fixture: $drawing")
    }
}
