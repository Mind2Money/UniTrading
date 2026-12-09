package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.math.sqrt

class PineOfficialBuiltinsTest {
    private val market = Instrument("TEST", "Test", "Futures", 2, tickValueMicrosPerLot = 1)
    private val minutes = List(15) { i ->
        val price = (i + 1) * 100L
        Candle(i * Timeframe.M1.millis, price, price + 100, price - 100, price, 10)
    }
    private val fiveMinutes = minutes.chunked(5).map {
        Candle(it.first().timeMs, it.first().open, it.maxOf(Candle::high), it.minOf(Candle::low), it.last().close, 50)
    }

    private fun compile(body: String) = compilePine("//@version=6\nindicator(\"Official support\")\n${body.trimIndent()}")
    private fun run(body: String, candles: List<Candle> = minutes) = runPine(compile(body), candles, market, Timeframe.M1,
        security = PineSecurityContext(mapOf(Timeframe.M5 to fiveMinutes)))

    @Test fun versionedLibraryAliasesResolveToTheSameCalculation() {
        val result = run("""
            import TradingView/ta/11 as first
            import TradingView/ta/11 as secondLib
            [up, down] = first.aroon(4)
            [upAgain, downAgain] = secondLib.aroon(4)
            plot(up - down)
            plot(upAgain - downAgain)
        """)
        assertEquals(result.plots[0].values.toList(), result.plots[1].values.toList())
        assertEquals(100.0, result.plots[0].values.last())
        val error = assertFailsWith<PineException> { compile("import TradingView/ta/99\nplot(close)") }
        assertEquals(3, error.line)
    }

    @Test fun integerTypedQuotientsUseWholeBarsForOffsetsAndKeepFractionsInPlots() {
        val result = run("""
            length = input.int(5)
            barsBack = length / 2
            plot(close[barsBack], offset=-barsBack)
            plot(barsBack)
        """)
        assertEquals(-2, result.plots[0].offset)
        assertEquals(13.0, result.plots[0].values.last())
        assertEquals(2.5, result.plots[1].values.last())
        assertFailsWith<PineException> { compile("plot(close[2.5])") }
    }

    @Test fun crossTimeframeLocalsAndArgumentsAreEvaluatedOnRequestedBars() {
        val result = run("""
            readTarget(float source) =>
                float shifted = source + high
                request.security("", "5", shifted)
            plot(readTarget(close[1]))
        """).plots.single().values
        assertTrue(result[4].isNaN())
        assertEquals(16.0, result[9])
        assertEquals(26.0, result[14])
    }

    @Test fun crossTimeframeArraysAreDetachedFromTheRequestSeries() {
        val result = run("""
            valuesAtClose() =>
                var array<float> values = array.new<float>(1)
                values.set(0, close)
                [values, close]
            [arr, price] = request.security("", "5", valuesAtClose())
            plot(na(arr) ? na : arr.get(0))
            plot(price)
        """)
        assertEquals(result.plots[1].values.toList(), result.plots[0].values.toList())
        assertEquals(5.0, result.plots[0].values[4])
        assertEquals(15.0, result.plots[0].values[14])
    }

    @Test fun pivotLevelsUseThePreviousAnchoredPeriodAndMatrixRowsCanRoll() {
        val result = run("""
            values = ta.pivot_point_levels("Traditional", bar_index % 3 == 0)
            var matrix<float> m = matrix.new<float>()
            if not na(values.get(0))
                m.add_row(array_id=values)
                if m.rows() > 2
                    m.remove_row(0)
            plot(m.rows() > 0 ? m.row(m.rows() - 1).get(0) : na)
            plot(m.rows())
        """)
        assertTrue(result.plots[0].values[2].isNaN())
        assertEquals(7.0 / 3.0, result.plots[0].values[3], 1e-10)
        assertEquals(2.0, result.plots[1].values.last())
    }

    @Test fun lastBarTableArraysDoNotRetainUnusedHistoricalAllocations() {
        val history = List(MAX_PINE_BARS) { Candle(it * Timeframe.M1.millis, 100, 100, 100, 100, 10) }
        val result = run("""
            a = array.from("a", "b", "c", "d", "e", "f", "g")
            b = array.from("h", "i", "j", "k", "l", "m", "n")
            c = array.from("o", "p", "q", "r", "s", "t", "u")
            var table t = table.new("top" + "_right", 1, 1)
            if barstate.islast
                t.cell(0, 0, a.get(0) + b.get(1) + c.get(2), text_halign=text.align_left)
        """, history)
        val table = result.paneTables.single()
        assertEquals(PineTablePosition.TOP_RIGHT, table.position)
        assertEquals("aiq", table.cells.getValue(0).text)
        assertEquals(PineTextAlign.LEFT, table.cells.getValue(0).horizontal)
    }

    @Test fun builtInBlueReachesTableSettersAndDefaultPlots() {
        val result = run("""
            var table t = table.new(position.top_right, 2, 1)
            if barstate.islast
                t.cell(0, 0, "Function")
                t.cell(1, 0, "Method")
                table.cell_set_bgcolor(t, 0, 0, color.blue)
                t.cell_set_bgcolor(1, 0, color.blue)
            plot(close)
        """)
        val blue = 0xFF2196F3.toInt()
        assertEquals(listOf(blue, blue), result.paneTables.single().cells.values.map { it.background })
        assertEquals(blue, result.plots.single().colors.last())
    }

    @Test fun longPearsonMasksAndCenteredLabelsRenderNormalValues() {
        val result = run("""
            if barstate.islast
                label.new(bar_index, close, str.tostring(0.125, "#.################"),
                   style=label.style_label_center, textalign=text.align_right)
        """)
        val label = result.drawings.filterIsInstance<PineDrawing.Label>().single()
        assertEquals("0.125", label.text)
        assertEquals(PineShape.LABEL_CENTER, label.shape)
        assertEquals(PineTextAlign.RIGHT, label.textAlign)
    }

    @Test fun numericInputOptionsRemainEditableInsideExpressions() {
        val script = compile("""
            int period = input.int(7, "Days", options = [3, 7, 30]) * 1440
            float scale = input.float(0.5, "Scale", [0.25, 0.5, 1.0])
            plot(period * scale)
        """)
        val (days, scale) = script.inputs
        assertEquals(listOf(3.0, 7.0, 30.0), days.numericOptions)
        assertEquals(listOf(0.25, 0.5, 1.0), scale.numericOptions)
        assertEquals(null, days.parse("8"))
        assertEquals(null, days.parse("3.5"))
        val changed = runPine(script, minutes, market, Timeframe.M1, inputOverrides = mapOf(days.key to "3", scale.key to "0.25"))
        assertEquals(1080.0, changed.plots.single().values.last())
        assertFailsWith<PineException> { compile("plot(input.int(5, options = [3, 7, 30]))") }
        assertFailsWith<PineException> { compile("plot(input.int(7, options = [3, 7, 30], minval = 1))") }
    }

    @Test fun denseIndicatorsKeepTheirFillsTypedLineStylesAndLabelFonts() {
        val body = buildString {
            for (index in 1..27) appendLine("level$index = plot(close + $index)")
            for (index in 1..9) appendLine("fill(level$index, level${index + 1}, color=color.blue)")
            appendLine("string pattern = line.style_dotted")
            appendLine("if barstate.islast")
            appendLine("    line.new(bar_index - 1, close, bar_index, close, style=pattern)")
            appendLine("    label.new(bar_index, close, \"Mono\", text_font_family=font.family_monospace)")
            appendLine("    tag = label.new(bar_index, close, \"Default\", text_font_family=font.family_monospace)")
            appendLine("    tag.set_text_font_family(font.family_default)")
        }
        val result = run(body)
        assertEquals(27, result.plots.size)
        assertEquals(9, result.fills.size)
        assertEquals(PineStroke.DOTTED, result.drawings.filterIsInstance<PineDrawing.Line>().single().pattern)
        assertEquals(listOf(true, false), result.drawings.filterIsInstance<PineDrawing.Label>().map { it.monospace })
        assertFailsWith<PineException> { compile(List(65) { "plot(close)" }.joinToString("\n")) }
    }

    @Test fun moneyFlowAndSarUseTheActualBarPricesAndVolume() {
        val prices = listOf(1_000L, 1_200L, 1_100L, 1_400L)
        val candles = prices.mapIndexed { i, price ->
            Candle(i * Timeframe.M1.millis, price, price + 100, price - 100, price, 10)
        }
        val result = run("""
            plot(ta.mfi(close, 3))
            plot(ta.sar(0.02, 0.02, 0.2))
        """, candles)
        assertEquals(100.0 * 260.0 / 370.0, result.plots[0].values.last(), 1e-10)
        assertTrue(result.plots[1].values.first().isNaN())
        assertEquals(9.0, result.plots[1].values[1])
    }

    @Test fun zigzagProjectsAReversalOnlyWhenItsThresholdIsReached() {
        val prices = listOf(100L, 102L, 104L, 103L, 102L, 101L, 102L)
        val bars = prices.mapIndexed { index, price ->
            val value = price * 100
            Candle(index * Timeframe.M1.millis, value, value, value, value, 10)
        }
        val script = compile("""
            import TradingView/ZigZag/9 as ZigZag
            threshold = input.float(5.0, "Threshold")
            var zigzag = ZigZag.newInstance(ZigZag.Settings.new(threshold, 4))
            zigzag.update()
        """)
        fun segments(overrides: Map<String, String>) = runPine(script, bars, market, Timeframe.M1, inputOverrides = overrides)
            .drawings.filterIsInstance<PineDrawing.Line>().filter { it.x1 != it.x2 }

        assertTrue(segments(emptyMap()).isEmpty())
        val projection = segments(mapOf(script.inputs.single().key to "1")).single()
        assertEquals(PineStroke.DASHED, projection.pattern)
        assertEquals(104.0, projection.y1)
        assertEquals(101.0, projection.y2)
    }

    @Test fun zigzagSevenExtendsItsLastPivotWhileNineRequiresAProjection() {
        val bars = listOf(100L, 102L, 104L, 103L, 102L, 101L, 102L).mapIndexed { i, price ->
            val value = price * 100
            Candle(i * Timeframe.M1.millis, value, value, value, value, 10)
        }
        val result = run("""
            import TradingView/ZigZag/7 as Old
            import TradingView/ZigZag/9 as New
            var old = Old.newInstance(Old.Settings.new(5.0, 4, extendLast=true))
            var latest = New.newInstance(New.Settings.new(5.0, 4, projectionPivots=true))
            old.update()
            latest.update()
            plot(na(old.extend) ? na : old.extend.end.price)
            plot(na(latest.projection) ? na : latest.projection.end.price)
        """, bars)
        val line = result.drawings.filterIsInstance<PineDrawing.Line>().single { it.x1 != it.x2 }
        assertEquals(PineStroke.SOLID, line.pattern)
        assertEquals(104.0, line.y1)
        assertEquals(102.0, line.y2)
        assertEquals(102.0, result.plots[0].values.last())
        assertTrue(result.plots[1].values.last().isNaN())
    }

    @Test fun taElevenExportsUseTheVersionedSmoothingAndDrawdown() {
        val bars = listOf(1_000L, 1_100L, 1_300L, 1_200L).mapIndexed { i, price ->
            Candle(i * Timeframe.M1.millis, price, price, price, price, 10)
        }
        val plots = run("""
            import TradingView/ta/11 as TV
            plot(TV.kama(close, 2, 2, 30))
            [pmo, signal] = TV.pmo(close, 4, 2, 3)
            plot(pmo)
            plot(signal)
            plot(TV.ulcerIndex(close, 2))
        """, bars).plots
        val smoothing = (2.0 / 3 - 2.0 / 31) / 3 + 2.0 / 31
        assertEquals(13 - smoothing * smoothing, plots[0].values.last(), 1e-10)
        assertEquals(100.0, plots[1].values[1], 1e-10)
        assertEquals(100.0, plots[2].values[1], 1e-10)
        assertEquals(100 / (13 * sqrt(2.0)), plots[3].values.last(), 1e-10)
    }
}
