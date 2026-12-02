package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Quote
import com.unitrading.broker.Timeframe
import com.unitrading.chart.ChartChrome
import com.unitrading.chart.ChartOrderActions
import com.unitrading.chart.PriceAxisSettings
import com.unitrading.chart.TradingChart
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class ChartPriceLineUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun priceLineAndAxisFollowSelectedSessionAndCurrentMarket() {
        fun time(value: String) = Instant.parse(value).toEpochMilliseconds()
        val afterClose = time("2026-01-16T21:15:00Z")
        val open = time("2026-01-16T14:30:00Z")
        val bars = listOf(Candle(open, 10_000, 10_100, 9_900, 10_020))
        val candles = mutableStateOf(bars)
        val regular = mutableStateOf(true)
        val quote = mutableStateOf<Quote?>(Quote(20_000, 20_100, afterClose))
        val instrument = Instrument("TEST", "Test", "Futures", 2, tickValueMicrosPerLot = 500_000)
        val actions = ChartOrderActions({ error("unused") }, {}, { _, _ -> }, false, { _, _ -> error("unused") }, { _, _ -> },
            false, { _, _, _ -> error("unused") }, { _, _, _ -> }, { _, _, _ -> })
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            TradingTheme {
                Box(Modifier.requiredSize(1000.dp, 600.dp)) {
                    TradingChart("account", instrument, quote.value, candles.value, Timeframe.M1, {}, emptyList(), emptyList(), null, null,
                        null, null, emptyList(), actions, Modifier.fillMaxSize(),
                        chrome = ChartChrome(regularSession = regular.value, priceAxis = PriceAxisSettings(fitAllBars = true)))
                }
            }
        } }
        val chart = compose.onNodeWithTag("trading-chart")
        fun state(): String = chart.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        fun expect(fragment: String) { val current = state(); assertTrue(fragment in current, current) }

        expect("priceLine:close/10020")
        assertTrue(chart.chartAxis(1f).high < 15_000, "After-hours quote should not extend the RTH axis")

        compose.runOnIdle { quote.value = quote.value!!.copy(timeMs = open) }
        expect("priceLine:quote/20000/20100")
        assertTrue(chart.chartAxis(1f).high >= 20_100, "The open-session axis should include the ask")

        compose.runOnIdle { quote.value = quote.value!!.copy(timeMs = afterClose); regular.value = false }
        expect("priceLine:quote/20000/20100")
        assertTrue(chart.chartAxis(1f).high >= 20_100, "The ETH axis should include the ask")

        compose.runOnIdle { regular.value = true; quote.value = null }
        expect("priceLine:close/10020")
        compose.runOnIdle { candles.value = emptyList() }
        chart.assertDoesNotExist()
    }
}
