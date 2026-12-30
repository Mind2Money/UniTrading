package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.ChartStyle
import com.unitrading.app.ThemePreset
import com.unitrading.app.ThemeSettings
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Quote
import com.unitrading.broker.Timeframe
import com.unitrading.chart.ChartChrome
import com.unitrading.chart.ChartOrderActions
import com.unitrading.chart.HeikinAshiCache
import com.unitrading.chart.PriceAxisSettings
import com.unitrading.chart.TradingChart
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class ChartPriceLineUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun paintedGuidesSwitchBetweenCandleEdgeAndBothQuotes() {
        val at = Instant.parse("2026-01-16T14:30:00Z").toEpochMilliseconds()
        val candle = Candle(at, 2_822_000, 2_823_000, 2_821_700, 2_822_675)
        val quote = Quote(2_822_275, 2_822_900, at + 53_000)
        val quotes = mutableStateOf(false)
        val style = mutableStateOf(ChartStyle.CANDLES)
        val instrument = Instrument("TEST", "Test", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 500_000)
        val actions = ChartOrderActions({ error("unused") }, {}, { _, _ -> }, false, { _, _ -> error("unused") }, { _, _ -> },
            false, { _, _, _ -> error("unused") }, { _, _, _ -> }, { _, _, _ -> })
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            TradingTheme(ThemeSettings(ThemePreset.LIGHT)) {
                TradingChart("account", instrument, quote, listOf(candle), Timeframe.M1, {}, emptyList(), emptyList(),
                    null, null, null, null, emptyList(), actions, Modifier.requiredSize(960.dp, 560.dp),
                    chrome = ChartChrome(chartStyle = style.value, sharedToolbar = true, showNavigation = false,
                        priceAxis = PriceAxisSettings(fitAllBars = true, bidAskLines = quotes.value)))
            }
        } }
        val chart = compose.onNodeWithTag("trading-chart")
        fun verify(candlePrice: Long, twoLines: Boolean) {
            val axis = chart.chartAxis(1f)
            val image = chart.captureToImage().toAwtImage()
            val name = if (twoLines) "bid-ask" else style.value.name.lowercase()
            val target = java.io.File("../artifacts/price-lines/$name.png")
            target.parentFile.mkdirs()
            javax.imageio.ImageIO.write(image, "png", target)
            // Sample only the middle of the actual plot, clear of the legend and price labels.
            fun painted(price: Long): Boolean {
                val row = axis.y(price).toInt()
                return (row - 1..row + 1).any { y ->
                    (image.width / 3..image.width * 2 / 3).count { x ->
                        val argb = image.getRGB(x, y)
                        val red = argb shr 16 and 255
                        val blue = argb and 255
                        kotlin.math.abs(red - blue) > 45
                    } > 24
                }
            }
            assertEquals(!twoLines, painted(candlePrice), "K line")
            assertEquals(twoLines, painted(quote.bid), "Bid")
            assertEquals(twoLines, painted(quote.ask), "Ask")
        }
        verify(candle.close, false)
        compose.runOnIdle { quotes.value = true }
        verify(candle.close, true)
        compose.runOnIdle { quotes.value = false; style.value = ChartStyle.HEIKIN_ASHI }
        verify(HeikinAshiCache().next(candle).close, false)
    }

    @Test fun priceLineAndAxisFollowSelectedSessionAndCurrentMarket() {
        fun time(value: String) = Instant.parse(value).toEpochMilliseconds()
        val afterClose = time("2026-01-16T21:15:00Z")
        val open = time("2026-01-16T14:30:00Z")
        val bars = listOf(Candle(open, 10_000, 10_100, 9_900, 10_020))
        val candles = mutableStateOf(bars)
        val regular = mutableStateOf(true)
        val bidAsk = mutableStateOf(false)
        val quote = mutableStateOf<Quote?>(Quote(20_000, 20_100, afterClose))
        val instrument = Instrument("TEST", "Test", "Futures", 2, tickValueMicrosPerLot = 500_000)
        val actions = ChartOrderActions({ error("unused") }, {}, { _, _ -> }, false, { _, _ -> error("unused") }, { _, _ -> },
            false, { _, _, _ -> error("unused") }, { _, _, _ -> }, { _, _, _ -> })
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            TradingTheme {
                Box(Modifier.requiredSize(1000.dp, 600.dp)) {
                    TradingChart("account", instrument, quote.value, candles.value, Timeframe.M1, {}, emptyList(), emptyList(), null, null,
                        null, null, emptyList(), actions, Modifier.fillMaxSize(),
                        chrome = ChartChrome(regularSession = regular.value, priceAxis = PriceAxisSettings(fitAllBars = true, bidAskLines = bidAsk.value)))
                }
            }
        } }
        val chart = compose.onNodeWithTag("trading-chart")
        fun state(): String = chart.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        fun expect(fragment: String) { val current = state(); assertTrue(fragment in current, current) }

        expect("priceLine:close/10020")
        assertTrue(chart.chartAxis(1f).high < 15_000, "After-hours quote should not extend the RTH axis")

        compose.runOnIdle { quote.value = quote.value!!.copy(timeMs = open) }
        expect("priceLine:candle/10020")
        val before = chart.chartAxis(1f)
        compose.runOnIdle { quote.value = Quote(21_000, 21_100, open, lastTrade = 21_025) }
        expect("priceLine:candle/10020")
        assertEquals(before, chart.chartAxis(1f))
        compose.runOnIdle { candles.value = listOf(bars.first().copy(close = 10_050)) }
        expect("priceLine:candle/10050")
        compose.runOnIdle { candles.value = bars + Candle(open + 60_000, 10_050, 10_080, 10_000, 10_075) }
        expect("priceLine:candle/10075")
        compose.runOnIdle { bidAsk.value = true }
        expect("priceLine:quote/21000/21100")
        compose.runOnIdle { candles.value = bars }
        expect("priceLine:quote/21000/21100")
        compose.runOnIdle { quote.value = Quote(20_000, 20_100, open) }
        expect("priceLine:quote/20000/20100")
        assertTrue(chart.chartAxis(1f).high >= 20_100, "The open-session axis should include the ask")

        compose.runOnIdle { quote.value = quote.value!!.copy(timeMs = afterClose); regular.value = false }
        expect("priceLine:quote/20000/20100")
        assertTrue(chart.chartAxis(1f).high >= 20_100, "The ETH axis should include the ask")

        compose.runOnIdle { quote.value = null }
        expect("priceLine:none")
        compose.runOnIdle { bidAsk.value = false }
        expect("priceLine:candle/10020")
        compose.runOnIdle { regular.value = true }
        expect("priceLine:close/10020")
        compose.runOnIdle { candles.value = emptyList() }
        chart.assertDoesNotExist()
    }
}
