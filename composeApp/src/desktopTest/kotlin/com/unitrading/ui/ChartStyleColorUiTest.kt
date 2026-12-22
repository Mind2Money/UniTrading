package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.ChartStyle
import com.unitrading.app.ThemeSettings
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.ChartChrome
import com.unitrading.chart.ChartOrderActions
import com.unitrading.chart.TradingChart
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ChartStyleColorUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun everyChartStyleUsesConfiguredCandleColors() {
        val selected = mutableStateOf(ChartStyle.CANDLES)
        val candles = (0 until 130).map { i ->
            val open = 10_000L + (i % 8) * 20
            val close = if (i % 2 == 0) open + 100 else open - 100
            Candle(i * 60_000L, open, maxOf(open, close) + 50, minOf(open, close) - 50, close, (i + 1).toLong())
        }
        val instrument = Instrument("TEST", "测试", "期货", 2, tickValueMicrosPerLot = 500_000)
        val actions = ChartOrderActions({ error("unused") }, {}, { _, _ -> }, false, { _, _ -> error("unused") }, { _, _ -> },
            false, { _, _, _ -> error("unused") }, { _, _, _ -> }, { _, _, _ -> })
        val settings = ThemeSettings(colors = mapOf("UP" to "#00FF00", "DOWN" to "#FF00FF",
            "UP_BORDER" to "#00FF00", "DOWN_BORDER" to "#FF00FF", "UP_WICK" to "#00FF00", "DOWN_WICK" to "#FF00FF"),
            independentCandleParts = true)
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            TradingTheme(settings) { Box(Modifier.requiredSize(1000.dp, 600.dp)) {
                TradingChart("account", instrument, null, candles, Timeframe.M1, {}, emptyList(), emptyList(), null, null,
                    null, null, emptyList(), actions, Modifier.fillMaxSize(), chrome = ChartChrome(chartStyle = selected.value))
            } }
        } }
        for (style in ChartStyle.entries) {
            compose.runOnIdle { selected.value = style }
            compose.waitForIdle()
            val image = compose.onNodeWithTag("trading-chart").captureToImage().toAwtImage()
            val hasConfiguredColor = (0 until image.height).any { y -> (0 until image.width).any { x ->
                val rgb = image.getRGB(x, y)
                val r = rgb shr 16 and 0xFF
                val g = rgb shr 8 and 0xFF
                val b = rgb and 0xFF
                // Thin bars and lines blend with the chart background at subpixel positions.
                (g >= 70 && g > r * 2 && g > b * 2) || (r >= 70 && b >= 70 && r > g * 2 && b > g * 2)
            } }
            assertTrue(hasConfiguredColor, "$style should render with configured candle colors")
        }
    }

    @Test fun localPreviewHasNoTradingSurfaceAndYieldsToNative() {
        val bars = List(20) { i -> Candle(i * 300_000L, 9800, 9820, 9790, 9810, 12) }
        val ready = mutableStateOf(false)
        val instrument = Instrument("TEST", "测试", "期货", 2, tickValueMicrosPerLot = 500_000)
        val actions = ChartOrderActions({ error("unused") }, {}, { _, _ -> }, false, { _, _ -> error("unused") }, { _, _ -> },
            false, { _, _, _ -> error("unused") }, { _, _, _ -> }, { _, _, _ -> })
        compose.setContent {
            TradingTheme {
                TradingChart("demo", instrument, null, if (ready.value) bars else emptyList(), Timeframe.M5, {},
                    emptyList(), emptyList(), null, null, null, null, emptyList(), actions, Modifier.requiredSize(390.dp, 620.dp),
                    chrome = ChartChrome(compact = true), paintPreview = bars)
            }
        }
        compose.onNodeWithTag("intraday-preview").assertExists()
        compose.onNodeWithTag("trading-chart").assertDoesNotExist()
        compose.runOnIdle { ready.value = true }
        compose.onNodeWithTag("intraday-preview").assertDoesNotExist()
        compose.onNodeWithTag("trading-chart").assertExists()
    }
}
