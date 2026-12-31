package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class CopyWorkspaceTest {
    private val leader = CopyAccount("TDV", "1000264")
    private val child = CopyAccount("Rithmic", "1000634")
    private val backup = CopyAccount("TDV", "1000480")
    private val g = CopyGroup("desk", "纳指日内", leader, followers = listOf(
        CopyFollower(child, size = CopySize.RATIO, value = 1.5), CopyFollower(backup, paused = true)))
    private val route = CopyRouteKey(child, "NQH7")
    private val setup = CopyTrialSetup("NQH7", g.members().associateWith { 10 })
    private fun held(size: Long) = CopyBook(listOf(
        CopyExposureRow("NQH7", size, 0, 1, true, true, false, stopLots = size)), complete = true)
    private val view = CopyView(
        groups = listOf(g, g.copy(id = "second", name = "标普短线", master = CopyAccount("TDV", "502"), followers = emptyList())),
        active = setOf(g.id), runningFollowers = mapOf(g.id to setOf(child)),
        accounts = listOf(leader to "25K 出金", child to "50K 考试", backup to "备用").mapIndexed { i, (key, label) ->
            CopyChoice(key, label, false, true, alias = label, balanceMicros = (i + 1) * 26_035_060_000L, login = key.broker)
        },
        routes = mapOf(route to CopyRouteState(CopyRouteMode.READY)),
        trialSetups = mapOf(g.id to setup),
        books = mapOf(leader to held(200), child to held(300), backup to CopyBook(complete = true)),
        limits = mapOf(g.id to CopyLimit(10, 20, 0, 0, 8, setOf(child), microMax = 100)),
        events = listOf(
            CopyEvent(System.currentTimeMillis(), "跟随账户已成交", CopyEventKind.FILL, g.id, child, "NQH7",
                CopyReceipt("1", "2", "3", 300, 300, 82, 2, 4, 30, 46, 0.0, CopyOperation.OPEN, quantity = 300, fillPrice = "21846.25")),
            CopyEvent(1L, "仅本组异常", CopyEventKind.SKIP, g.id, child, "MNQH7"),
            CopyEvent(2L, "其他组事件", CopyEventKind.SKIP, "second"),
        ))
    private var current by mutableStateOf(view)
    private val calls = mutableListOf<String>()

    private fun ComposeUiTest.render() {
        val picker = CopyAccountSelection(leader.broker, leader.account, true) { _, _ -> fail("unexpected switch") }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP,
                LocalCopyAccountSelection provides picker) {
                TradingTheme {
                    CopyManager(current, {}, { fail("save") }, { calls += it }, { fail("check") },
                        setFollowerPaused = { _, key, paused -> calls += "${key.account}-$paused" }) { _, _ -> fail("order") }
                }
            }
        }
    }

    @Test fun groupTableSeparatesThePairAndNeverAssumesUnknownPositionsAreFlat() =
        runDesktopComposeUiTest(width = 1390, height = 850) {
            render()
            onNodeWithTag("copy-workspace").assertIsDisplayed()
            onNodeWithTag("copy-target-desk-0").assertTextEquals("多 3")
            onNodeWithTag("copy-position-desk-0").assertTextEquals("多 3")
            onNodeWithTag("copy-coverage-desk-0").assertTextEquals("3 / 3")
            onNodeWithTag("copy-target-desk-1").assertTextEquals("—")
            onNodeWithTag("copy-compare-MNQH7").performClick()
            onNodeWithTag("copy-position-desk-0").assertTextEquals("空仓")
            onNodeWithTag("copy-compare-NQH7").performClick()
            runOnIdle { current = view.copy(books = view.books + (child to CopyBook())) }
            onNodeWithTag("copy-position-desk-0").assertTextEquals("未确认")
            onNodeWithTag("copy-target-desk-0").assertTextEquals("—")
            assertTrue(calls.isEmpty())
        }

    @Test fun groupActivityAndFiltersNeverMixOtherGroupsOrIssueOrders() =
        runDesktopComposeUiTest(width = 1240, height = 780) {
            render()
            onNodeWithText("21846.25", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("copy-log-filter").performClick()
            onNodeWithTag("copy-log-filter-1").performClick()
            onNodeWithTag("copy-event-1").assertDoesNotExist()
            onNodeWithTag("copy-event-0").performClick()
            onNodeWithText("仅本组异常").assertIsDisplayed()
            onNodeWithText("关闭").performClick()
            onNodeWithTag("copy-section-1").performClick()
            onNodeWithTag("copy-orders-desk").assertIsDisplayed()
            onNodeWithTag("copy-section-2").performClick()
            onNodeWithTag("copy-expand-history").performClick()
            onNodeWithTag("copy-account-list").assertDoesNotExist()
            onNodeWithTag("copy-expand-history").performClick()
            onNodeWithTag("copy-groups-search").performTextInput("MNQH7")
            onNodeWithTag("copy-select-second").assertDoesNotExist()
            onNodeWithTag("copy-select-desk").assertIsDisplayed()
            onNodeWithTag("copy-new").performClick()
            onNodeWithTag("copy-editor").assertIsDisplayed()
            onNodeWithTag("copy-back").performClick()
            onNodeWithTag("copy-select-desk").assertIsDisplayed()
            assertTrue(calls.isEmpty())
        }

    @Test fun lastFollowerAndGroupPauseStillRequireReview() =
        runDesktopComposeUiTest(width = 1280, height = 800) {
            render()
            onNodeWithTag("copy-follower-toggle-desk-0").performClick()
            onNodeWithTag("copy-cancel-pause").performClick()
            onNodeWithTag("copy-toggle-desk").performClick()
            assertTrue(calls.isEmpty())
            onNodeWithTag("copy-confirm-pause").performClick()
            assertEquals(listOf(g.id), calls)
        }
    @Test fun runningSettingsAreReadOnlyAndDetailsFilterToTheSelectedFollower() =
        runDesktopComposeUiTest(width = 1368, height = 860) {
            render()
            onNodeWithTag("copy-theme").assertDoesNotExist()
            onNodeWithTag("copy-settings-desk").performClick()
            onNodeWithTag("copy-view-settings").assertIsDisplayed()
            onNodeWithTag("copy-save").assertDoesNotExist()
            onNodeWithTag("copy-config-close").performClick()
            onNodeWithTag("copy-more-desk-0").performClick()
            onNodeWithTag("copy-more-desk-0-remove").assertIsDisplayed()
            onNodeWithTag("copy-more-desk-0-details").performClick()
            onNodeWithTag("copy-account-details").assertIsDisplayed()
            onNodeWithTag("copy-switch-desk-0").assertIsEnabled()
            runOnIdle {
                current = view.copy(accounts = view.accounts.map { if (it.account == child) it.copy(ready = false) else it })
            }
            onNodeWithTag("copy-switch-desk-0").assertIsNotEnabled()
            onNodeWithTag("copy-account-events").performClick()
            onNodeWithTag("copy-log-filter").assertTextContains("50K 考试")
            onNodeWithTag("copy-expand-history").performClick()
            onNodeWithTag("copy-account-filter").performClick()
            onNodeWithTag("copy-account-filter-0").assertIsSelected()
            onNodeWithTag("copy-account-filter-2").assertIsNotSelected().performClick()
            onNodeWithTag("copy-expand-leader-desk").assertIsDisplayed()
            onNodeWithTag("copy-expand-desk-0").assertDoesNotExist()
            onNodeWithTag("copy-expand-desk-1").assertIsDisplayed()
            assertTrue(calls.isEmpty())
        }

    @Test fun exactMiniConversionKeepsResidualMicroExposureAndDoesNotRequestATrial() =
        runDesktopComposeUiTest(width = 1260, height = 806) {
            render()
            onNodeWithTag("copy-open-limits").performClick()
            val tag = "copy-metric-limit"
            onNodeWithTag(tag).assertTextContains("整组额度 · Mini").assertTextContains("2").assertTextContains(" / 10 张")
            runOnIdle {
                val cap = view.limits.getValue(g.id).copy(held = 20, working = 2, pending = 1, microRoom = 77)
                current = view.copy(limits = mapOf(g.id to cap))
            }
            onNodeWithTag(tag).assertTextContains("整组额度 · Micro").assertTextContains("23").assertTextContains(" / 100 张")
            runOnIdle { current = view.copy(limits = emptyMap(), events = emptyList()) }
            onNodeWithTag(tag).assertTextContains("—")
            onNodeWithText("关闭").performClick()
            onNodeWithTag("copy-metric-latency").assertTextContains("—").performClick()
            onNodeWithTag("copy-execution-list").assertIsDisplayed()
            assertTrue(calls.isEmpty())
        }

    @Test fun narrowWorkspacePreservesActionsAndOpensAGroupListWithoutDispatching() =
        runDesktopComposeUiTest(width = 910, height = 590) {
            render()
            onNodeWithTag("copy-toggle-desk").assertIsDisplayed()
            onNodeWithTag("copy-follower-toggle-desk-0").assertIsDisplayed()
            onNodeWithTag("copy-open-groups").performClick()
            onNodeWithTag("copy-select-second").performClick()
            onNodeWithTag("copy-group-second").assertIsDisplayed()
            runOnIdle { current = CopyView() }
            onNodeWithTag("copy-first-group").performClick()
            onNodeWithTag("copy-editor").assertIsDisplayed()
            onNodeWithTag("copy-save").assertIsNotEnabled()
            assertTrue(calls.isEmpty())
        }
}
