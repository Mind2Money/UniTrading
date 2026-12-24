package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.Timeframe
import com.unitrading.chart.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class PhoneInteractionTest {
    @Test fun bothSelectorsRollAcrossTheSeamInEitherDirection() =
        runDesktopComposeUiTest(width = 380, height = 690) {
            val frames = Timeframe.defaultFavorites
            val styles = ChartStyle.entries
            val changes = mutableListOf<String>()
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    TradingTheme {
                        var frame by remember { mutableStateOf(frames.first()) }
                        var style by remember { mutableStateOf(styles.first()) }
                        Row(Modifier.padding(top = 90.dp, start = 30.dp)) {
                            IntervalControl(frame, { frame = it; changes += it.label }, IntervalOptions(), phoneWheel = true)
                            ChartStyleMenu(style, false) { style = it; changes += it.label }
                        }
                    }
                }
            }
            fun checkWheel(control: String, tag: String, labels: List<String>) {
                val chip = onNodeWithTag(control)
                changes.clear()
                chip.performClick()
                onNodeWithTag("$tag-0").assertIsSelected()
                onNodeWithTag("$tag-${labels.lastIndex}").assertIsDisplayed()
                val wheel = onNodeWithTag(tag)
                wheel.performTouchInput { down(center); moveBy(Offset(0f, 40f)) }
                onNodeWithTag("$tag-${labels.lastIndex}").assertIsSelected()
                assertTrue(changes.isEmpty())
                wheel.performTouchInput { up() }
                waitForIdle()
                assertEquals(listOf(labels.last()), changes)
                chip.performTouchInput { down(center); moveBy(Offset(0f, -22f)) }
                onNodeWithTag("$tag-0").assertIsSelected()
                assertEquals(1, changes.size)
                chip.performTouchInput { up() }
                waitForIdle()
                assertEquals(listOf(labels.last(), labels.first()), changes)
                chip.performTouchInput {
                    down(center)
                    repeat(labels.size * 2) { moveBy(Offset(0f, -22f)) }
                    up()
                }
                waitForIdle()
                assertEquals(2, changes.size)
            }
            checkWheel("chart-style-menu", "phone-style-wheel", styles.map { it.label })
            checkWheel("interval-menu", "phone-interval-wheel", frames.map { it.label })
        }

    private fun screen(width: Int, height: Int, english: Boolean = false, dock: Boolean = false,
        scale: Float = 1f, verify: ComposeUiTest.() -> Unit) = runDesktopComposeUiTest(width = width, height = height) {
        val broker = OfflineOrderBroker(replaySymbols = true)
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false)
        runtime.paused.value = true
        runBlocking {
            if (english) assertTrue(runtime.tradingPreferences.setLanguage(UiLanguage.ENGLISH))
            if (dock) assertTrue(runtime.tradingPreferences.setOrderPanelLayout(OrderPanelLayout.DOCKED))
        }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale), LocalChartPlatform provides ChartPlatform.ANDROID) {
                Box(Modifier.requiredSize(width.dp, height.dp)) { TradingScreen(runtime) }
            }
        }
        waitForIdle()
        verify()
        waitForIdle()
        assertTrue(broker.placed.isEmpty())
    }

    private fun ComposeUiTest.bounds(tag: String) = onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot

    private fun ComposeUiTest.foldAndRestore() {
        val symbols = bounds("chart-symbol")
        val interval = bounds("interval-menu")
        // Collapsing moves the entire toolbar vertically. Its children keep their local bounds.
        fun styleInToolbar() = bounds("chart-style-menu").translate(-bounds("chart-toolbar").topLeft)
        val style = styleInToolbar()
        assertTrue(style.width >= 40f)
        assertTrue(interval.left - symbols.right >= 4f)
        repeat(2) {
            onNodeWithTag("collapse-chart-accounts").performClick()
            assertEquals(interval.left, bounds("interval-menu").left)
            assertEquals(symbols.right, bounds("chart-symbol").right)
            assertEquals(style, styleInToolbar())
            onNodeWithTag("expand-chart-accounts").performClick()
            assertEquals(interval.left, bounds("interval-menu").left)
        }
    }

    private fun ComposeUiTest.orderRow() {
        onNodeWithTag("open-order").performClick()
        val area = bounds("phone-order-row")
        val left = bounds("order-side-SELL")
        val right = bounds("order-side-BUY")
        val less = bounds("quantity-decrease")
        val more = bounds("quantity-increase")
        val amount = bounds("order-quantity")
        for (box in listOf(left, less, amount, more, right)) {
            assertTrue(kotlin.math.abs(area.center.y - box.center.y) <= 1f, "$area / $box")
            assertTrue(box.height >= 48f && box.width >= 48f, box.toString())
        }
        assertTrue(less.left - left.right >= 8f && right.left - more.right >= 8f)
        assertTrue(amount.left >= less.right && amount.right <= more.left)
        onNodeWithTag("order-side-SELL").performClick().assertIsSelected()
        onNodeWithTag("quantity-increase").performClick()
        onNodeWithTag("order-quantity").assertTextContains("2")
        onNodeWithTag("order-side-SELL").assertIsSelected()
        onNodeWithTag("order-side-BUY").performClick().assertIsSelected()
        onNodeWithTag("order-quantity").assertTextContains("2")
        onNodeWithTag("quantity-decrease").performClick()
        onNodeWithTag("order-quantity").assertTextContains("1")
        onNodeWithTag("order-side-BUY").assertIsSelected()
    }

    @Test fun foldedEnglishToolbarAndTicket() = screen(440, 740, english = true) {
        foldAndRestore()
        orderRow()
    }

    @Test fun foldedNarrowToolbarAndDock() = screen(360, 760, dock = true) {
        foldAndRestore()
        orderRow()
    }

    @Test fun narrowPhoneUsesTwoRowsWhenDigitsNeedTheSpace() = screen(280, 660, scale = 1.35f) {
        onNodeWithTag("open-order").performClick()
        onNodeWithTag("phone-order-row").assertDoesNotExist()
        val buy = onNodeWithTag("order-side-BUY")
        val plus = onNodeWithTag("quantity-increase")
        assertTrue(buy.getUnclippedBoundsInRoot().bottom <= plus.getUnclippedBoundsInRoot().top)
        buy.performScrollTo().assertIsDisplayed()
        plus.performScrollTo().assertIsDisplayed()
        onNodeWithTag("order-quantity").assertIsDisplayed()
    }

    private fun alerts(width: Int, height: Int, english: Boolean) = screen(width, height, english) {
        if (width > height) onNodeWithTag("expand-chart-accounts").performClick()
        onNodeWithTag("open-alerts").performClick()
        val sheet = bounds("phone-alert-sheet")
        assertEquals(width.toFloat(), sheet.width, 1f)
        assertEquals(height.toFloat(), sheet.bottom, 1f)
        assertEquals(height * (if (height < 530) .85f else .63f), sheet.height, 1f)
        val center = bounds("alert-center")
        assertTrue(center.top >= sheet.top && center.bottom <= sheet.bottom && center.width <= sheet.width)
        onNodeWithTag("alert-history").performClick()
        onNodeWithTag("alert-list").performClick()
        onNodeWithTag("alert-settings").performClick()
        val channels = bounds("alert-channels")
        assertTrue(channels.left >= 0 && channels.right <= width && channels.bottom <= height)
        onNodeWithTag("channels-cancel").performClick()
        onNodeWithTag("alert-new").assertIsDisplayed().performClick()
        val editor = bounds("alert-editor")
        assertTrue(editor.top >= 0 && editor.bottom <= height && editor.width <= width)
        onNodeWithTag("alert-name").performScrollTo().assertIsDisplayed()
        onNodeWithTag("alert-message").performScrollTo().assertIsDisplayed()
        onNodeWithTag("alert-save").assertIsDisplayed()
        onNodeWithTag("alert-cancel").performClick()
        onNodeWithTag("alert-close").performClick()
    }

    @Test fun compactAlertEditor() = alerts(390, 740, false)
    @Test fun compactEnglishAlertEditorInLandscape() = alerts(740, 360, true)
}
