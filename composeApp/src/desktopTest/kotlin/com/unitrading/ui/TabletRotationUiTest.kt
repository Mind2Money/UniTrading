package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.DesktopOrderMode
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TabletRotationUiTest {
    @Test fun landscapeTwelveHundredKeepsQuotesAndOrderBesideTheChart() =
        runDesktopComposeUiTest(width = 1200, height = 820) {
            val broker = OfflineOrderBroker()
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
            val saved = runtime.desktopLayout.preferences.value
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                    TradingScreen(runtime)
                }
            }
            onNodeWithTag("desktop-order").assertIsDisplayed()
            onNodeWithTag("desktop-market").assertIsDisplayed()
            onNodeWithTag("rail-copy").assertDoesNotExist()
            assertTrue(onNodeWithTag("desktop-chart").fetchSemanticsNode().boundsInRoot.width >= 544f)
            assertEquals(saved, runtime.desktopLayout.preferences.value)
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun rotateDockedDraftAndOpenAlerts() = checkRotation(false)
    @Test fun rotateFloatingDraftAndOpenAlerts() = checkRotation(true)

    private fun checkRotation(floating: Boolean) = runDesktopComposeUiTest(width = 1100, height = 1100) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        val mode = if (floating) DesktopOrderMode.FLOATING else DesktopOrderMode.RIGHT
        runBlocking { runtime.tradingPreferences.setDesktopOrderMode(mode) }
        val portrait = mutableStateOf(false)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                Box(Modifier.requiredSize(if (portrait.value) 760.dp else 1080.dp, if (portrait.value) 1080.dp else 760.dp)) {
                    TradingScreen(runtime)
                }
            }
        }
        fun click(tag: String) {
            val node = onNodeWithTag(tag)
            if (tag == "open-alerts" || tag == "rail-order" || tag.endsWith("-enabled")) node.performScrollTo()
            node.assertIsDisplayed().performClick()
            mainClock.advanceTimeBy(500)
        }
        fun rotate(value: Boolean) {
            runOnIdle { portrait.value = value }
            mainClock.advanceTimeBy(2000)
            waitForIdle()
        }
        if (floating) click("rail-order")
        val edits = mapOf("order-quantity" to "3", "order-sl" to "5498.00", "order-tp" to "5506.00")
        edits.forEach { (tag, value) ->
            if (tag != "order-quantity") click("$tag-enabled")
            onNodeWithTag(tag).performScrollTo().performTextReplacement(value)
        }
        fun values() = edits.keys.map { onNodeWithTag(it).fetchSemanticsNode().config[SemanticsProperties.EditableText].text }
        val expected = values()
        assertEquals(edits.values.map { it.toDouble() }, expected.map { it.toDouble() })
        for (vertical in listOf(true, false)) {
            rotate(vertical)
            if (floating) {
                onNodeWithTag("fullscreen-order-ticket").assertIsDisplayed()
                onNodeWithTag("tablet-bottom-order").assertDoesNotExist()
            } else if (vertical) {
                onNodeWithTag("tablet-bottom-order").assertIsDisplayed()
                onNodeWithTag("fullscreen-order-ticket").assertDoesNotExist()
            } else onNodeWithTag("tablet-bottom-order").assertDoesNotExist()
            assertEquals(expected, values())
            assertEquals(mode, runtime.tradingPreferences.desktopOrderMode.value)
        }
        if (floating) click("fullscreen-ticket-close")
        click("open-alerts")
        val dock = onNodeWithTag("desktop-alerts").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        onNodeWithTag("tablet-alert-scrim").assertDoesNotExist()
        assertTrue(dock.left > 540f && dock.right < 1080f)
        click("alert-history")
        rotate(true)
        onNodeWithTag("tablet-alert-scrim").assertIsDisplayed()
        onNodeWithTag("alert-history").assertIsSelected()
        click("alert-list")
        click("open-alerts")
        onNodeWithTag("desktop-alerts").assertDoesNotExist()
        assertTrue(broker.placed.isEmpty())
    }
}
