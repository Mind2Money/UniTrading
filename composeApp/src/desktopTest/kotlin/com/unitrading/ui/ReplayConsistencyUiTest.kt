package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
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
        renderAfter { compose.onNodeWithTag("trading-chart").performMouseInput { click(at) } }
    }

    private fun renderAfter(action: () -> Unit) {
        action()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
    }

    private fun click(tag: String) = renderAfter { compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick) }

    private fun scrollReportTo(index: Int) = renderAfter { compose.onNodeWithTag("replay-dashboard").performScrollToIndex(index) }

    private fun confirmSettlement(tag: String, check: () -> Unit = {}) {
        click(tag)
        compose.onNodeWithTag("replay-success").assertDoesNotExist()
        renderAfter { compose.runOnUiThread(check) }
    }

    private val instrument = Instrument("MES", "MES future", "期货", 2, tickSize = 25,
        tickValueMicrosPerLot = 1_250_000, minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
    private val start = Instant.parse("2026-11-23T22:57:00Z").toEpochMilli()
    private fun config(target: Long, consistency: Int = 0) = ReplayRiskConfig(
        50_000_000_000, 2_000_000_000, target, ReplayDrawdown.STATIC, allowOvernight = true,
        maxDailyLossMicros = 1_000_000_000, consistencyPercent = consistency)

    private fun open(bars: List<Candle>, config: ReplayRiskConfig, records: ReplayRecords, exited: AtomicBoolean): MutableState<Boolean> {
        val visible = mutableStateOf(true)
        compose.setContent { TradingTheme {
            if (visible.value) HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false, ChartTimeZone.SHANGHAI,
                bars, emptyList(), skipConfirmation = true, riskConfig = config), records = records) { exited.set(true); visible.value = false }
        } }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("review-order").fetchSemanticsNodes().isNotEmpty() }
        // Keep chart and overlay frames under the test clock after initial composition.
        // Automatic idle waiting also runs during semantics lookup, even after settlement.
        compose.mainClock.autoAdvance = false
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
        click("review-order")
        click("replay-next")
        compose.onNodeWithTag("replay-realized").assertTextContains("+20.00", substring = true)
        compose.onNodeWithTag("replay-consistency-status").assertTextContains("已触及", substring = true)
        compose.onNodeWithTag("replay-trade-count").assertTextContains("成交 1 笔", substring = true)
        assertFalse(chartButtons().keys.any { it.startsWith("平仓 ") })
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        click("replay-next")
        compose.onNodeWithTag("review-order").assertIsEnabled()
        compose.onNodeWithTag("replay-consistency-status").assertTextContains("每日", substring = true)
    }

    @Test fun reachingTheGoalCanSaveAnalyzeAndRestartWithoutExiting() {
        val bars = listOf(Candle(start, 10_000, 10_025, 9_975, 10_000),
            Candle(start + 60_000, 10_000, 10_100, 10_000, 10_000))
        val records = ReplayRecords(MemorySnapshotStore())
        val exited = AtomicBoolean()
        open(bars, config(5_000_000), records, exited)
        click("review-order")
        click("replay-next")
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
        click("replay-tab-1")
        click("replay-current-report")
        scrollReportTo(4)
        compose.onNodeWithTag("replay-report-trade-count").assertTextContains("1 笔", substring = true)
        click("replay-report-close")
        click("replay-reset")
        click("replay-confirm-reset")
        click("replay-restart-finished")
        compose.onNodeWithTag("replay-next").assertIsEnabled()
        click("replay-close")
        compose.runOnUiThread { assertTrue(exited.get()); assertEquals("已达成", records.list().single().status) }
    }

    @Test fun gapToGoalClosesBeforeLaterIntrabarLoss() {
        val bars = listOf(Candle(start, 10_000, 10_025, 9_975, 10_000),
            Candle(start + 60_000, 10_100, 10_100, 9_900, 9_975))
        val records = ReplayRecords(MemorySnapshotStore())
        val exited = AtomicBoolean()
        val visible = open(bars, config(5_000_000).copy(maxDailyLossMicros = 1_000_000), records, exited)
        click("review-order")
        click("replay-next")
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
        click("review-order")
        click("replay-next")
        confirmSettlement("replay-success-save")
        click("replay-close")
        renderAfter { compose.onNodeWithText("关闭回放").performSemanticsAction(SemanticsActions.OnClick) }
        compose.runOnUiThread { assertTrue(exited.get()); assertEquals("已达成", records.list().single().status) }
    }

    @Test fun unsavedResultRemainsAnalyzableAfterRestartButDisappearsOnExit() {
        val bars = listOf(Candle(start, 10_000, 10_025, 9_975, 10_000),
            Candle(start + 60_000, 10_000, 10_050, 10_000, 10_050),
            Candle(start + 120_000, 10_050, 10_200, 10_050, 10_050))
        val records = ReplayRecords(MemorySnapshotStore())
        val exited = AtomicBoolean()
        val visible = open(bars, config(10_000_000), records, exited)
        click("review-order")
        click("replay-next")
        closePositionOnChart()
        compose.waitUntil(5_000) { records.list().isNotEmpty() }
        val recordId = compose.runOnUiThread { records.list().single().also { assertEquals(1, it.trades.size) }.id }
        click("review-order")
        click("replay-next")
        compose.onNodeWithTag("replay-success").assertIsDisplayed()
        confirmSettlement("replay-success-discard") { assertFalse(exited.get()); assertTrue(records.list().isEmpty()) }
        click("replay-tab-1")
        click("replay-current-report")
        scrollReportTo(4)
        compose.onNodeWithTag("replay-report-trade-count").assertTextContains("2 笔", substring = true)
        scrollReportTo(0)
        click("replay-description-edit")
        renderAfter { compose.onNodeWithTag("replay-description").performTextInput("临时备注") }
        click("replay-description-edit")
        compose.runOnUiThread { assertTrue(records.list().isEmpty()) }
        click("replay-report-close")
        click("replay-reset")
        click("replay-confirm-reset")
        click("replay-restart-finished")
        compose.onNodeWithTag("replay-next").assertIsEnabled()
        click("replay-records-picker")
        compose.onNodeWithText("临时记录将在关闭回放后清除").assertExists()
        click("replay-record-$recordId")
        compose.onNodeWithTag("replay-description-edit").assertExists()
        compose.onNodeWithText("临时备注").assertExists()
        scrollReportTo(4)
        compose.onNodeWithTag("replay-report-trade-count").assertTextContains("2 笔", substring = true)
        click("replay-report-close")
        click("replay-close")
        click("confirm-close-replay")
        renderAfter {
            compose.runOnUiThread {
                assertTrue(exited.get())
                assertTrue(records.list().isEmpty())
                visible.value = true
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("replay-tab-1").fetchSemanticsNodes().isNotEmpty() }
        click("replay-tab-1")
        click("replay-records-picker")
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
        click("review-order")
        click("replay-next")
        click("replay-success-save")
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
        click("review-order")
        click("replay-next")
        closePositionOnChart()
        compose.waitUntil(5_000) { records.list().isNotEmpty() }
        click("review-order")
        click("replay-next")
        compose.runOnUiThread { store.failWrites = true }
        click("replay-success-discard")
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
        click("review-order")
        click("replay-next")
        confirmSettlement("replay-success-discard")
        click("replay-tab-1")
        click("replay-current-report")
        scrollReportTo(4)
        compose.onNodeWithTag("replay-report-trade-count").assertTextContains("1 笔", substring = true)
        assertFalse(exited.get())
        click("replay-report-close")
        click("replay-close")
        renderAfter { compose.onNodeWithText("关闭回放").performSemanticsAction(SemanticsActions.OnClick) }
        assertTrue(exited.get())
    }
}
