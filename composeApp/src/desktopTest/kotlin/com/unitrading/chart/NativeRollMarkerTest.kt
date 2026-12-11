package com.unitrading.chart

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import com.unitrading.broker.*
import kotlinx.datetime.LocalDate
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals

class NativeRollMarkerTest {
    @get:Rule val compose = createComposeRule()

    private val date = LocalDate(2026, 12, 15)
    private val stamp = nativeDateStamp(date)
    private val product = FuturesProductId("CME", "ES", "America/Chicago")
    private val old = DatedFuturesContract(product, BrokerFuturesId("test", 1, 2, 3, "ESZ6"), 2026, 12,
        LocalDate(2026, 12, 18), stamp + 3 * Timeframe.D1.millis, 2, 25, 50.0, "USD", false)
    private val next = old.copy(broker = BrokerFuturesId("test", 1, 4, 5, "ESH7"), year = 2027, month = 3,
        expirationDate = LocalDate(2027, 3, 19), lastTradeAt = stamp + 94 * Timeframe.D1.millis)
    private val roll = FuturesRollBoundary(old, next, stamp, date, LocalDate(2026, 12, 14), "VOLUME_ROLL", "test")
    private fun bar(time: Long) = Candle(time, 100, 101, 99, 100)

    @Test fun markerProvidesContractDetailsWithoutAClickAction() {
        compose.setContent { MaterialTheme { NativeRollMarker(listOf(roll), Modifier) } }
        compose.onNodeWithTag("native-roll-marker", useUnmergedTree = true).assertHasNoClickAction()
        compose.onNodeWithContentDescription("合约换月 周二 2026-12-15，ESZ6至ESH7", useUnmergedTree = true).assertExists()
    }

    @Test fun markerFollowsTheActualVisibleSessionOrItsHigherTimeframeBucket() {
        val bars = listOf(bar(stamp - Timeframe.D1.millis), bar(stamp), bar(stamp + Timeframe.H1.millis))
        assertEquals(mapOf(1 to listOf(roll)), nativeRollMarkerSlots(bars, 0..2, Timeframe.H1, listOf(roll)))
        assertEquals(emptyMap(), nativeRollMarkerSlots(bars, 0..0, Timeframe.H1, listOf(roll)))
        assertEquals(emptyMap(), nativeRollMarkerSlots(listOf(bar(stamp + Timeframe.D1.millis)), 0..0, Timeframe.D1, listOf(roll)))
        val week = Timeframe.ofMinutes(7 * 1440)
        assertEquals(mapOf(0 to listOf(roll)), nativeRollMarkerSlots(bars.take(1), 0..0, week, listOf(roll)))
    }
}
