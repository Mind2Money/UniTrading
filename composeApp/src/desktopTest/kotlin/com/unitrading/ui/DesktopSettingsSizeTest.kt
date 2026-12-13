package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import com.unitrading.app.FloatingUnit
import com.unitrading.app.InterfaceGuide
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.app.UiLanguage
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsSizeTest {
    private fun DesktopComposeUiTest.openSettings(platform: ChartPlatform = ChartPlatform.DESKTOP): TradingRuntime {
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(OfflineOrderBroker())).apply { paused.value = true }
        runBlocking { InterfaceGuide.entries.forEach { runtime.tradingPreferences.finishGuide(it) } }
        setContent { CompositionLocalProvider(LocalChartPlatform provides platform) { TradingScreen(runtime) } }
        onNodeWithTag("open-settings").performScrollTo().performClick()
        return runtime
    }

    private fun DesktopComposeUiTest.bounds(tag: String) =
        onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot

    @Test fun desktopKeepsTheSameWindowAcrossCategoriesLanguagesAndActivity() =
        runDesktopComposeUiTest(width = 1600, height = 1080) {
            val runtime = openSettings()
            val page = bounds("settings-page")
            val close = bounds("close-settings")
            assertEquals(page, bounds("settings-window"))
            assertEquals(780f, page.height)
            assertEquals(836f, page.width)
            repeat(2) {
                onNodeWithTag("settings-account").performClick()
                assertEquals(page, bounds("settings-page"))
            }
            for (category in listOf("TRADING", "APPEARANCE", "OTHER")) {
                onNodeWithTag("settings-nav-SETTINGS_$category").performClick()
                assertEquals(page, bounds("settings-page"))
                assertEquals(close, bounds("close-settings"))
            }
            onNodeWithTag("open-activity").performClick()
            assertEquals(page, bounds("activity-page"))
            onNodeWithTag("activity-back").performClick()
            assertEquals(page, bounds("settings-page"))
            onNodeWithTag("settings-nav-SETTINGS_TRADING").performClick()
            runBlocking { runtime.tradingPreferences.setLanguage(UiLanguage.ENGLISH) }
            onNodeWithText("Order risk").performScrollTo().assertIsDisplayed()
            assertEquals(page, bounds("settings-page"))
            assertEquals(close, bounds("close-settings"))
            onNodeWithTag("close-settings").performClick()
            onNodeWithTag("settings-page").assertDoesNotExist()
        }

    @Test fun smallDesktopScrollsWhileTheNavigationAndCloseButtonStayVisible() =
        runDesktopComposeUiTest(width = 1100, height = 640) {
            openSettings()
            val page = bounds("settings-page")
            assertEquals(576f, page.height)
            onNodeWithTag("settings-nav-SETTINGS_TRADING").performClick()
            onNodeWithTag("edit-account-brackets").performScrollTo().assertIsDisplayed()
            onNodeWithTag("close-settings").assertIsDisplayed()
            onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").assertIsDisplayed().performClick()
            onNodeWithTag("settings-save-workspace-on-exit").performScrollTo().assertIsDisplayed()
            assertEquals(page, bounds("settings-page"))
            onNodeWithTag("settings-nav-SETTINGS_TRADING").performClick()
            onNodeWithTag("settings-skip-confirmation").assertIsDisplayed()
        }

    @Test fun androidTabletKeepsTouchTargetsInLandscape() = tablet(ChartPlatform.ANDROID, 1280, 800)
    @Test fun smallTabletKeepsTouchTargets() = tablet(ChartPlatform.ANDROID, 960, 600)
    @Test fun ipadKeepsTouchTargetsInPortrait() = tablet(ChartPlatform.IOS, 800, 1280)

    private fun tablet(platform: ChartPlatform, width: Int, height: Int) =
        runDesktopComposeUiTest(width = width, height = height) {
            val runtime = openSettings(platform)
            val page = bounds("settings-page")
            assertEquals(522f, page.width)
            assertEquals(height * .81f, page.height, .51f)
            fun checkTouch(tag: String) {
                val area = onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().touchBoundsInRoot
                assertTrue(area.width >= 48f && area.height >= 48f, "$tag $area")
            }
            checkTouch("close-settings")
            fun choose(tag: String) {
                onNodeWithTag(tag).performScrollTo()
                checkTouch(tag)
                onNodeWithTag(tag).performClick()
            }
            choose("settings-floating-TICKS")
            waitUntil(timeoutMillis = 5000) { runtime.tradingPreferences.preferences.value.floatingUnit == FloatingUnit.TICKS }
            assertEquals(page, bounds("settings-page"))
            choose("settings-language-ENGLISH")
            waitUntil(timeoutMillis = 5000) { runtime.tradingPreferences.preferences.value.language == UiLanguage.ENGLISH }
            assertEquals(page, bounds("settings-page"))
            onNodeWithTag("open-activity").performScrollTo().performClick()
            assertEquals(page, bounds("activity-page"))
            checkTouch("activity-back")
            onNodeWithTag("activity-back").performClick()
            assertEquals(page, bounds("settings-page"))
            // Tap outside the visible icon button, just inside its 48dp hit area.
            onNodeWithTag("close-settings").performTouchInput { click(center.copy(x = center.x - 22f)) }
            onNodeWithTag("settings-page").assertDoesNotExist()
        }
}
