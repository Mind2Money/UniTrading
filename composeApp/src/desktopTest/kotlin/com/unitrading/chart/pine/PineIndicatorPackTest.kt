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
    @Test fun packagedVwapRestartsBySessionAndKeepsWeeklyBandsAcrossTheDailyBoundary() = runTest {
        val pack = PineIndicatorPack()
        val entry = pack.entries().single { it.id == "volume-weighted-average-price" }
        val script = compilePine(pack.source(entry))
        val monday = 1_796_601_600_000L // 2026-12-07 UTC
        val offsets = listOf(0L, 60_000L, Timeframe.D1.millis, Timeframe.D1.millis + 60_000L)
        val values = listOf(10_000L, 11_000L, 12_000L, 13_000L)
        val volumes = listOf(1L, 3L, 2L, 2L)
        val bars = values.indices.map { i -> Candle(monday + offsets[i], values[i], values[i], values[i], values[i], volumes[i]) }
        val instrument = Instrument("VWAP_FIXTURE", "VWAP", "Stock", 2, tickValueMicrosPerLot = 1)
        val session = runPine(script, bars, instrument, Timeframe.M1)
        assertEquals(listOf(100.0, 107.5, 120.0, 125.0), session.plots.single { it.title == "VWAP" }.values.toList())

        val overrides = mapOf(script.inputs.single { it.title == "Anchor Period" }.key to "Week",
            script.inputs.single { it.title == "Bands Calculation Mode" }.key to "Percentage")
        val weekly = runPine(script, bars, instrument, Timeframe.M1, inputOverrides = overrides)
        assertEquals(116.25, weekly.plots.single { it.title == "VWAP" }.values.last(), 1e-10)
        assertEquals(117.4125, weekly.plots.single { it.title == "Upper Band #1" }.values.last(), 1e-10)
        assertEquals(115.0875, weekly.plots.single { it.title == "Lower Band #1" }.values.last(), 1e-10)
    }

    @Test fun everyPackagedIndicatorCompilesAndDrawsOnPriceFixtures() = runTest {
        val pack = PineIndicatorPack()
        val entries = pack.entries()
        assertTrue(entries.isNotEmpty())
        val byId = entries.associateBy { it.id }
        assertEquals(entries.size, byId.size)
        assertTrue(entries.all { it.id.isNotBlank() && it.license.isNotBlank() })
        val official = entries.filter { it.tradingViewId != null }
        assertTrue(official.isNotEmpty())
        assertTrue(official.all { it.version != null && it.license == "MPL-2.0" })
        assertEquals("CC-BY-NC-SA-4.0", byId.getValue("fvg-mtf-v6").license)
        assertEquals("MPL-2.0", byId.getValue("smt-divergence").license)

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
        var modified = 0
        val withoutAlternatives = mutableListOf<String>()
        for (entry in entries) {
            val source = pack.source(entry)
            val libraries = stagePineLibraries(source, emptyMap(), libraryPack::source)
            val script = compilePine(source, libraries)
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
            val freshScript = compilePine(source, libraries)
            val default = runPine(script, bars, instrument, liveFrame, security = contextualFeed)
            val reloaded = runPine(freshScript, bars, instrument, liveFrame, security = contextualFeed)
            assertSameResult(default, reloaded, entry.id)

            val alternative = script.inputs.firstNotNullOfOrNull { spec ->
                alternativeValue(spec)?.let { spec.key to it }
            }
            if (alternative != null) {
                val overrides = mapOf(alternative)
                assertEquals(null, pineInputError(script, overrides), entry.id)
                val revisedLive = PineRealtimeSession(freshScript, instrument, liveFrame, 0, 0, overrides)
                val revisedHistory = assertNotNull(revisedLive.update(bars, realtime = false, lastConfirmed = true,
                    security = contextualFeed), entry.id)
                val rebuilt = runPine(script, bars, instrument, liveFrame, 0, 0, inputOverrides = overrides, security = contextualFeed)
                assertSameResult(rebuilt, revisedHistory, entry.id)
                assertEquals(script.title, assertNotNull(revisedLive.update(revised, realtime = true, lastConfirmed = false,
                    security = contextualFeed), entry.id).title)
                modified++
            } else {
                withoutAlternatives += entry.id
            }
            assertTrue(results.any { result ->
                result.plots.any { it.values.any(Double::isFinite) } || result.drawings.isNotEmpty() ||
                    result.marks.isNotEmpty() || result.candlePlots.isNotEmpty() ||
                    result.priceTables.isNotEmpty() || result.paneTables.isNotEmpty()
            }, "${entry.title} should draw on at least one fixture")
        }
        assertTrue(modified > 0)
        println("Pine indicator pack: ${entries.size} entries, $modified parameter updates, no alternate fixture: " +
            withoutAlternatives.joinToString())
    }

    private fun assertSameResult(expected: PineResult, actual: PineResult, indicator: String) {
        assertEquals(expected.title, actual.title, indicator)
        assertEquals(expected.plots.map { it.values.toList() }, actual.plots.map { it.values.toList() }, indicator)
        assertEquals(expected.drawings, actual.drawings, indicator)
        assertEquals(expected.marks, actual.marks, indicator)
        assertEquals(expected.priceTables, actual.priceTables, indicator)
        assertEquals(expected.paneTables, actual.paneTables, indicator)
    }

    private fun alternativeValue(spec: PineInputSpec): String? {
        if (!spec.enabled(emptyMap()) || spec.key == PINE_CALCULATED_BARS_INPUT) return null
        val candidates = when (spec.kind) {
            PineInputKind.BOOL -> listOf((spec.defaultValue != "true").toString())
            PineInputKind.ENUM -> spec.enumOptions.map { "${it.typeName}.${it.member}" }
            PineInputKind.SOURCE -> pineSourceOptions
            PineInputKind.INT, PineInputKind.FLOAT, PineInputKind.PRICE -> {
                val initial = spec.defaultValue.toDoubleOrNull() ?: return null
                val step = spec.step ?: 1.0
                spec.numericOptions.ifEmpty { listOf(if (initial > step) initial - step else initial + step) }
                    .map(spec::numericOptionText)
            }
            PineInputKind.TIMEFRAME -> listOf("5", "60", "1D")
            else -> spec.stringOptions
        }
        val initial = spec.parse(spec.defaultValue)
        return candidates.firstOrNull { candidate -> spec.parse(candidate)?.let { it != initial } == true }
    }
}
