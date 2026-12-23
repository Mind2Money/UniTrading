package com.unitrading.chart

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.unitrading.app.ChartStyle
import com.unitrading.app.ThemeSettings
import com.unitrading.broker.Candle
import com.unitrading.ui.themePalette
import kotlin.math.abs
import kotlin.math.floor
import kotlin.test.*

class ChartPixelsTest {
    private val densities = listOf(1f, 1.25f, 1.5f, 1.75f, 2f)
    private fun render(density: Float, block: DrawScope.() -> Unit): IntArray {
        val image = ImageBitmap(72, 72)
        CanvasDrawScope().draw(Density(density), LayoutDirection.Ltr, Canvas(image), Size(72f, 72f)) {
            drawRect(Color.White)
            block()
        }
        return IntArray(72 * 72).also { image.readPixels(it) }
    }

    @Test fun rulesHaveNoGrayFringe() {
        for (density in densities) for (x in listOf(24f, 24.1f, 24.5f, 24.9f)) {
            val pixels = render(density) {
                drawPixelRule(Color.Black, Offset(0f,x), Offset(72f,x), density)
                drawPixelRule(Color.Black, Offset(x,0f), Offset(x,72f), density)
            }
            assertTrue(pixels.all { it == -1 || it == 0xff000000.toInt() })
            assertEquals(pixelWeight(density).toInt(), pixels.take(72).count { it != -1 })
            assertEquals(pixelWeight(density).toInt(), (0..71).count { pixels[it*72]!=-1 })
        }
    }

    @Test fun snapDoesNotShiftTheViewportOrAccumulateError() {
        for (density in densities) for (i in -256..256) {
            val x = i * 1.17f
            val weight = pixelWeight(density)
            val center = pixelCenter(x, weight)
            assertTrue(abs(center - x) <= .501f)
            assertEquals(0f, abs((center - weight / 2) % 1f))
            assertEquals(center, pixelCenter(center, weight))
            val origin = pixelOrigin(x, -x)
            assertTrue(abs(origin.x - x) <= .501f && abs(origin.y + x) <= .501f)
            assertEquals(floor(origin.y), origin.y)
        }
    }

    @Test fun candleWidthAndWickRemainConcentricWithGap() {
        for (density in densities) for (i in 32..720) {
            val step = i / 8f
            val widths = candleWidths(step, density)
            val wick = pixelWeight(widths.wick)
            val span = candleSpan(step, widths.body, wick)
            val x = pixelCenter(step * .77f, wick)
            assertTrue(span >= wick && span <= floor(step) - 1f)
            assertEquals(floor(x - span / 2), x - span / 2)
            assertTrue(pixelCenter(step * 1.77f, wick) - x >= span + 1f)
        }
    }

    @Test fun renderedWickAndCandleShareTheirCenter() {
        val palette = themePalette(ThemeSettings(), false, true)
        val bars = listOf(Candle(0L, 30L, 62L, 10L, 46L))
        for (density in densities) for (inverted in listOf(false, true)) {
            val scale = PriceScale(0.0,72.0,0f,72f,inverted = inverted)
            val pixels = render(density) {
                paintBars(bars,bars,0,ChartStyle.CANDLES,palette,scale,72f,12.75f,
                    candleWidths(12.75f,density),{ 33.19f },{ Color.Black })
            }
            fun ink(row: Int) = (0..71).filter { pixels[row*72 + it] != -1 }
            val wick = ink(15)
            val body = ink(36)
            assertTrue(ink(5).isEmpty() && body.size > wick.size && wick.isNotEmpty())
            assertEquals(body.first()+body.last(), wick.first()+wick.last())
            assertTrue(pixels.all { it == -1 || it == 0xff000000.toInt() })
        }
    }

    @Test fun hollowAndDojiRemainVisible() {
        for (density in densities) {
            val pixels = render(density) {
                drawAlignedCandle(24.2f, 14f, 11f, density, 18.4f, 41.1f, 8f, 57f,
                    Color.Red,Color.Black,Color.Black,true)
                drawAlignedCandle(52.1f, 14f, 11f, density, 31.6f, 31.6f, 9f, 58f,
                    Color.Red,Color.Black,Color.Black,true)
            }
            assertEquals(-1, pixels[25*72+27])
            assertTrue((45..59).count { pixels[32*72+it] != -1 } >= 9)
            assertTrue((17..30).count { pixels[18*72+it] != -1 } >= 9)
        }
    }
}
