package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.unitrading.app.AxisColors
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.chart.IndicatorLinePattern
import com.unitrading.chart.PriceScale
import com.unitrading.chart.PriceScaleMode
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class PriceAxisUiTest {
    @get:Rule val compose = createComposeRule()
    private val broker = OfflineOrderBroker()
    private lateinit var runtime: TradingRuntime

    @Test fun narrowEditorRestoresLinePatternsWithoutSavingUntilConfirmed() {
        val initial = AxisColors(priceLinePattern = IndicatorLinePattern.DASHED,
            askLinePattern = IndicatorLinePattern.DOTTED, label = "#123456")
        var saved = initial
        compose.setContent { TradingTheme {
            Box(Modifier.width(340.dp)) {
                AxisColorEditor(initial, SettingsNavigation(), { saved = it; true }) {}
            }
        } }
        compose.onNodeWithTag("axis-pattern-line-DASHED").assertIsSelected()
        compose.onNodeWithTag("axis-pattern-ask-DOTTED").performScrollTo().assertIsDisplayed().assertIsSelected()
        compose.onNodeWithTag("axis-colors-reset").performScrollTo().performClick()
        compose.onNodeWithTag("axis-pattern-line-DOTTED").assertIsSelected()
        compose.onNodeWithTag("axis-pattern-ask-DASHED").assertIsSelected()
        assertEquals(initial, saved)
        compose.onNodeWithTag("axis-colors-save").performClick()
        compose.waitForIdle()
        assertEquals(AxisColors(), saved)
    }

    @Test fun autoFitSurvivesDraggingAndCanBeTurnedOffAndOn() {
        runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = true).apply { paused.value = true }
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f)) { TradingScreen(runtime) } }
        compose.onNodeWithTag("quick-account-picker").performClick()
        compose.onNodeWithTag("quick-login-${broker.descriptor.id}").performClick()
        compose.onNodeWithTag("quick-account-${broker.accounts.first().id}").performClick()
        compose.onNodeWithTag("price-axis-menu-button").performClick()
        compose.onNodeWithText("自动适应屏幕", substring = true).performClick()
        compose.waitForIdle()
        val chart = compose.onNodeWithTag("trading-chart")
        chart.performTouchInput { swipe(Offset(width * .35f, height * .45f), Offset(width * .55f, height * .50f)) }
        compose.waitForIdle()
        val state = chart.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        assertTrue(state.contains("auto:true"), state)
        compose.onNodeWithTag("price-axis-menu-button").performClick()
        compose.onNodeWithText("自动适应屏幕").assertIsSelected().performClick()
        compose.waitForIdle()
        assertFalse(runtime.chartPreferences.priceAxis.value.fitAllBars)
        val manual = chart.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        assertTrue(manual.contains("auto:false"), manual)
        for (field in listOf("low:", "high:")) {
            assertEquals(state.substringAfter(field).substringBefore(';'), manual.substringAfter(field).substringBefore(';'))
        }
        compose.onNodeWithTag("price-axis-menu-button").performClick()
        compose.onNodeWithText("自动适应屏幕").assertIsNotSelected()
        compose.onNodeWithText("自动适应屏幕", substring = true).performClick()
        compose.waitForIdle()
        assertTrue(runtime.chartPreferences.priceAxis.value.fitAllBars)
        assertTrue(chart.fetchSemanticsNode().config[SemanticsProperties.StateDescription].contains("auto:true"))
    }

    @Test fun labelsAndLinesShareOneMenuAndStillControlTheirSettings() {
        runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = true).apply { paused.value = true }
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f)) { TradingScreen(runtime) } }
        compose.onNodeWithTag("price-axis-menu-button").performClick()
        compose.onNodeWithText("标签与线条", substring = true).performClick()
        compose.onNodeWithText("最新价格标签", substring = true).assertExists()
        compose.onNodeWithText("K 线倒计时", substring = true).assertExists()
        compose.onNodeWithTag("axis-menu-line").assertDoesNotExist()
        compose.onNodeWithTag("axis-menu-ask").assertDoesNotExist()
        assertFalse(runtime.chartPreferences.priceAxis.value.bidAskLines)
        compose.onNodeWithTag("axis-menu-bid-ask").performClick()
        compose.waitUntil(5_000) { runtime.chartPreferences.priceAxis.value.bidAskLines }
        compose.onNodeWithText("价格操作按钮", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("axis-menu-colors").performScrollTo().performClick()
        compose.onNodeWithTag("axis-pattern-line-DOTTED").assertIsSelected()
        compose.onNodeWithTag("axis-pattern-ask-DASHED").assertIsSelected()
        compose.onNodeWithTag("axis-pattern-line-SOLID").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("axis-pattern-ask-DASHED").assertIsSelected()
        compose.onNodeWithTag("axis-pattern-ask-SOLID").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("axis-color-line").performScrollTo().performClick()
        compose.onNodeWithTag("axis-color-line-swatch-805AD5").performScrollTo().performClick()
        compose.onNodeWithTag("axis-color-line-close").performScrollTo().performClick()
        compose.onNodeWithTag("axis-colors-save").performClick()
        compose.waitUntil(5_000) { runtime.chartPreferences.preferences.value.axisColors.priceLine == "#805AD5" }
        val saved = runtime.chartPreferences.preferences.value.axisColors
        assertEquals(IndicatorLinePattern.SOLID, saved.priceLinePattern)
        assertEquals(IndicatorLinePattern.SOLID, saved.askLinePattern)
        assertTrue(runtime.chartPreferences.priceAxis.value.bidAskLines)
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun menuChangesAxisWhileOrderMenuStillUsesAbsolutePrice() {
        runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = true).apply { paused.value = true }
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f)) { TradingScreen(runtime) } }
        compose.onNodeWithTag("quick-account-picker").performClick()
        compose.onNodeWithTag("quick-login-${broker.descriptor.id}").performClick()
        compose.onNodeWithTag("quick-account-${broker.accounts.first().id}").performClick()
        compose.onNodeWithTag("price-axis-menu-button").performClick()
        compose.onNodeWithText("百分比", substring = true).performClick()
        compose.waitForIdle()
        assertEquals(PriceScaleMode.PERCENT, runtime.chartPreferences.priceAxis.value.mode)
        compose.onNodeWithTag("price-axis-menu-button").performClick()
        compose.onNodeWithText("反转价格轴", substring = true).performClick()
        compose.onNodeWithText("价格轴移到左侧").performClick()
        compose.waitForIdle()
        assertTrue(runtime.chartPreferences.priceAxis.value.inverted)
        assertTrue(runtime.chartPreferences.priceAxis.value.left)
        val chart = compose.onNodeWithTag("trading-chart")
        val state = chart.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            .split(';').associate { it.substringBefore(':') to it.substringAfter(':') }
        val scale = PriceScale(state.getValue("low").toDouble(), state.getValue("high").toDouble(), 18f * .6f,
            state.getValue("plotBottom").toFloat(), inverted = true)
        val point = Offset(chart.fetchSemanticsNode().size.width * .7f, scale.y(549_000))
        chart.performMouseInput { moveTo(point); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        compose.onNodeWithTag("plot-menu-BUY-LIMIT").assertTextContains("买入限价 1 张 @ 5490.00")
        assertTrue(broker.placed.isEmpty())
    }
}
