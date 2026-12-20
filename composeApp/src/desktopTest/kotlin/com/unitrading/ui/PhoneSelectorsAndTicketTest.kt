package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.Timeframe
import com.unitrading.chart.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class PhoneSelectorsAndTicketTest {
    @Test fun chartTypeAndTimeShareTheGestureButOnlySendOneChange() =
        runDesktopComposeUiTest(width = 370, height = 625) {
            val changes = mutableListOf<ChartStyle>()
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    TradingTheme {
                        var style by remember { mutableStateOf(ChartStyle.CANDLES) }
                        Row(Modifier.fillMaxWidth().padding(start = 36.dp, top = 88.dp)) {
                            IntervalControl(Timeframe.M5, { error("Unexpected timeframe change") },
                                IntervalOptions(), phoneWheel = true)
                            ChartStyleMenu(style, framed = false) { style = it; changes.add(it) }
                        }
                    }
                }
            }
            val interval = onNodeWithTag("interval-menu")
            assertEquals(56, interval.fetchSemanticsNode().size.width)
            interval.performTouchInput { click() }
            val width = onNodeWithTag("phone-interval-wheel").fetchSemanticsNode().size.width
            assertEquals(184, width)
            onNodeWithText("5分钟").performClick()
            val chip = onNodeWithTag("chart-style-menu")
            chip.performTouchInput { down(center); repeat(44) { moveBy(Offset(0f, -1f)) } }
            onNodeWithTag("phone-style-wheel-2").assertIsSelected()
            assertTrue(changes.isEmpty())
            chip.performTouchInput { up() }
            onNodeWithTag("phone-style-wheel").assertDoesNotExist()
            assertEquals(listOf(ChartStyle.HOLLOW), changes)
            chip.performTouchInput { click() }
            val menu = onNodeWithTag("phone-style-wheel").assertIsDisplayed()
            assertEquals(width, menu.fetchSemanticsNode().size.width)
            onNodeWithText("线形图").performClick()
            waitForIdle()
            assertEquals(listOf(ChartStyle.HOLLOW, ChartStyle.LINE), changes)
            chip.performTouchInput { down(center); moveBy(Offset(0f, 44f)); moveBy(Offset(0f, -44f)); up() }
            waitForIdle()
            assertEquals(2, changes.size)
            chip.performTouchInput { click() }
            menu.performTouchInput { down(center); moveBy(Offset(0f, 80f)); up() }
            waitForIdle()
            assertEquals(listOf(ChartStyle.HOLLOW, ChartStyle.LINE, ChartStyle.HOLLOW), changes)
        }

    private fun ticket(layout: OrderPanelLayout) = runDesktopComposeUiTest(width = 370, height = 735) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        runBlocking { assertTrue(runtime.tradingPreferences.setOrderPanelLayout(layout)) }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(370.dp, 735.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("open-order").performClick()
        waitForIdle()
        onNodeWithTag("order-quantity").assertIsDisplayed()
        for (tag in listOf("quantity-decrease", "quantity-increase", "review-order")) {
            val size = onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().size
            assertTrue(size.width >= 48 && size.height >= 48, "$tag $size")
        }
        val prices = mutableListOf<TextLayoutResult>()
        val text = onAllNodes(hasAnyAncestor(hasTestTag("order-side-BUY")) and
            SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
        for (i in text.fetchSemanticsNodes().indices) {
            text[i].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(prices) }
        }
        val price = prices.single { it.layoutInput.text.text.firstOrNull()?.isDigit() == true }
        val maxSize = if (layout == OrderPanelLayout.SHEET) 17f else 13f
        assertTrue(price.layoutInput.style.fontSize.value in 12f..maxSize)
        assertFalse(price.isLineEllipsized(0))
        onNodeWithTag("order-quantity").performTextReplacement("0.23")
        onNodeWithTag("minimize-order").performClick()
        onNodeWithTag("restore-order").performClick()
        onNodeWithTag("order-quantity").assertTextContains("0.23")
        onNodeWithTag("close-order").performClick()
    }

    @Test fun sheetKeepsPricesAndTouchTargets() = ticket(OrderPanelLayout.SHEET)
    @Test fun dockKeepsPricesAndTouchTargets() = ticket(OrderPanelLayout.DOCKED)
}
