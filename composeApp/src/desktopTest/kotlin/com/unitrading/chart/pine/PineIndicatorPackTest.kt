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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PineIndicatorPackTest {
    @Test fun packagedEmaExposesOnlyItsActiveLinesAndKeepsEachStyleKey() = runTest {
        val pack = PineIndicatorPack()
        val script = compilePine(pack.source(pack.entries().single { it.id == "exponential-moving-average" }))
        val main = script.outputSpecs(emptyMap()).single()
        assertEquals("EMA", main.title)
        assertEquals(PINE_BLUE, main.color)
        assertEquals(1, main.width)
        val smoothing = script.inputs.single { it.title == "Type" }.key
        assertEquals(2, script.outputSpecs(mapOf(smoothing to "SMA")).size)
        val withBands = script.outputSpecs(mapOf(smoothing to "SMA + Bollinger Bands"))
        assertEquals(4, withBands.size)
        assertEquals(main, withBands.first())
        assertEquals(4, withBands.map { it.id }.distinct().size)
    }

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

    @Test fun migratedMtfChannelsKeepCenteredTiedPivotsWithinTheVisibleReplayWindow() = runTest {
        val pack = PineIndicatorPack()
        val entry = pack.entries().single { it.id == "community-drceuv8c" }
        val script = compilePine(pack.source(entry) + """
            probeCount = not na(pivotvals) ? array.size(pivotvals) : 0
            plot(probeCount, "Pivot count")
            plot(probeCount > 0 ? array.get(pivotvals, 0) : na, "Most recent pivot")
        """.trimIndent())
        val instrument = Instrument("PIVOT_FIXTURE", "Pivot fixture", "Stock", 2, tickValueMicrosPerLot = 1)
        val targetFrame = Timeframe.M5
        val chartFrame = Timeframe.M1
        val targetBars = List(85) { index ->
            val phase = index % 11
            val high = 521_000L + if (phase in 3..4) 800L else phase * 50L
            val low = 518_000L - if (phase in 7..8) 800L else phase * 25L
            Candle(1_754_307_600_000L + index * targetFrame.millis, 520_000L, high, low, 520_000L, 100)
        }
        val chartBars = targetBars.flatMap { bar ->
            List(5) { minute -> bar.copy(timeMs = bar.timeMs + minute * chartFrame.millis) }
        }
        val overrides = mapOf(
            script.inputs.single { it.title == "Higher Time Frame" }.key to "5",
            script.inputs.single { it.title == "Pivot Period" }.key to "2",
            script.inputs.single { it.title == "Loopback Period" }.key to "50",
        )

        fun assertPivots(result: PineResult, available: List<Candle>) {
            val newestFirst = available.takeLast(50).asReversed()
            val expected = buildList {
                for (index in 2 until newestFirst.size - 2) {
                    val bar = newestFirst[index]
                    val neighborhood = newestFirst.subList(index - 2, index + 3)
                    if (neighborhood.all { bar.high >= it.high }) add(bar.high / 100.0)
                    if (neighborhood.all { bar.low <= it.low }) add(bar.low / 100.0)
                }
            }
            assertTrue(expected.isNotEmpty())
            assertEquals(expected.size.toDouble(), result.plots.single { it.title == "Pivot count" }.values.last())
            assertEquals(expected.first(), result.plots.single { it.title == "Most recent pivot" }.values.last())
        }

        val feeds = mapOf(targetFrame to targetBars)
        assertPivots(runPine(script, chartBars, instrument, chartFrame, inputOverrides = overrides,
            security = PineSecurityContext(feeds)), targetBars)
        val cutoff = targetBars[71].timeMs
        val replayBars = chartBars.takeWhile { it.timeMs < cutoff }
        assertPivots(runPine(script, replayBars, instrument, chartFrame, inputOverrides = overrides,
            security = PineSecurityContext(feeds, replay = true, asOf = cutoff)), targetBars.take(71))
    }

    @Test fun volumeAnalysisUsesRawVolumeForBothPocLinesAcrossEmptyRowsAndRoundedWidths() = runTest {
        val pack = PineIndicatorPack()
        val script = compilePine(pack.source(pack.entries().single { it.id == "community-lper4qca" }))
        val instrument = Instrument("VA_FIXTURE", "Volume", "Stock", 2, tickSize = 1, tickValueMicrosPerLot = 1)
        val start = 1_754_307_600_000L
        // 16 price rows, one point each. Row 0 has only sells, row 12 has buys and sells.
        // An expired bar's index (101) may also occur as a volume in a live triple.
        val bars = List(115) { i -> Candle(start + i * Timeframe.M5.millis, 10_000, 11_600, 10_000, 11_250, 203) }
        val length = script.inputs.single { it.title.trim() == "Maximum Length" }.key
        val rate = script.inputs.single { it.title == "Value Area Volume" }.key
        fun evaluate(bottom: Long, buy: Long, sell: Long, width: Int = 12, coverage: Int = 70): PineResult {
            val lower = bars.flatMap { bar ->
                val closes = listOf(10_050L, 11_250L, 11_350L, 11_250L, 11_250L)
                val sizes = listOf(bottom, buy, 0L, sell, 0L)
                closes.mapIndexed { index, close ->
                    val open = if (index == 0) bar.open else closes[index - 1]
                    Candle(bar.timeMs + index * Timeframe.M1.millis, open, maxOf(open, close), minOf(open, close), close, sizes[index])
                }
            }
            return runPine(script, bars, instrument, Timeframe.M5,
                inputOverrides = mapOf(length to width.toString(), rate to coverage.toString()),
                security = PineSecurityContext(mapOf(Timeframe.M1 to lower)))
        }
        fun checkPoc(result: PineResult, expected: Double) {
            val lines = result.drawings.filterIsInstance<PineDrawing.Line>().filter { it.extend == PineExtend.RIGHT }
            assertEquals(listOf(false, true), lines.map { it.onPrice })
            assertTrue(lines.all { it.y1 == expected && it.y2 == expected })
            assertTrue(result.paneTables.single().cells.values.any { it.text.toDoubleOrNull() == expected })
        }

        // At width 12 the higher volume (55 + 47) draws only 6 + 5 columns vs 12.
        for (width in listOf(5, 12, 50)) checkPoc(evaluate(101, 55, 47, width), 112.5)
        // From the very first row, expansion has to cross eleven empty rows.
        checkPoc(evaluate(110, 55, 47, coverage = 100), 100.5)
        checkPoc(evaluate(100, 101, 0), 112.5)
        checkPoc(evaluate(102, 55, 47, coverage = 0), 100.5)
        assertFalse(evaluate(0, 0, 0).drawings.filterIsInstance<PineDrawing.Line>().any { it.extend == PineExtend.RIGHT })
    }

    @Test fun everyPackagedIndicatorCompilesAndDrawsOnPriceFixtures() = runTest {
        val pack = PineIndicatorPack()
        val entries = pack.entries()
        assertTrue(entries.isNotEmpty())
        val byId = entries.associateBy { it.id }
        assertEquals(entries.size, byId.size)
        assertTrue(entries.all { it.id.isNotBlank() && it.license.isNotBlank() })
        val official = entries.filter { it.isBuiltIn }
        assertEquals(66, official.size)
        assertTrue(official.all { it.version != null && it.license == "MPL-2.0" })
        val community = entries.filter { it.tradingViewId?.startsWith("PUB;") == true }
        assertEquals(30, community.size)
        assertEquals(community.size, community.map { it.tradingViewId }.distinct().size)
        assertTrue(community.all { it.version != null && it.license in setOf("MPL-2.0", "GPL-3.0-only") })
        val nativeV6 = community.filter { it.upstreamPineVersion == 6 }
        assertEquals(15, nativeV6.size)
        assertEquals(15, community.count { it.upstreamPineVersion == 5 })
        assertEquals(nativeV6.size, nativeV6.map { checkNotNull(it.category) }.distinct().size)
        assertEquals(nativeV6.sortedByDescending { checkNotNull(it.tradingViewBoosts) }, nativeV6)
        val fvg = byId.getValue("fvg-mtf-v6")
        assertEquals("FVG IFVG", fvg.title)
        assertEquals("FVG IFVG", fvg.shortTitle)
        assertEquals("CC-BY-NC-SA-4.0", fvg.license)
        assertFalse("smt-divergence" in byId)

        val instrument = Instrument("ES", "S&P 500 Futures", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 12_500_000)
        val timeframes = listOf(Timeframe.M1, Timeframe.M5, Timeframe.H1, Timeframe.D1)
        val feeds = (timeframes + listOf(Timeframe.ofSeconds(1), Timeframe.M15, Timeframe.ofMinutes(240))).associateWith { frame ->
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
            val styles = script.outputSpecs(emptyMap())
            assertEquals(styles.size, styles.map { it.id }.distinct().size, entry.id)
            if (entry.isBuiltIn) {
                assertTrue(styles.isNotEmpty() || script.inputs.any { it.kind == PineInputKind.COLOR }, entry.id)
            }
            assertEquals(6, script.program.version, entry.id)
            if (entry == fvg) assertEquals(entry.title, script.title)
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
            if (entry.id == "community-go0gmpjm") {
                val unavailable = default.priceTables.single()
                assertEquals("Unavailable", unavailable.cells[unavailable.columns + 1]?.text)
                val symbol = script.inputs.single { it.title == "Symbol 1" }
                val available = runPine(script, bars, instrument, liveFrame,
                    inputOverrides = mapOf(symbol.key to comparison.symbol), security = contextualFeed).priceTables.single()
                assertEquals(comparison.symbol, available.cells[available.columns]?.text)
                assertTrue(available.cells[available.columns + 1]?.text in setOf("Bullish", "Bearish"))
            }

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
            val visibleResults = if (entry.id == "community-l80flxda") {
                val anchorIndex = bars.size / 2
                val timestamp = script.inputs.single { it.title == "Breakout Time" }
                val price = script.inputs.single { it.title == "Long Breakout Price" }
                assertTrue(timestamp.confirm && price.confirm)
                val anchored = runPine(script, bars, instrument, liveFrame, inputOverrides =
                    mapOf(timestamp.key to bars[anchorIndex].timeMs.toString(), price.key to "5200.25"))
                val line = anchored.plots.single { it.title == "Long Breakout Price" }.values
                assertTrue(line.take(anchorIndex).all(Double::isNaN))
                assertEquals(5200.25, line[anchorIndex])
                results + anchored
            } else results
            assertTrue(visibleResults.any { result ->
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
