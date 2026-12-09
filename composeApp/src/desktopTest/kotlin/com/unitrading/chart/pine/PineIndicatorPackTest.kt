package com.unitrading.chart.pine

import com.unitrading.app.PineIndicatorPack
import com.unitrading.app.PineLibraryPack
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.test.runTest
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PineIndicatorPackTest {
    @Test fun everyPackagedIndicatorCompilesAndDrawsOnPriceFixtures() = runTest {
        val pack = PineIndicatorPack()
        val entries = pack.entries()
        assertEquals(68, entries.map { it.id }.toSet().size)
        val official = entries.filter { it.tradingViewId != null }
        assertEquals(66, official.size)
        assertTrue(official.all { it.version != null && it.license == "MPL-2.0" })
        assertEquals(mapOf("fvg-mtf-v6" to "CC-BY-NC-SA-4.0", "smt-divergence" to "MPL-2.0"),
            (entries - official.toSet()).associate { it.id to it.license })

        val instrument = Instrument("ES", "S&P 500 Futures", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 12_500_000)
        val timeframes = listOf(Timeframe.M1, Timeframe.M5, Timeframe.H1, Timeframe.D1)
        val feeds = timeframes.associateWith { frame ->
            // Replay must have the beginning of the daily calendar buckets it will aggregate.
            val firstBar = if (frame == Timeframe.D1) 1_735_689_600_000L else 1_754_307_600_000L
            List(450) { index ->
                val open = 520_000L + (sin(index * 0.091) * 4_000 + 12 * index).roundToLong()
                val close = open + (sin(index * 1.62) * 225).roundToLong()
                Candle(firstBar + index * frame.millis, open, maxOf(open, close) + 25 + index % 5 * 25,
                    minOf(open, close) - 50, close, 200L + (index * 147 % 3100))
            }
        }
        val comparison = instrument.copy(symbol = "@MNQ", isContinuous = true)
        val comparisonFeeds = feeds.map { (frame, candles) ->
            (comparison.symbol to frame) to candles.mapIndexed { index, candle ->
                val offset = 1_700_000L + (sin(index * 0.16) * 5_500).roundToLong()
                candle.copy(open = candle.open + offset, high = candle.high + offset, low = candle.low + offset,
                    close = candle.close + offset)
            }
        }.toMap()
        val libraryPack = PineLibraryPack()
        for (entry in entries) {
            val source = pack.source(entry)
            val script = compilePine(source, stagePineLibraries(source, emptyMap(), libraryPack::source))
            val results = timeframes.map { frame ->
                runPine(script, feeds.getValue(frame), instrument, frame,
                    security = PineSecurityContext(feeds, instruments = listOf(instrument, comparison), crossFeeds = comparisonFeeds))
            }
            val liveFrame = Timeframe.M5
            val bars = feeds.getValue(liveFrame)
            val closeTime = bars.last().timeMs + liveFrame.millis
            val contextualFeed = PineSecurityContext(feeds, asOf = closeTime, instruments = listOf(instrument, comparison),
                crossFeeds = comparisonFeeds)
            val live = PineRealtimeSession(script, instrument, liveFrame, 0, 0, emptyMap())
            assertEquals(script.title, assertNotNull(live.update(bars, realtime = true, lastConfirmed = false,
                security = contextualFeed), entry.id).title)
            val revised = bars.dropLast(1) + bars.last().copy(close = bars.last().open)
            assertEquals(script.title, assertNotNull(live.update(revised, realtime = true, lastConfirmed = false,
                security = contextualFeed), entry.id).title)
            val instant = bars.last().timeMs
            val replay = PineSecurityContext(feeds, replay = true, asOf = instant, instruments = listOf(instrument, comparison),
                crossFeeds = comparisonFeeds)
            val replayed = try {
                runPine(script, bars.dropLast(1), instrument, liveFrame, security = replay)
            } catch (error: PineException) {
                throw AssertionError("${entry.id} failed on the bounded replay fixture", error)
            }
            assertEquals(script.title, replayed.title, entry.id)
            assertTrue(results.any { result ->
                result.plots.any { it.values.any(Double::isFinite) } || result.drawings.isNotEmpty() ||
                    result.marks.isNotEmpty() || result.candlePlots.isNotEmpty() ||
                    result.priceTables.isNotEmpty() || result.paneTables.isNotEmpty()
            }, "${entry.title} should draw on at least one fixture")
        }
    }
}
