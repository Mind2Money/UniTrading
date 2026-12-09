package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.graphics.toAwtImage
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.ReplayRecords
import com.unitrading.app.SnapshotStore
import com.unitrading.broker.*
import com.unitrading.chart.ReplayDrawdown
import com.unitrading.chart.ReplayRiskConfig
import com.unitrading.chart.OrderTagButtons
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class ReplayConsistencyUiTest {
    @get:Rule val compose = createComposeRule()
    private fun chartButtons() = compose.onNodeWithTag("trading-chart").fetchSemanticsNode().config[OrderTagButtons]
    private fun closePositionOnChart() {
        val at = chartButtons().entries.first { it.key.startsWith("平仓 ") }.value.center
        compose.onNodeWithTag("trading-chart").performMouseInput { click(at) }
    }

    private fun confirmSettlement(tag: String, check: () -> Unit = {}) {
        // The local write is synchronous. One frame applies the new dialog state;
        // waiting for global idleness can keep advancing the live chart render loop.
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag(tag).performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("replay-success").assertDoesNotExist()
            compose.runOnUiThread(check)
            compose.mainClock.advanceTimeByFrame()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
    private val instrument = Instrument("MES", "MES future", "期货", 2, tickSize = 25,
        tickValueMicrosPerLot = 1_250_000, minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
    private val start = Instant.parse("2026-11-23T22:57:00Z").toEpochMilli()
    private fun config(target: Long, consistency: Int = 0) = ReplayRiskConfig(
        50_000_000_000, 2_000_000_000, target, ReplayDrawdown.STATIC, maxDailyLossMicros = 1_000_000_000, consistencyPercent = consistency)

    private fun open(bars: List<Candle>, config: ReplayRiskConfig, records: ReplayRecords, exited: AtomicBoolean): MutableState<Boolean> {
        val visible = mutableStateOf(true)
        compose.setContent { TradingTheme {
            if (visible.value) HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false, ChartTimeZone.SHANGHAI,
                bars, emptyList(), skipConfirmation = true, riskConfig = config), records = records) { exited.set(true); visible.value = false }
        } }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("review-order").fetchSemanticsNodes().isNotEmpty() }
        return visible
    }

    @Test fun dailyConsistencyFlattensAndReopensTradingNextDay() {
        val bars = listOf(Candle(start, 10_000, 10_025, 9_975, 10_000),
            Candle(start + 60_000, 10_000, 10_400, 10_000, 10_000),
            Candle(Instant.parse("2026-11-23T23:01:00Z").toEpochMilli(), 10_000, 10_025, 9_975, 10_000))
        open(bars, config(50_000_000, 40), ReplayRecords(MemorySnapshotStore()), AtomicBoolean())
        val folder = File(System.getenv("GITHUB_WORKSPACE") ?: ".", "composeApp/build/replay-consistency-ui").also { it.mkdirs() }
        ImageIO.write(compose.onNodeWithTag("historical-replay").captureToImage().toAwtImage(), "png", File(folder, "replay.png"))
        compose.onNodeWithTag("order-estimates-toggle").assertDoesNotExist()
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-next").performClick()
        compose.onNodeWithTag("replay-realized").assertTextContains("+20.00", substring = true)
        compose.onNodeWithTag("replay-consistency-status").assertTextContains("已触及", substring = true)
        compose.onNodeWithTag("replay-trade-count").assertTextContains("成交 1 笔", substring = true)
        assertFalse(chartButtons().keys.any { it.startsWith("平仓 ") })
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        compose.onNodeWithTag("replay-next").performClick()
        compose.onNodeWithTag("review-order").assertIsEnabled()
        compose.onNodeWithTag("replay-consistency-status").assertTextContains("每日", substring = true)
    }

    @Test fun reachingTheGoalCanSaveAnalyzeAndRestartWithoutExiting() {
        val bars = listOf(Candle(start, 10_000, 10_025, 9_975, 10_000),
            Candle(start + 60_000, 10_000, 10_100, 10_000, 10_000))
        val records = ReplayRecords(MemorySnapshotStore())
        val exited = AtomicBoolean()
        open(bars, config(5_000_000), records, exited)
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-next").performClick()
        compose.onNodeWithTag("replay-success").assertIsDisplayed()
        val folder = File(System.getenv("GITHUB_WORKSPACE") ?: ".", "composeApp/build/replay-consistency-ui").also { it.mkdirs() }
        ImageIO.write(compose.onNodeWithTag("replay-success").captureToImage().toAwtImage(), "png", File(folder, "success.png"))
        compose.onNodeWithTag("replay-success-save").assertTextContains("保存本次回放")
        compose.onNodeWithTag("replay-success-discard").assertTextContains("不保存本次回放")
        confirmSettlement("replay-success-save") {
            assertFalse(exited.get())
            val record = records.list().single()
            assertEquals("已达成", record.status)
            assertEquals(1, record.trades.size)
            assertEquals(5_000_000L, record.trades.single().netPnlMicros)
            assertEquals(50_005_000_000L, record.finalEquityMicros)
        }
        compose.onNodeWithTag("replay-restart-completed").assertDoesNotExist()
        compose.onNodeWithTag("replay-tab-1").performClick()
        compose.onNodeWithTag("replay-current-report").performClick()
        compose.onNodeWithTag("replay-dashboard").performScrollToNode(hasTestTag("replay-report-trade-count"))
        compose.onNodeWithTag("replay-report-trade-count").assertTextContains("1 笔", substring = true)
        compose.onNodeWithTag("replay-report-close").performClick()
        compose.onNodeWithTag("replay-reset").performScrollTo().performClick()
        compose.onNodeWithTag("replay-confirm-reset").performClick()
        compose.onNodeWithTag("replay-restart-finished").performClick()
        compose.onNodeWithTag("replay-next").assertIsEnabled()
        compose.onNodeWithTag("replay-close").performClick()
        compose.runOnUiThread { assertTrue(exited.get()); assertEquals("已达成", records.list().single().status) }
    }

    @Test fun gapToGoalClosesBeforeLaterIntrabarLoss() {
        val bars = listOf(Candle(start, 10_000, 10_025, 9_975, 10_000),
            Candle(start + 60_000, 10_100, 10_100, 9_900, 9_975))
        val records = ReplayRecords(MemorySnapshotStore())
        val exited = AtomicBoolean()
        val visible = open(bars, config(5_000_000).copy(maxDailyLossMicros = 1_000_000), records, exited)
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-next").performClick()
        compose.onNodeWithTag("replay-success").assertIsDisplayed()
        confirmSettlement("replay-success-save") {
            assertFalse(exited.get())
            assertEquals(5_000_000L, records.list().single().trades.single().netPnlMicros)
            visible.value = false
        }
    }

    @Test fun closingAfterSavingKeepsTheCompletedRecord() {
        val bars = listOf(Candle(start, 10_000, 10_025, 9_975, 10_000),
            Candle(start + 60_000, 10_000, 10_100, 10_000, 10_000))
        val records = ReplayRecords(MemorySnapshotStore())
        val exited = AtomicBoolean()
        open(bars, config(5_000_000), records, exited)
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-next").performClick()
        confirmSettlement("replay-success-save")
        compose.onNodeWithTag("replay-close").performClick()
        compose.onNodeWithText("关闭回放").performClick()
        compose.runOnUiThread { assertTrue(exited.get()); assertEquals("已达成", records.list().single().status) }
    }

    @Test fun unsavedResultRemainsAnalyzableAfterRestartButDisappearsOnExit() {
        val bars = listOf(Candle(start, 10_000, 10_025, 9_975, 10_000),
            Candle(start + 60_000, 10_000, 10_050, 10_000, 10_050),
            Candle(start + 120_000, 10_050, 10_200, 10_050, 10_050))
        val records = ReplayRecords(MemorySnapshotStore())
        val exited = AtomicBoolean()
        val visible = open(bars, config(10_000_000), records, exited)
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-next").performClick()
        closePositionOnChart()
        compose.waitUntil(5_000) { records.list().isNotEmpty() }
        val recordId = compose.runOnUiThread { records.list().single().also { assertEquals(1, it.trades.size) }.id }
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-next").performClick()
        compose.onNodeWithTag("replay-success").assertIsDisplayed()
        confirmSettlement("replay-success-discard") { assertFalse(exited.get()); assertTrue(records.list().isEmpty()) }
        compose.onNodeWithTag("replay-tab-1").performClick()
        compose.onNodeWithTag("replay-current-report").performClick()
        compose.onNodeWithTag("replay-dashboard").performScrollToNode(hasTestTag("replay-report-trade-count"))
        compose.onNodeWithTag("replay-report-trade-count").assertTextContains("2 笔", substring = true)
        compose.onNodeWithTag("replay-dashboard").performScrollToNode(hasTestTag("replay-description-edit"))
        compose.onNodeWithTag("replay-description-edit").performClick()
        compose.onNodeWithTag("replay-description").performTextInput("临时备注")
        compose.onNodeWithTag("replay-description-edit").performClick()
        compose.runOnUiThread { assertTrue(records.list().isEmpty()) }
        compose.onNodeWithTag("replay-report-close").performClick()
        compose.onNodeWithTag("replay-reset").performScrollTo().performClick()
        compose.onNodeWithTag("replay-confirm-reset").performClick()
        compose.onNodeWithTag("replay-restart-finished").performClick()
        compose.onNodeWithTag("replay-next").assertIsEnabled()
        compose.onNodeWithTag("replay-records-picker").performClick()
        compose.onNodeWithText("临时记录将在关闭回放后清除").assertExists()
        compose.onNodeWithTag("replay-record-$recordId").performClick()
        compose.onNodeWithTag("replay-description-edit").assertExists()
        compose.onNodeWithText("临时备注").assertExists()
        compose.onNodeWithTag("replay-dashboard").performScrollToNode(hasTestTag("replay-report-trade-count"))
        compose.onNodeWithTag("replay-report-trade-count").assertTextContains("2 笔", substring = true)
        compose.onNodeWithTag("replay-report-close").performClick()
        compose.onNodeWithTag("replay-close").performClick()
        compose.runOnUiThread { assertTrue(exited.get()); assertTrue(records.list().isEmpty()); visible.value = true }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("replay-tab-1").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("replay-tab-1").performClick()
        compose.onNodeWithTag("replay-records-picker").performClick()
        compose.onNodeWithText("暂无已保存的回放记录").assertExists()
        compose.onNodeWithTag("replay-record-$recordId").assertDoesNotExist()
    }

    @Test fun saveFailureDoesNotExitOrDiscardTheCompletedSession() {
        val store = object : SnapshotStore {
            override fun read(key: String): String? = null
            override fun write(key: String, value: String) { error("存储不可用") }
        }
        val bars = listOf(Candle(start, 10_000, 10_025, 9_975, 10_000),
            Candle(start + 60_000, 10_000, 10_100, 10_000, 10_000))
        val exited = AtomicBoolean()
        open(bars, config(5_000_000), ReplayRecords(store), exited)
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-next").performClick()
        compose.onNodeWithTag("replay-success-save").performClick()
        compose.onNodeWithTag("replay-success-error").assertTextContains("回放记录保存失败", substring = true)
        compose.onNodeWithTag("replay-success").assertExists()
        assertFalse(exited.get())
    }

    @Test fun failedRemovalOfAnAutosaveKeepsTheChoiceOpen() {
        val memory = MemorySnapshotStore()
        val store = object : SnapshotStore {
            var failWrites = false
            override fun read(key: String) = memory.read(key)
            override fun write(key: String, value: String) {
                if (failWrites) error("存储不可用")
                memory.write(key, value)
            }
        }
        val bars = listOf(Candle(start, 10_000, 10_025, 9_975, 10_000),
            Candle(start + 60_000, 10_000, 10_050, 10_000, 10_050),
            Candle(start + 120_000, 10_050, 10_200, 10_050, 10_050))
        val records = ReplayRecords(store)
        val exited = AtomicBoolean()
        open(bars, config(10_000_000), records, exited)
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-next").performClick()
        closePositionOnChart()
        compose.waitUntil(5_000) { records.list().isNotEmpty() }
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-next").performClick()
        compose.runOnUiThread { store.failWrites = true }
        compose.onNodeWithTag("replay-success-discard").performClick()
        compose.onNodeWithTag("replay-success-error").assertTextContains("回放记录删除失败", substring = true)
        compose.onNodeWithTag("replay-success").assertExists()
        compose.runOnUiThread { assertEquals(1, records.list().size); store.failWrites = false }
        confirmSettlement("replay-success-discard") { assertTrue(records.list().isEmpty()); assertFalse(exited.get()) }
    }

    @Test fun unsavedResultWorksWhenStorageIsUnavailableAndNoEarlierSnapshotExists() {
        val store = object : SnapshotStore {
            override fun read(key: String): String? = null
            override fun write(key: String, value: String) { error("存储不可用") }
        }
        val bars = listOf(Candle(start, 10_000, 10_025, 9_975, 10_000),
            Candle(start + 60_000, 10_000, 10_100, 10_000, 10_000))
        val exited = AtomicBoolean()
        open(bars, config(5_000_000), ReplayRecords(store), exited)
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-next").performClick()
        confirmSettlement("replay-success-discard")
        compose.onNodeWithTag("replay-tab-1").performClick()
        compose.onNodeWithTag("replay-current-report").performClick()
        compose.onNodeWithTag("replay-dashboard").performScrollToNode(hasTestTag("replay-report-trade-count"))
        compose.onNodeWithTag("replay-report-trade-count").assertTextContains("1 笔", substring = true)
        assertFalse(exited.get())
        compose.onNodeWithTag("replay-report-close").performClick()
        compose.onNodeWithTag("replay-close").performClick()
        compose.onNodeWithText("关闭回放").performClick()
        assertTrue(exited.get())
    }
}
