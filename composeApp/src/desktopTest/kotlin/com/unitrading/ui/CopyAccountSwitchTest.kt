package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class CopyAccountSwitchTest {
    // Two different logins happen to have the same subaccount number.
    private val a = CopyAccount("TDV", "101")
    private val b = CopyAccount("Rithmic", "202")
    private val c = CopyAccount("Rithmic", "101")
    private val d = CopyAccount("TDV", "202")
    private val one = CopyGroup("one", "Index", a, followers = listOf(CopyFollower(b)))
    private val two = CopyGroup("two", "Energy", c, followers = listOf(CopyFollower(d)))
    private val both = CopyView(groups = listOf(one, two), active = setOf("one", "two"),
        accounts = listOf(a, b, c, d).map { CopyChoice(it, it.account, false, true, login = it.broker) })
    private var state by mutableStateOf(both)
    private var latest: CopyView? = null
    private var current by mutableStateOf(b)
    private var enabled by mutableStateOf(true)
    private val requests = mutableListOf<CopyAccount>()

    private fun ComposeUiTest.mount() {
        val progress = HelpProgress(MemorySnapshotStore())
        setContent {
            val picker = CopyAccountSelection(current.broker, current.account, enabled) { login, number ->
                current = CopyAccount(login, number)
                requests.add(current)
            }
            CompositionLocalProvider(LocalCopyAccountSelection provides picker, LocalManualProgress provides progress,
                LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                TradingTheme {
                    Box(Modifier.requiredSize(360.dp, 720.dp)) {
                        CopyManager(state, {}, { fail("save") }, { fail("pause") }, { fail("check") },
                            latestView = { latest ?: state }) { _, _ -> fail("trade action") }
                    }
                }
            }
        }
    }

    @Test fun currentLeaderOpensItsOwnRunningGroupWithoutAnyPrompt() =
        runDesktopComposeUiTest(width = 840, height = 780) {
            current = c
            mount()
            onNodeWithTag("copy-leader-chooser").assertDoesNotExist()
            onNodeWithTag("copy-current-two").assertIsDisplayed()
            onNodeWithTag("copy-select-one").performClick()
            onNodeWithTag("copy-switch-one").assertIsDisplayed()
            onNodeWithTag("copy-open-leaders").performClick()
            onNodeWithTag("copy-pick-two").assertIsDisplayed()
            onNodeWithTag("copy-view-only").performClick()
            onNodeWithTag("copy-switch-one").assertIsDisplayed()
            assertTrue(requests.isEmpty())
        }

    @Test fun chooseEitherRunningLeaderButNeverRedirectAStaleClick() =
        runDesktopComposeUiTest(width = 840, height = 780) {
            mount()
            onNodeWithTag("copy-pick-one").assertIsDisplayed()
            val other = onNodeWithTag("copy-pick-two")
            other.assertIsDisplayed()
            runOnIdle { latest = both.copy(active = setOf("one")) }
            other.performClick()
            runOnIdle { assertTrue(requests.isEmpty()); latest = null }
            other.performClick()
            onNodeWithTag("copy-leader-chooser").assertDoesNotExist()
            onNodeWithTag("copy-current-two").assertIsDisplayed()
            assertEquals(listOf(c), requests)
        }

    @Test fun onlyActiveGroupsAreOfferedAndViewingDoesNotRepromptOnUpdates() =
        runDesktopComposeUiTest(width = 840, height = 780) {
            state = both.copy(active = setOf("two"))
            current = a
            mount()
            onNodeWithTag("copy-pick-one").assertDoesNotExist()
            onNodeWithTag("copy-pick-two").assertIsDisplayed()
            onNodeWithTag("copy-view-only").performClick()
            runOnIdle { state = both }
            onNodeWithTag("copy-leader-chooser").assertDoesNotExist()
            assertTrue(requests.isEmpty())
        }

    @Test fun followerNeedsMatchingMembershipReadyConnectionAndIdlePicker() =
        runDesktopComposeUiTest(width = 840, height = 780) {
            current = a
            enabled = false
            mount()
            val use = onNodeWithTag("copy-switch-one-0")
            use.assertIsNotEnabled()
            runOnIdle {
                enabled = true
                state = both.copy(accounts = both.accounts.map { if (it.account == b) it.copy(ready = false) else it })
            }
            use.assertIsNotEnabled()
            runOnIdle {
                state = both
                latest = both.copy(groups = listOf(one.copy(followers = listOf(CopyFollower(d)))))
            }
            use.assertIsEnabled().performClick()
            runOnIdle { assertTrue(requests.isEmpty()); latest = null }
            use.performClick()
            onNodeWithTag("copy-current-one-0").assertIsDisplayed()
            onNodeWithTag("copy-switch-one").performClick()
            onNodeWithTag("copy-current-one").assertIsDisplayed()
            assertEquals(listOf(b, a), requests)
        }

    @Test fun comparisonSeparatesExpiriesAndNeverLabelsAnIncompleteBookFlat() {
        val nq = CopyExposureRow("NQH27", 200, 0, 0, true, true, false)
        val next = nq.copy(symbol = "NQM27", net = -100)
        val prices = CopyPositionPrices("23456.25", null, null)
        val view = both.copy(books = mapOf(a to CopyBook(), b to CopyBook(listOf(nq, next), true)),
            trialSetups = mapOf(one.id to CopyTrialSetup("NQH7", emptyMap())),
            positionPrices = mapOf(CopyRouteKey(b, nq.symbol) to prices))
        assertEquals(listOf("NQH7", "NQM27"), view.comparisonSymbols(one))
        assertEquals(200L, view.comparedPosition(b, "NQH7")?.net)
        assertEquals(prices, view.comparedPosition(b, "NQH7")?.prices)
        assertEquals(-100L, view.comparedPosition(b, "NQM7")?.net)
        assertEquals(0L, view.comparedPosition(b, "MNQH7")?.net)
        assertNull(view.comparedPosition(a, "NQH7"))
        assertNull(view.copy(books = mapOf(b to CopyBook(listOf(nq.copy(unresolved = true)), true)))
            .comparedPosition(b, "NQH7"))
    }

    @Test fun sideBySideResultsAndContractChoiceSurviveTheGuide() =
        runDesktopComposeUiTest(width = 840, height = 800) {
            current = a
            val row = CopyExposureRow("NQH7", 200, 0, 0, true, true, false)
            state = both.copy(books = mapOf(a to CopyBook(listOf(row), true),
                b to CopyBook(listOf(row.copy(symbol = "NQH27", net = 100)), true)),
                trialSetups = mapOf(one.id to CopyTrialSetup("NQH7", emptyMap(), additional = listOf(CopyTrialContract("ESH7")))))
            mount()
            val master = onNodeWithTag("copy-position-one", useUnmergedTree = true)
            val follower = onNodeWithTag("copy-position-one-0", useUnmergedTree = true)
            master.assertIsDisplayed().assertTextEquals("多 2 手")
            follower.assertIsDisplayed().assertTextEquals("多 1 手")
            onNodeWithTag("copy-compare-ESH7").performClick()
            master.assertTextEquals("空仓")
            follower.assertTextEquals("空仓")
            onNodeWithTag("copy-guide").performClick()
            waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("help-reader-16-01").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("help-close").performClick()
            master.assertTextEquals("空仓")
            onNodeWithTag("copy-leader-chooser").assertDoesNotExist()
            assertTrue(requests.isEmpty())
        }

    @Test fun allOpenDeliveriesStayVisibleAcrossSelectionAndClearIndependently() =
        runDesktopComposeUiTest(width = 840, height = 900) {
            current = a
            val held = CopyExposureRow("NQH7", 100, 0, 2, true, true, false)
            val es = held.copy(symbol = "ESH7", net = -200)
            val pending = held.copy(symbol = "MESH27", net = 0, entries = 1, protections = 0)
            state = both.copy(books = mapOf(a to CopyBook(listOf(held, es), true),
                b to CopyBook(listOf(held.copy(symbol = "NQH27"), es.copy(symbol = "ESH27"), pending), true),
                c to CopyBook(listOf(held.copy(symbol = "CLM7")), true), d to CopyBook(complete = true)),
                positionPrices = mapOf(CopyRouteKey(b, "ESH27") to CopyPositionPrices("6000.25", "6010.00", "5980.75")),
                trialSetups = mapOf(one.id to CopyTrialSetup("NQH7", emptyMap(), additional = listOf(CopyTrialContract("ESH7")))))
            mount()
            onNodeWithTag("copy-compare-ESH7").performClick()
            onNodeWithTag("copy-orders-one-NQH7").assertExists()
            onNodeWithTag("copy-orders-one-NQH27").assertDoesNotExist()
            onNodeWithTag("copy-order-one-TDV-101-NQH7").assertExists()
            onNodeWithTag("copy-order-one-Rithmic-202-NQH27").assertExists()
            onNodeWithTag("copy-order-one-TDV-101-ESH7").assertExists()
            onNodeWithTag("copy-order-one-Rithmic-202-ESH27").performScrollTo().assertIsDisplayed()
            onAllNodesWithText("6000.25", useUnmergedTree = true).assertCountEquals(2)
            onNodeWithText("6010.00", substring = true).assertExists()
            onNodeWithTag("copy-orders-one-MESH27").assertExists()
            onNodeWithTag("copy-orders-one-CLM7").assertDoesNotExist()
            runOnIdle { state = state.copy(books = mapOf(a to CopyBook(listOf(es), true), b to CopyBook(complete = true))) }
            onNodeWithTag("copy-orders-one-NQH7").assertDoesNotExist()
            onNodeWithTag("copy-orders-one-ESH7").assertExists()
            onNodeWithTag("copy-orders-one-MESH27").assertDoesNotExist()
            assertTrue(requests.isEmpty())
        }

    @Test fun optionalStopDoesNotMaskUnconfirmedProtectionOrRequiredCoverage() {
        val row = CopyExposureRow("NQH27", 100, 0, 0, false, true, false, noStop = true)
        val view = both.copy(books = mapOf(b to CopyBook(listOf(row), true)))
        assertFalse(view.needsAttention(b, emptySet()))
        assertTrue(view.needsAttention(b, setOf(b)))
        assertTrue(view.copy(groups = listOf(one.copy(requireStop = true))).needsAttention(b, emptySet()))
        for (uncertain in listOf(row.copy(unresolved = true), row.copy(noStop = false), row.copy(inScope = false))) {
            assertTrue(view.copy(books = mapOf(b to CopyBook(listOf(uncertain), true))).needsAttention(b, emptySet()))
        }
    }

    @Test fun guideOpensAtRelevantStepWithoutLeavingSettingsOrActivity() =
        runDesktopComposeUiTest(width = 840, height = 800) {
            current = a
            state = both.copy(active = emptySet())
            mount()
            fun openGuide(step: String) {
                onNodeWithTag("copy-guide").performClick()
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithTag("help-reader-$step").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("help-close").performClick()
            }
            onNodeWithTag("copy-edit-one").performClick()
            onNodeWithTag("copy-require-stop").performScrollTo().assertIsOff().performClick()
            openGuide("16-02")
            onNodeWithTag("copy-require-stop").assertIsOn()
            onNodeWithTag("copy-cancel").performClick()
            onNodeWithTag("copy-log-toggle").performClick()
            openGuide("16-14")
            onNodeWithTag("copy-back").assertExists()
            assertTrue(requests.isEmpty())
        }
}
