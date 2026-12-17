package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.UiLanguage
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ChartTimeZonePickerUiTest {
    private val winter = Instant.parse("2026-12-16T16:19:00Z").toEpochMilliseconds()
    private val summer = Instant.parse("2026-07-06T14:30:00Z").toEpochMilliseconds()

    @Test fun currentZoneMarketClocksAndFixedOffsetsRemainDistinct() =
        runDesktopComposeUiTest(width = 836, height = 780) {
            val at = mutableStateOf<Long?>(winter)
            val nav = SettingsNavigation()
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.1f)) {
                    TradingTheme {
                        ChartTimeZoneDialog("图表时区", ChartTimeZone.SHANGHAI, at.value, "tz", {}, navigation = nav) { true }
                    }
                }
            }
            onNodeWithTag("tz-current").assertIsDisplayed().assertTextContains("上海", substring = true)
            val shanghai = onNodeWithTag("tz-SHANGHAI").assertIsDisplayed().assertIsSelected()
            shanghai.assertTextContains("00:19").assertTextContains("周四")
            val chicago = onNodeWithTag("tz-CHICAGO").assertIsDisplayed()
            chicago.assertTextContains("10:19").assertTextContains("周三").assertTextContains("UTC-6")
            val first = onNodeWithTag("tz-UTC_MINUS_12").fetchSemanticsNode().boundsInRoot
            val second = onNodeWithTag("tz-UTC_MINUS_11").fetchSemanticsNode().boundsInRoot
            assertTrue(first.right <= second.left && first.top == second.top)
            assertTrue(chicago.fetchSemanticsNode().boundsInRoot.bottom <= first.top)
            onNodeWithTag("tz-UTC_PLUS_8").assertIsNotSelected()
            runOnIdle { at.value = summer }
            chicago.assertTextContains("09:30").assertTextContains("UTC-5")
            onNodeWithTag("tz-UTC_MINUS_6").assertTextContains("UTC-6")
            onNodeWithTag("tz-UTC_PLUS_14").assertIsDisplayed()
            onNodeWithTag("tz-current").assertIsDisplayed()
            runOnIdle { at.value = null }
            chicago.performScrollTo().assertTextContains("等待行情")
            shanghai.assertTextContains("UTC+8")
        }

    @Test fun bilingualAndExactOffsetSearchRetainTheRightChoiceOnNarrowScreens() =
        runDesktopComposeUiTest(width = 360, height = 640) {
            var saved: ChartTimeZone? = null
            var dismissed = false
            setContent {
                CompositionLocalProvider(LocalLanguage provides UiLanguage.ENGLISH, LocalDensity provides Density(1f, 1.1f)) {
                    TradingTheme {
                        ChartTimeZoneDialog("回放时区", ChartTimeZone.UTC_PLUS_8, winter, "tz", { dismissed = true }) {
                            saved = it
                            true
                        }
                    }
                }
            }
            val search = onNodeWithTag("tz-search").assertIsDisplayed()
            search.performTextReplacement("纽约")
            onNodeWithTag("tz-NEW_YORK").assertIsDisplayed().assertTextContains("New York")
            onNodeWithTag("tz-CHICAGO").assertDoesNotExist()
            search.performTextReplacement("UTC+1")
            onNodeWithTag("tz-UTC_PLUS_1").assertIsDisplayed()
            onNodeWithTag("tz-UTC_PLUS_10").assertDoesNotExist()
            search.performTextReplacement("−05:00")
            onNodeWithTag("tz-NEW_YORK").assertIsDisplayed()
            onNodeWithTag("tz-UTC_MINUS_5").assertIsDisplayed()
            search.performTextReplacement("unlisted")
            onNodeWithText("No matching time zones").assertIsDisplayed()
            onNodeWithTag("tz-search-clear").performClick()
            onNodeWithTag("tz-TOKYO").assertExists()
            search.performTextReplacement("UTC+08:00")
            onNodeWithTag("tz-UTC_PLUS_8").assertIsSelected()
            onNodeWithTag("tz-SHANGHAI").assertIsNotSelected().performClick()
            waitForIdle()
            assertEquals(ChartTimeZone.SHANGHAI, saved)
            assertTrue(dismissed)
        }

    @Test fun retryKeepsSearchAndDoesNotChangeSelectionUntilSaveSucceeds() =
        runDesktopComposeUiTest(width = 640, height = 520) {
            var dismissed = false
            var attempts = 0
            setContent {
                TradingTheme {
                    ChartTimeZoneDialog("监控时区", ChartTimeZone.LONDON, summer, "tz", { dismissed = true }) {
                        assertEquals(ChartTimeZone.CHICAGO, it)
                        ++attempts == 2
                    }
                }
            }
            onNodeWithTag("tz-search").performTextInput("chicago")
            val choice = onNodeWithTag("tz-CHICAGO")
            choice.assertTextContains("芝加哥").performClick()
            onNodeWithText("时区保存失败，请重试。").assertIsDisplayed()
            assertFalse(dismissed)
            onNodeWithTag("tz-search").assertTextContains("chicago")
            choice.assertIsNotSelected().performClick()
            waitForIdle()
            assertTrue(dismissed)
            assertEquals(2, attempts)
        }
}
