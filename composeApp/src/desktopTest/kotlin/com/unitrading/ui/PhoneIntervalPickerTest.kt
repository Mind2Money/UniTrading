package com.unitrading.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.Timeframe
import com.unitrading.chart.IntervalControl
import com.unitrading.chart.IntervalOptions
import com.unitrading.chart.RangeIntervalOptions
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PhoneIntervalPickerTest {
    private fun phone(
        range: Int? = null, custom: List<Timeframe> = emptyList(),
        favorites: List<Timeframe> = Timeframe.defaultFavorites,
        assertions: ComposeUiTest.(List<Timeframe>) -> Unit,
    ) = runDesktopComposeUiTest(width = 360, height = 700) {
        val changes = mutableListOf<Timeframe>()
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                var frame by remember { mutableStateOf(Timeframe.M5) }
                var ticks by remember { mutableStateOf(range) }
                var saved by remember { mutableStateOf(custom) }
                var stars by remember { mutableStateOf(favorites) }
                Box(Modifier.requiredSize(360.dp, 700.dp).padding(top = 96.dp)) {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                        Spacer(Modifier.width(88.dp))
                        IntervalControl(frame, { frame = it; ticks = null; changes.add(it) },
                            IntervalOptions(custom = saved, favorites = stars, onToggleFavorite = {
                                stars = if (it in stars) stars - it else stars + it
                            }, onAddCustom = { saved = saved + it }, range = RangeIntervalOptions(ticks, { ticks = it }, {})),
                            toolbarScrolls = true, phoneWheel = true)
                        Spacer(Modifier.width(480.dp))
                    }
                }
            }
        }
        assertions(changes)
    }

    @Test fun phoneChartUsesTheWheelInTheOriginalToolbar() = runDesktopComposeUiTest(width = 390, height = 840) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                Box(Modifier.requiredSize(390.dp, 840.dp)) { TradingScreen(runtime) }
            }
        }
        val chip = onNodeWithTag("interval-menu").assertIsDisplayed()
        val symbol = onNodeWithTag("chart-symbol").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val button = chip.fetchSemanticsNode().boundsInRoot
        assertTrue(button.left >= symbol.right && button.center.y in symbol.top..symbol.bottom)
        val interval = hasAnyAncestor(hasTestTag("interval-menu"))
        onNode(interval and hasText("5m")).assertExists()
        chip.performTouchInput { down(center); moveBy(Offset(0f, -22f)) }
        onNodeWithTag("phone-interval-wheel").assertIsDisplayed()
        chip.performTouchInput { up() }
        onNodeWithTag("phone-interval-wheel").assertDoesNotExist()
        onNode(interval and hasText("15m")).assertExists()
    }

    @Test fun dragUpdatesPreviewAndCommitsOnlyOnRelease() = phone { changes ->
        val chip = onNodeWithTag("interval-menu")
        chip.performTouchInput {
            down(center)
            repeat(22) { moveBy(Offset(0f, -1f)) }
        }
        onNodeWithTag("phone-interval-wheel").assertIsDisplayed()
        onNodeWithTag("phone-interval-wheel-${Timeframe.defaultFavorites.indexOf(Timeframe.M15)}").assertIsSelected()
        assertTrue(changes.isEmpty())
        chip.performTouchInput { up() }
        waitForIdle()
        assertEquals(listOf(Timeframe.M15), changes)
        onNodeWithTag("phone-interval-wheel").assertDoesNotExist()
        chip.performTouchInput { down(center); moveBy(Offset(0f, 22f)); up() }
        waitForIdle()
        assertEquals(listOf(Timeframe.M15, Timeframe.M5), changes)
    }

    @Test fun cancelReturnToStartAndHorizontalScrollDoNotChangeTheChart() = phone { changes ->
        val chip = onNodeWithTag("interval-menu")
        // The desktop injector discards cancel(). A second pointer interrupts the real recognizer.
        chip.performTouchInput { down(0, center); moveBy(Offset(0f, 65f)) }
        onNodeWithTag("phone-interval-wheel").assertIsDisplayed()
        chip.performTouchInput { down(1, center); up(1); up(0) }
        waitForIdle()
        onNodeWithTag("phone-interval-wheel").assertDoesNotExist()
        chip.performTouchInput { down(center); moveBy(Offset(0f, 22f)); moveBy(Offset(0f, -22f)); up() }
        waitForIdle()
        onNodeWithTag("phone-interval-wheel").assertDoesNotExist()
        val initial = chip.fetchSemanticsNode().boundsInRoot.left
        chip.performTouchInput { down(center); moveBy(Offset(-32f, 1f)); moveBy(Offset(-16f, 0f)); up() }
        waitForIdle()
        assertTrue(chip.fetchSemanticsNode().boundsInRoot.left < initial)
        onNodeWithTag("phone-interval-wheel").assertDoesNotExist()
        assertTrue(changes.isEmpty())
    }

    @Test fun weeklyPresetAppearsInAllPeriodsAndUsesWInThePhoneToolbar() = phone { changes ->
        onNodeWithTag("interval-menu").performClick()
        onNodeWithTag("phone-period-all").performClick()
        onNodeWithText("1周").performScrollTo().performClick()
        waitForIdle()
        assertEquals(listOf(Timeframe.W1), changes)
        onNode(hasAnyAncestor(hasTestTag("interval-menu")) and hasText("W")).assertExists()
    }

    @Test fun phoneWheelOffersSavedCustomTimeButNotRange() =
        phone(custom = listOf(Timeframe.ofMinutes(7))) { changes ->
            onNodeWithTag("interval-menu").performTouchInput { click() }
            onNodeWithTag("phone-interval-wheel").assertIsDisplayed()
            onNodeWithTag("phone-interval-more").assertDoesNotExist()
            onNodeWithTag("interval-custom-count").assertDoesNotExist()
            onNodeWithTag("interval-group-range").assertDoesNotExist()
            onNodeWithText("7分钟").assertDoesNotExist()
            onNodeWithText("10分钟").assertDoesNotExist()
            onNodeWithTag("phone-period-all").performClick()
            onNodeWithText("7分钟").performScrollTo().assertIsDisplayed()
            onNodeWithText("10分钟").performScrollTo().performClick()
            waitForIdle()
            assertEquals(listOf(Timeframe.ofMinutes(10)), changes)
            onNodeWithTag("phone-interval-wheel").assertDoesNotExist()
        }

    @Test fun starWithoutSwitchingThenCreateAndReuseCustomInterval() = phone { changes ->
        val chip = onNodeWithTag("interval-menu")
        chip.performClick()
        val frame = Timeframe.ofMinutes(10)
        onNodeWithTag("phone-period-all").performClick()
        onNodeWithTag("interval-favorite-${frame.id}").performScrollTo().performClick()
        onNodeWithTag("phone-quick-${frame.id}").assertExists()
        onNodeWithTag("interval-favorite-${frame.id}").performScrollTo().performClick()
        onNodeWithTag("phone-quick-${frame.id}").assertDoesNotExist()
        assertTrue(changes.isEmpty())
        onNodeWithTag("phone-period-custom").performClick()
        onNodeWithTag("interval-custom-count").performTextInput("7")
        onNodeWithTag("interval-custom-add").performClick()
        val custom = Timeframe.ofMinutes(7)
        assertEquals(listOf(custom), changes)
        chip.performClick()
        onNodeWithTag("interval-group-range").assertDoesNotExist()
        onNodeWithTag("interval-favorite-${custom.id}").performScrollTo().performClick()
        onNodeWithText("5分钟").performScrollTo().performClick()
        chip.performClick()
        onNodeWithTag("phone-quick-${custom.id}").performScrollTo().performClick()
        assertEquals(listOf(custom,Timeframe.M5,custom), changes)
    }

    @Test fun swipingFromAnUnstarredFrameUsesAdjacentFavorites() =
        phone(favorites = listOf(Timeframe.M15, Timeframe.M1)) { changes ->
            val chip = onNodeWithTag("interval-menu")
            chip.performTouchInput { down(center); moveBy(Offset(0f, -22f)); up() }
            waitForIdle()
            assertEquals(listOf(Timeframe.M15), changes)
            chip.performClick()
            onNodeWithTag("phone-period-all").performClick()
            onNodeWithText("5分钟").performScrollTo().performClick()
            chip.performTouchInput { down(center); moveBy(Offset(0f, 22f)); up() }
            waitForIdle()
            assertEquals(listOf(Timeframe.M15, Timeframe.M5, Timeframe.M1), changes)
        }

    @Test fun emptyFavoritesDoNotFallBackToPresets() = phone(favorites = emptyList()) { changes ->
        val chip = onNodeWithTag("interval-menu")
        chip.performTouchInput { down(center); moveBy(Offset(0f, -44f)); up() }
        waitForIdle()
        assertTrue(changes.isEmpty())
        onNodeWithTag("phone-interval-wheel").assertDoesNotExist()
        chip.performClick()
        onNodeWithTag("phone-period-list").assertIsDisplayed()
        onNodeWithTag("interval-favorite-${Timeframe.M15.id}").performScrollTo().performClick()
        onNodeWithTag("phone-period-stars").performClick()
        onNodeWithTag("phone-interval-wheel-0").assertIsSelected().performClick()
        waitForIdle()
        assertEquals(listOf(Timeframe.M15), changes)
    }

    @Test fun restoredRangeIsNotAChoiceAndCanBeReplacedByAPreset() = phone(range = 8) { changes ->
        onNodeWithText("8r").assertExists()
        onNodeWithTag("interval-menu").performTouchInput { click() }
        val wheel = hasAnyAncestor(hasTestTag("phone-interval-wheel"))
        onNode(wheel and hasText("8r")).assertDoesNotExist()
        assertTrue(changes.isEmpty())
        onNode(wheel and hasText("5分钟")).performClick()
        waitForIdle()
        onNodeWithText("8r").assertDoesNotExist()
        assertEquals(listOf(Timeframe.M5), changes)
        onNodeWithTag("interval-menu").performTouchInput { click() }
        onNodeWithTag("phone-interval-wheel").performTouchInput {
            down(center); moveBy(Offset(0f, -40f)); up()
        }
        waitForIdle()
        assertEquals(listOf(Timeframe.M5, Timeframe.M15), changes)
    }
}
