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
import kotlin.test.assertTrue

class PineIndicatorPackTest {
    @Test fun everyPackagedIndicatorCompilesAndDrawsOnPriceFixtures() = runTest {
        val pack = PineIndicatorPack()
        val entries = pack.entries()
        assertEquals(67, entries.map { it.id }.toSet().size)
        val official = entries.filter { it.tradingViewId != null }
        assertEquals(66, official.size)
        assertTrue(official.all { it.version != null && it.license == "MPL-2.0" })
        assertEquals("CC-BY-NC-SA-4.0", (entries - official.toSet()).single().license)

        val instrument = Instrument("ES", "S&P 500 Futures", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 12_500_000)
        val timeframes = listOf(Timeframe.M1, Timeframe.M5, Timeframe.H1, Timeframe.D1)
        val feeds = timeframes.associateWith { frame ->
            List(450) { index ->
                val open = 520_000L + (sin(index * 0.091) * 4_000 + 12 * index).roundToLong()
                val close = open + (sin(index * 1.62) * 225).roundToLong()
                Candle(1_754_307_600_000L + index * frame.millis, open, maxOf(open, close) + 25 + index % 5 * 25,
                    minOf(open, close) - 50, close, 200L + (index * 147 % 3100))
            }
        }
        val libraryPack = PineLibraryPack()
        for (entry in entries) {
            val source = pack.source(entry)
            val script = compilePine(source, stagePineLibraries(source, emptyMap(), libraryPack::source))
            val results = timeframes.map { frame ->
                runPine(script, feeds.getValue(frame), instrument, frame, security = PineSecurityContext(feeds, instruments = listOf(instrument)))
            }
            assertTrue(results.any { result ->
                result.plots.any { it.values.any(Double::isFinite) } || result.drawings.isNotEmpty() ||
                    result.marks.isNotEmpty() || result.candlePlots.isNotEmpty() ||
                    result.priceTables.isNotEmpty() || result.paneTables.isNotEmpty()
            }, "${entry.title} should draw on at least one fixture")
        }
    }
}
