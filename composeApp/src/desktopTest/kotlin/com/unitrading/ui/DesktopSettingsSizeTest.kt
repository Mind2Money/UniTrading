package com.unitrading.ui

import androidx.compose.ui.test.*
import com.unitrading.app.InterfaceGuide
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.app.UiLanguage
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsSizeTest {
    private fun DesktopComposeUiTest.openTrading(): TradingRuntime {
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(OfflineOrderBroker())).apply { paused.value = true }
        runBlocking { InterfaceGuide.entries.forEach { runtime.tradingPreferences.finishGuide(it) } }
        setContent { TradingScreen(runtime) }
        onNodeWithTag("open-settings").performClick()
        onNodeWithTag("settings-nav-SETTINGS_TRADING").performClick()
        return runtime
    }

    @Test fun tallDesktopFitsTheCurrentCategoryAndLeavesRoomForNavigation() =
        runDesktopComposeUiTest(width = 1920, height = 1440) {
            val runtime = openTrading()
            fun bounds(tag: String) = onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val trading = bounds("settings-page")
            val last = bounds("edit-account-brackets")
            assertTrue(trading.height <= 760f && trading.bottom - last.bottom in 0f..32f, "Page $trading, last row $last")
            onNodeWithTag("settings-nav-SETTINGS_OTHER").performClick()
            val more = bounds("settings-page")
            assertTrue(more.height < trading.height)
            assertTrue(bounds("settings-nav-SETTINGS_OTHER").bottom <= more.bottom)
            onNodeWithTag("settings-nav-SETTINGS_TRADING").performClick()
            assertTrue(bounds("settings-page").height == trading.height)
            runBlocking { runtime.tradingPreferences.setLanguage(UiLanguage.ENGLISH) }
            onNodeWithText("Order risk").assertIsDisplayed()
            val english = bounds("settings-page")
            assertTrue(english.height <= 840f && english.bottom - bounds("edit-account-brackets").bottom in 12f..32f)
            onNodeWithTag("close-settings").performClick()
            onNodeWithTag("settings-page").assertDoesNotExist()
        }

    @Test fun smallDesktopScrollsWhileTheNavigationAndCloseButtonStayVisible() =
        runDesktopComposeUiTest(width = 1100, height = 640) {
            openTrading()
            val page = onNodeWithTag("settings-page").fetchSemanticsNode().boundsInRoot
            assertTrue(page.height <= 640f * .9f + 1f, "Page $page")
            onNodeWithTag("edit-account-brackets").performScrollTo().assertIsDisplayed()
            onNodeWithTag("close-settings").assertIsDisplayed()
            onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").assertIsDisplayed().performClick()
            onNodeWithTag("settings-save-workspace-on-exit").performScrollTo().assertIsDisplayed()
            onNodeWithTag("settings-nav-SETTINGS_TRADING").performClick()
            onNodeWithTag("settings-skip-confirmation").assertIsDisplayed()
        }
}
