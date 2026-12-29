package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PineVisualSamplesTest {
    private val spec = Instrument("TEST", "Test", "Futures", 2, tickValueMicrosPerLot = 1)
    private fun candle(i: Int, close: Long = 110) = Candle(i * 60_000L, 100, 120, 80, close, 10)

    @Test fun candlePagesKeepAllChannelsOnForkTruncationAndReExpansion() {
        val source = PineCandleSamples(260)
        fun PineCandleSamples.put(i: Int, seed: Int) {
            val x = seed.toDouble()
            write(i, x, x + 2, x - 2, x + 1, seed, seed + 1, seed + 2)
        }
        repeat(260) { source.put(it, it) }
        val sibling = source.checkpoint()
        val view = source.checkpoint(first = 128)
        val original = source.opens
        source.put(128, 71)
        sibling.put(129, 72)
        assertEquals(128.0, original[128])
        assertEquals(71.0, source.opens[128])
        assertEquals(128.0, sibling.open(128))
        assertEquals(129.0, view.open(129))
        assertTrue(view.open(127).isNaN())
        assertNull(view.color(127))
        assertTrue(view.close(-1).isNaN())
        assertNull(view.borderColor(260))
        val grown = view.checkpoint(129).checkpoint(260)
        assertEquals(130.0, grown.high(128))
        assertEquals(126.0, grown.low(128))
        assertEquals(129.0, grown.close(128))
        assertEquals(129, grown.wickColor(128))
        assertEquals(130, grown.borderColor(128))
        assertTrue(grown.highs.drop(129).all(Double::isNaN))
        assertTrue(grown.wickColors.drop(129).all { it == null })
        assertTrue(grown.borderColors.drop(129).all { it == null })
    }

    @Test fun alertAndColorSnapshotsAreIndependentAndEmptyTailsStayEmpty() {
        val alerts = PineAlertSamples(260)
        val colors = PineColorSamples(260)
        for (i in listOf(0, 127, 128, 129, 259)) {
            alerts.write(i, true)
            colors.write(i, i)
        }
        val visible = colors.checkpoint(first = 128)
        val sibling = alerts.checkpoint()
        colors.write(128, null)
        alerts.write(128, false)
        sibling.write(0, false)
        assertTrue(alerts[0])
        assertTrue(sibling.values[128])
        assertFalse(alerts.values[128])
        assertFalse(alerts[-1])
        assertNull(visible[127])
        assertEquals(128, visible.colors[128])
        assertNull(colors[128])
        val shorter = visible.checkpoint(129).checkpoint(260)
        assertTrue(shorter.hasColor)
        assertEquals(listOf(128), shorter.colors.filterNotNull())
        assertFalse(shorter.checkpoint(first = 129).hasColor)
        assertTrue(sibling.checkpoint(129).checkpoint(260).values.drop(129).none { it })
        assertFalse(PineColorSamples(20_000).hasColor)
    }

    @Test fun temporaryColorsRevealTheUnderlyingTintWhenTheirSourceWindowExpires() {
        val colors = PineColorSamples(128)
        colors.write(126, 1)
        colors.write(126, 2, through = 129)
        colors.write(126, 3, through = 128)
        val two = colors.checkpoint(129)
        val one = two.checkpoint(130)
        assertEquals(3, colors[126])
        assertEquals(2, two[126])
        assertEquals(1, one[126])
        val transient = PineColorSamples(128)
        transient.write(126, 4, through = 128)
        assertTrue(transient.hasColor)
        assertFalse(transient.checkpoint(129).hasColor)
    }

    @Test fun appendAndRollbackPreserveShowLastAtThePageBoundary() {
        val code = compilePine("""
            //@version=6
            indicator("Visual pages")
            p = plot(open)
            q = plot(close)
            fill(p, q, #5588FF, show_last=2)
            fill(p, q, high, low, top_color=color.green, bottom_color=color.red)
            plotcandle(open, high, low, close, color=#445566, show_last=2)
            plotbar(open, high, low, close, color=#667788, show_last=1)
            bgcolor(#112233)
            bgcolor(#ABCDEF, show_last=1)
            bgcolor(#334455, force_overlay=true, show_last=1)
            barcolor(#223344, offset=-1, show_last=1)
            alertcondition(close > open, "Up", "Up")
        """.trimIndent())
        val session = PineRealtimeSession(code, spec, Timeframe.M1, 0, 0, emptyMap())
        val bars = List(128) { candle(it) }
        val first = assertNotNull(session.update(bars, true, false))
        val revised = bars.dropLast(1) + candle(127, 90)
        val tick = assertNotNull(session.update(revised, true, false))
        val advanced = revised + candle(128)
        val next = assertNotNull(session.update(advanced, true, false))
        val full = runPine(code, advanced, spec, Timeframe.M1)
        assertEquals(1.1, first.candlePlots.first().samples.close(127))
        assertTrue(first.alerts.single().samples[127])
        assertFalse(tick.alerts.single().samples[127])
        assertTrue(next.alerts.single().samples[128])
        assertEquals(0xFFABCDEF.toInt(), first.backgroundSamples[127])
        assertEquals(0xFF112233.toInt(), next.backgroundSamples[127])
        assertNull(next.priceBackgroundSamples[127])
        assertNull(next.barColorSamples[126])
        assertEquals(0xFF223344.toInt(), next.barColorSamples[127])
        assertContentEquals(full.backgrounds, next.backgrounds)
        assertContentEquals(full.priceBackgrounds, next.priceBackgrounds)
        assertContentEquals(full.barColors, next.barColors)
        assertContentEquals(full.alerts.single().values, next.alerts.single().values)
        for ((a, b) in full.candlePlots.zip(next.candlePlots)) {
            assertContentEquals(a.opens, b.opens)
            assertContentEquals(a.closes, b.closes)
            assertContentEquals(a.wickColors, b.wickColors)
            assertContentEquals(a.borderColors, b.borderColors)
        }
        assertContentEquals(full.fills.first().colors, next.fills.first().colors)
        assertContentEquals(full.fills.last().gradient!!.top, next.fills.last().gradient!!.top)
        assertContentEquals(full.fills.last().gradient!!.bottomColors, next.fills.last().gradient!!.bottomColors)
    }

    @Test fun higherTimeframeProjectionAlignsPagedChannelsAndFiresAnAlertOnlyAtFirstMatch() {
        val code = compilePine("""
            //@version=6
            indicator("Projected", timeframe="5", timeframe_gaps=false)
            p = plot(open)
            q = plot(close)
            fill(p, q, high, low, top_color=color.green, bottom_color=color.red)
            plotcandle(open, high, low, close)
            barcolor(#112233)
            alertcondition(close > open, "Up", "Up")
        """.trimIndent())
        val bars = List(15) { candle(it) }
        val target = List(3) { candle(it * 5, 110L + it) }
        val result = runPine(code, bars, spec, Timeframe.M1, security = PineSecurityContext(mapOf(Timeframe.M5 to target)))
        val plot = result.candlePlots.single()
        assertTrue(plot.samples.open(3).isNaN())
        assertEquals(1.1, plot.samples.close(4))
        assertEquals(1.1, plot.samples.close(8))
        assertEquals(1.11, plot.samples.close(9))
        assertEquals(1.2, result.fills.single().gradient!!.topSamples[8])
        assertNull(result.barColorSamples[3])
        assertEquals(0xFF112233.toInt(), result.barColorSamples[8])
        assertEquals(listOf(4, 9, 14), bars.indices.filter { result.alerts.single().samples[it] })
    }
}
