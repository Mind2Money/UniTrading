package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.pine.*
import kotlinx.serialization.json.Json
import kotlin.test.*

class PineOutputStyleTest {
    private val instrument = Instrument("TEST", "Test", "Stock", 2, tickValueMicrosPerLot = 1)
    private val bars = List(4) { Candle(1_760_000_000_000L + it * 60_000L, 100, 120, 90, 110, 1) }

    @Test fun styleChangesAreLocalToOneInstanceAndOutputIncludingReplayAndLegend() {
        val source = """
            //@version=6
            indicator("Two averages", overlay=true)
            plot(ta.ema(close, 2), "Average", color.blue)
            plot(ta.ema(close, 3), "Average", color.green)
            plot(close, "Internal", display=display.none)
            plot(close, "Locked", editable=false)
            hline(1, "Level", color.red, hline.style_dotted, 2)
            alertcondition(close > 0, "Test", "Test")
        """.trimIndent()
        val script = compilePine(source)
        val specs = script.outputSpecs(emptyMap())
        assertEquals(listOf("Average", "Average", "Level"), specs.map { it.title })
        assertEquals(3, specs.map { it.id }.distinct().size)
        assertEquals(PineStroke.DOTTED, specs.last().pattern)
        val style = PineOutputStyle(0x805AD5, 4, IndicatorLinePattern.DASHED)
        val original = IndicatorConfig("first", IndicatorKind.PINE, pineSource = source)
        val changed = original.copy(id = "second", pineStyles = mapOf(specs.first().id to style, specs.last().id to style))
        val restored = Json.decodeFromString<IndicatorConfig>(Json.encodeToString(changed))
        assertEquals(changed, restored)
        restored.validate()
        assertFailsWith<IllegalArgumentException> { original.copy(pineStyles = mapOf(0 to style.copy(width = 6))).validate() }
        for (replay in listOf(false, true)) {
            val result = runPine(script, bars, instrument, Timeframe.M1, security = PineSecurityContext(emptyMap(), replay = replay))
            val run = ChartPineRun(result, candles = bars)
            val panels = mergeChartIndicators(listOf(original, restored), emptyList(),
                mapOf(original.id to run, restored.id to run), bars)
            val first = panels.first().pine!!.result
            val second = panels.last().pine!!.result
            assertEquals(1f, first.plots.first().width)
            val average = second.plots.first()
            assertEquals(4f, average.width)
            assertEquals(PineStroke.DASHED, average.pattern)
            assertSame(first.plots.first().values, average.values)
            assertSame(first.plots[1], second.plots[1])
            assertSame(result.alerts, second.alerts)
            assertEquals("#805ad5", panels.last().readout(bars.lastIndex, instrument).values.first().second)
            assertNotEquals("#805ad5", panels.first().readout(bars.lastIndex, instrument).values.first().second)
            assertEquals(0xFF805AD5.toInt(), second.levels.single().color)
            assertEquals(4f, second.levels.single().width)
            assertEquals(PineStroke.DASHED, second.levels.single().pattern)
            val forced = result.withOutputStyles(result.plots.associate { it.id to style })
            assertSame(result.plots[2], forced.plots[2])
            assertSame(result.plots[3], forced.plots[3])
        }
    }

    @Test fun changingWidthKeepsDynamicColorsAndOverridingRgbPreservesGapsAndAlpha() {
        val script = compilePine("""
            //@version=6
            indicator("Histogram")
            col = bar_index == 0 ? na : bar_index == 1 ? color.new(color.blue, 100) : bar_index == 2 ? color.new(color.red, 50) : color.green
            plot(close, "Dynamic", color=col, style=plot.style_columns)
        """.trimIndent())
        val spec = script.outputSpecs(emptyMap()).single()
        assertNull(spec.color)
        assertFalse(spec.supportsPattern)
        val result = runPine(script, bars, instrument, Timeframe.M1)
        val original = result.plots.single()
        val wider = result.withOutputStyles(mapOf(spec.id to PineOutputStyle(width = 5))).plots.single()
        assertEquals(1f, wider.columnFraction)
        for (i in bars.indices) assertEquals(original.colors[i], wider.colorAt(i))
        val recolored = result.withOutputStyles(mapOf(spec.id to PineOutputStyle(rgb = 0x010203))).plots.single()
        assertNull(recolored.colorAt(0))
        assertEquals(original.colors[1], recolored.colorAt(1))
        for (i in 2..3) {
            assertEquals(original.colors[i]!! ushr 24, recolored.colorAt(i)!! ushr 24)
            assertEquals(0x010203, recolored.colorAt(i)!! and 0xFFFFFF)
        }
        assertSame(result, result.withOutputStyles(emptyMap()))
    }

    @Test fun drawingGroupsAndScriptCandlesKeepTheirOwnDataAndCanBeReset() {
        val script = compilePine("""
            //@version=6
            indicator("Shapes", overlay=true)
            line.new(bar_index, close, bar_index + 1, close, color=color.red)
            line.new(bar_index, low, bar_index + 1, high, color=color.blue)
            box.new(bar_index, high, bar_index + 1, low, border_color=color.green)
            plotcandle(open, high, low, close, "Body", color=color.red)
        """.trimIndent())
        val outputs = script.outputSpecs(emptyMap())
        assertEquals(3, outputs.size)
        val result = runPine(script, bars, instrument, Timeframe.M1)
        val styled = result.withOutputStyles(outputs.associate { it.id to PineOutputStyle(0x112233, 3) })
        val lines = styled.drawings.filterIsInstance<PineDrawing.Line>()
        assertTrue(lines.isNotEmpty() && lines.all { it.width == 3f && it.color == 0xFF112233.toInt() })
        val box = styled.drawings.filterIsInstance<PineDrawing.Box>().first()
        assertEquals(3f, box.borderWidth)
        assertEquals(0xFF112233.toInt(), box.border)
        assertEquals(result.drawings.filterIsInstance<PineDrawing.Box>().first().background, box.background)
        val candle = styled.candlePlots.single()
        assertEquals(3f, candle.strokeWidth)
        assertEquals(0xFF112233.toInt(), candle.colorAt(0))
        assertSame(result.candlePlots.single().closes, candle.closes)
    }
}
