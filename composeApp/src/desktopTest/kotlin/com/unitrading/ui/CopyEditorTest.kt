package com.unitrading.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

private val leader = CopyAccount("tdv", "101")
private val child = CopyAccount("rithmic", "202")
private val demo = CopyView(accounts = listOf(
    CopyChoice(leader, "TDV · Alpha (101)", false, true,
        alias = "Alpha", login = "TDV", balanceMicros = 100_000_500_000),
    CopyChoice(child, "Rithmic · Beta (202)", false, true,
        alias = "Beta", login = "Rithmic", balanceMicros = 5_212_000_000),
))
private val draft = CopyDraft(name = "A", master = leader, legs = listOf(CopyLegDraft(account = child)))

class CopyEditorTest {
    private val t = CopyWords(false)

    @Test fun sameProductIsAutomaticAndOldGroupsRequireReview() {
        val group = draft.group(demo, t)
        assertEquals(COPY_AUTO, group.symbol)
        assertEquals(COPY_AUTO, group.followers.single().symbol)
        assertTrue(demo.review(CopyAction.START, group).canStart())
        val old = group.copy(symbol = "NQH7", followers = listOf(group.followers.single().copy(symbol = "MNQH7")))
        val loaded = demo.copy(groups = listOf(old), bound = mapOf(child to setOf("MNQH7")))
        assertFalse(loaded.review(CopyAction.START, old).canStart())
        assertFalse(loaded.review(CopyAction.FOLLOWERS, old).current(loaded))
        assertFalse(loaded.review(CopyAction.ALL, old).current(loaded))
        assertTrue(loaded.review(CopyAction.REMOVE, old).current(loaded))
        assertFailsWith<IllegalArgumentException> { CopyDraft(old).group(loaded, t) }
        assertEquals(group, CopyDraft(old).copy(confirmed = true).group(loaded, t))
        for (retired in listOf(CopySize.CONTRACT, CopySize.RISK, CopySize.FIXED)) {
            val leg = CopyFollower(child, size = retired, value = 2.0)
            val edit = CopyDraft(group.copy(followers = listOf(leg))).copy(confirmed = true)
            assertTrue(edit.legs.single().value.isEmpty())
            assertFailsWith<IllegalArgumentException> { edit.group(demo, t) }
        }
    }

    @Test fun followerRiskConflictBlocksStartAndMasterBracketsAreAllowed() {
        val allowed = demo.copy(accounts = listOf(demo.accounts.first().copy(conflict = true), demo.accounts.last()))
        val group = draft.group(allowed, t)
        assertTrue(allowed.review(CopyAction.START, group).canStart())
        val blocked = demo.copy(accounts = listOf(demo.accounts.first(), demo.accounts.last().copy(conflict = true)))
        assertFailsWith<IllegalArgumentException> { draft.group(blocked, t) }
        assertFalse(blocked.review(CopyAction.START, group).canStart())
        for (frozen in listOf(leader, child)) {
            val view = demo.copy(accounts = demo.accounts.map { it.copy(blocked = it.account == frozen) })
            assertFailsWith<IllegalArgumentException> { draft.group(view, t) }
            assertFalse(view.review(CopyAction.START, group).canStart())
        }
    }

    @Test fun resumeReviewStaysOpenForPositionUpdatesButRejectsIdentityChanges() {
        val g = draft.group(demo, t)
        val view = demo.copy(groups = listOf(g), startedGroups = setOf(g.id))
        val master = view.accounts.first()
        val review = view.review(CopyAction.START, g)
        fun current(choice: CopyChoice) = review.current(view.copy(accounts = listOf(choice, view.accounts.last())))
        assertTrue(current(master.copy(exposure = CopyExposure.POSITION)))
        assertFalse(current(master.copy(alias = "Changed")))
        assertFalse(current(master.copy(account = CopyAccount("tdv", "404"))))
    }

    @Test fun dynamicFlattenReviewRejectsChangedBindingsButAllowsRefreshingBalances() {
        val g = draft.group(demo, t)
        val view = demo.copy(groups = listOf(g), bound = mapOf(child to setOf("NQH7")))
        val review = view.review(CopyAction.FOLLOWERS, g)
        assertTrue(review.current(view.copy(accounts = demo.accounts.map { it.copy(balanceMicros = 0) })))
        assertFalse(review.current(view.copy(bound = mapOf(child to setOf("NQH7", "NQM7")))))
        assertFalse(review.current(view.copy(accounts = demo.accounts.map { it.copy(alias = "different") })))
        assertEquals("—", copyBalance(null))
        assertEquals("$0.00", copyBalance(0))
        assertEquals("$-1,200.01", copyBalance(-1_200_019_000))
    }

    @Test fun flattenCountsOnlyInScopeAndDoesNotGuessMissingOrders() {
        val group = draft.group(demo, t)
        val row = CopyExposureRow("NQH7", 100, 0, 1, true, true, false)
        val book = CopyBook(listOf(row, row.copy(symbol = "ES", inScope = false)), true)
        val view = demo.copy(groups = listOf(group), books = mapOf(child to book))
        assertEquals("范围 1 户 · 持仓 1 · 挂单 1", view.review(CopyAction.FOLLOWERS, group).flattenSummary(t))
        assertEquals("范围 2 户 · 持仓 — · 挂单 —", view.review(CopyAction.ALL, group).flattenSummary(t))
    }

    @Test fun roundTripCrossChannelChanges() {
        val leg = draft.legs.single().copy(size = CopySize.RATIO, value = "1.5", max = "3")
        assertFailsWith<IllegalArgumentException> { draft.copy(legs = listOf(leg.copy(value = "0.5"))).group(demo, t) }
        val g = draft.copy(legs = listOf(leg)).group(demo, t)
        assertEquals(g, CopyDraft(g).group(demo.copy(groups = listOf(g)), t))
        assertEquals(1.5, g.followers.single().value)
        assertEquals(CopyProtection.PRICE, g.followers.single().protection)
    }

    @Test fun oldStopsNeedExplicitReviewAndAreClearedOnSave() {
        val group = draft.group(demo, t)
        for (old in listOf(CopyProtection.DISTANCE, CopyProtection.INDEPENDENT)) {
            val saved = group.copy(followers = listOf(group.followers.single().copy(protection = old, stopTicks = 15, targetTicks = 25)))
            assertFalse(demo.review(CopyAction.START, saved).canStart())
            assertFailsWith<IllegalArgumentException> { CopyDraft(saved).group(demo, t) }
            assertEquals(group, CopyDraft(saved).copy(confirmed = true).group(demo, t))
        }
    }

    @Test fun editingKeepsPauseByAccountAndStartSkipsPausedFollowers() {
        val offline = CopyAccount("rithmic", "303")
        val group = draft.group(demo, t).copy(followers = listOf(CopyFollower(offline, paused = true), CopyFollower(child)))
        val view = demo.copy(groups = listOf(group), bound = mapOf(offline to setOf("NQH27")))
        val edit = CopyDraft(group)
        val swapped = edit.copy(legs = listOf(
            edit.legs.first().copy(account = child), edit.legs.last().copy(account = offline)
        )).group(view, t)
        assertEquals(group.followers.reversed(), swapped.followers)
        assertTrue(view.review(CopyAction.START, group).canStart())
        for (action in listOf(CopyAction.FOLLOWERS, CopyAction.ALL)) {
            assertNull(view.review(action, group).bound[offline])
            assertEquals(setOf("NQH27"), view.review(action, group, includePaused = true).bound[offline])
        }
        val paused = group.copy(followers = group.followers.map { it.copy(paused = true) })
        assertFalse(view.review(CopyAction.START, paused).canStart())
        assertFalse(view.review(CopyAction.START, group).current(view.copy(groups = listOf(paused))))
    }

    @Test fun invalidNumbersStayInvalid() {
        val leg = draft.legs.single()
        listOf(
            leg.copy(size = CopySize.RATIO, value = "."),
            leg.copy(size = CopySize.FIXED, value = "1.5"),
            leg.copy(size = CopySize.FIXED, value = "12"),
            leg.copy(size = CopySize.RISK, value = "0"),
            leg.copy(max = ""),
        ).forEach { invalid ->
            assertFailsWith<IllegalArgumentException> { draft.copy(legs = listOf(invalid)).group(demo, t) }
        }
    }

    @Test fun faultWarningsOnlyIncludeCurrentAccountsAndUnexpectedPauses() {
        val orphan = CopyAccount("other", "303")
        val view = demo.copy(groups = listOf(draft.group(demo, t)), status = mapOf(
            orphan to "暂停 · 旧组", leader to "已暂停 · 请核对挂单", child to "暂停 · 连接中断"))
        assertEquals(setOf(child), view.copyFaults())
        assertTrue(view.copy(groups = emptyList()).copyFaults().isEmpty())
        assertEquals(setOf(leader), view.copy(status = mapOf(leader to "未确认 · 超时")).copyFaults())
        assertEquals(setOf(child), view.copy(status = mapOf(child to "NQH7 · 仅管理持仓 · 额度不足")).copyFaults())
    }

    @Test fun rejectUnavailableLiveFollowersAndDuplicateBindings() {
        val followers = demo.accounts.last()
        listOf(followers.copy(live = true), followers.copy(ready = false)).forEach {
            assertFailsWith<IllegalArgumentException> { draft.group(demo.copy(accounts = listOf(demo.accounts.first(), it)), t) }
        }
        assertFailsWith<IllegalArgumentException> { draft.copy(legs = draft.legs + draft.legs).group(demo, t) }
        assertFailsWith<IllegalArgumentException> { draft.group(demo.copy(active = setOf(draft.id)), t) }
        assertFailsWith<IllegalArgumentException> { draft.group(demo.copy(groups = listOf(draft.group(demo, t).copy(id = "B"))), t) }
    }
}

class CopyEditorUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun singleContractRecoveryNeedsReviewAndLeavesPeerAlone() {
        val group = draft.group(demo, CopyWords(false))
        val route = CopyRouteKey(child, "NQH27")
        val peer = CopyRouteKey(child, "MNQH27")
        val position = CopyExposureRow("NQH7", 100, 0, 1, true, true, false)
        var held by mutableStateOf(true)
        var recovered: CopyRouteKey? = null
        compose.setContent {
            val view = demo.copy(groups = listOf(group), active = setOf(group.id),
                routes = mapOf(route to CopyRouteState(CopyRouteMode.STOPPED, "SL"),
                    peer to CopyRouteState(CopyRouteMode.READY)),
                books = mapOf(child to CopyBook(listOfNotNull(position.copy(symbol = "NQH27").takeIf { held }), true),
                    leader to CopyBook(listOf(position.copy(symbol = "MNQH7"), position), true)))
            TradingTheme { CopyRouteRows(view, group, child) { recovered = it } }
        }
        compose.onNodeWithTag("copy-resume-202-MNQH27").assertDoesNotExist()
        compose.onNodeWithTag("copy-resume-202-NQH27").performClick()
        compose.onNodeWithTag("copy-route-resume-confirm").assertIsNotEnabled()
        compose.runOnIdle { held = false }
        compose.onNodeWithTag("copy-route-resume-confirm").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(route, recovered) }
    }

    private var saved: CopyGroup? = null

    private fun render(initial: CopyDraft, view: CopyView = demo) {
        compose.setContent {
            var editing by remember { mutableStateOf(initial) }
            CompositionLocalProvider(LocalDensity provides Density(.7f)) {
                TradingTheme {
                    Column(Modifier.requiredSize(360.dp, 696.dp)) {
                        CopyEditor(editing, view, { editing = it }, {}, { saved = it })
                    }
                }
            }
        }
    }

    private fun choose(tag: String, query: String, match: String) {
        openMenu(tag)
        compose.onNodeWithTag("$tag-search").performTextInput(query)
        compose.onNodeWithText(match).performClick()
    }

    private fun openMenu(tag: String) {
        val field = compose.onNodeWithTag(tag).performScrollTo()
        val width = field.fetchSemanticsNode().size.width
        field.performClick()
        assertEquals(width, compose.onNodeWithTag("$tag-menu").fetchSemanticsNode().size.width)
    }

    @Test fun stopRequirementStartsOffAndSurvivesSaveAndEdit() {
        render(draft)
        compose.onNodeWithTag("copy-require-stop").assertIsOff().performClick().assertIsOn()
        compose.onNodeWithTag("copy-save").performClick()
        compose.runOnIdle {
            val group = assertNotNull(saved)
            assertTrue(group.requireStop)
            assertTrue(CopyDraft(group).requireStop)
            assertFalse(CopyDraft(group).copy(requireStop = false).group(demo, CopyWords(false)).requireStop)
        }
    }

    @Test fun automaticByDefaultAndSearchByAliasOrId() {
        render(CopyDraft(name = "Cross"))
        compose.onNodeWithTag("copy-save").assertIsNotEnabled()
        compose.onNodeWithTag("copy-master-symbol").assertDoesNotExist()
        choose("copy-master-account", "Alp", "Alpha")
        choose("copy-follower-0-account", "202", "Beta")
        compose.onNodeWithText("$100,000.50").assertExists()
        compose.onNodeWithText("$5,212.00").assertExists()
        compose.onNodeWithTag("copy-follower-0-max").assertDoesNotExist()
        compose.onNodeWithTag("copy-save").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(COPY_AUTO, saved?.symbol)
            assertEquals(COPY_AUTO, saved?.followers?.single()?.symbol)
            assertEquals(COPY_QTY_CEILING, saved?.followers?.single()?.maxContracts)
        }
    }

    @Test fun fixedMatchingAndOnlyTwoSizingOptions() {
        render(draft)
        for (tag in listOf("copy-fixed", "copy-auto", "copy-master-symbol", "copy-follower-0-symbol")) {
            compose.onNodeWithTag(tag).assertDoesNotExist()
        }
        compose.onNodeWithTag("copy-price-protection").assertTextEquals("跟随价格")
        compose.onNodeWithText("仅跟随成交，入场挂单不会同步。").assertExists()
        val tag = "copy-follower-0-size"
        openMenu(tag)
        compose.onNodeWithTag("$tag-SAME").assertIsSelected()
        compose.onNodeWithTag("$tag-FIXED").assertDoesNotExist()
        compose.onNodeWithTag("$tag-RISK").assertDoesNotExist()
        compose.onNodeWithTag("$tag-CONTRACT").assertDoesNotExist()
        compose.onNodeWithTag("$tag-RATIO").performClick()
        compose.onNodeWithTag("copy-save").assertIsNotEnabled()
        compose.onNodeWithTag("copy-follower-0-value").performScrollTo().performTextInput("1.5")
        compose.onNodeWithTag("copy-save").performClick()
        compose.runOnIdle {
            assertEquals(CopySize.RATIO, saved?.followers?.single()?.size)
            assertEquals(1.5, saved?.followers?.single()?.value)
        }
    }

    @Test fun oldFixedGroupCannotRunUntilAcknowledgedAndResized() {
        val group = CopyGroup(name = "Old", master = leader,
            followers = listOf(CopyFollower(child, size = CopySize.FIXED, value = 2.0)))
        val view = demo.copy(groups = listOf(group))
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.7f)) {
                TradingTheme {
                    Column(Modifier.requiredSize(360.dp, 696.dp)) {
                        CopyManager(view, {}, { saved = it }, {}, {}) { _, _ -> fail("Unexpected action") }
                    }
                }
            }
        }
        compose.onNodeWithTag("copy-toggle-${group.id}").assertDoesNotExist()
        compose.onNodeWithTag("copy-flatten-${group.id}").assertDoesNotExist()
        compose.onNodeWithTag("copy-review-${group.id}").assertIsDisplayed().performClick()
        compose.onNodeWithTag("copy-save").assertIsNotEnabled()
        compose.onNodeWithTag("copy-accept-rules").performClick()
        compose.onNodeWithTag("copy-save").assertIsNotEnabled()
        compose.onNodeWithTag("copy-editor").performScrollToNode(hasTestTag("copy-follower-0-size"))
        openMenu("copy-follower-0-size")
        compose.onNodeWithTag("copy-follower-0-size-SAME").performClick()
        compose.onNodeWithTag("copy-save").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(group.copy(followers = listOf(CopyFollower(child))), saved)
        }
    }

    @Test fun realDockAndEditorInheritWorkspaceBackground() {
        val store = MemorySnapshotStore()
        val controller = CopyController(TradingRuntime(store, includeDemoBrokers = true), store)
        var settings by mutableStateOf(ThemeSettings(ThemePreset.LIGHT))
        try {
            compose.setContent {
                CompositionLocalProvider(LocalDensity provides Density(.7f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingTheme(settings) {
                        Column(Modifier.requiredSize(360.dp, 696.dp)) { DesktopCopyPanel(controller) {} }
                    }
                }
            }
            fun assertSurface() {
                val pixels = compose.onNodeWithTag("copy-manager").captureToImage().toPixelMap()
                assertEquals(themePalette(settings).Surface.toArgb(), pixels[2, pixels.height / 2].toArgb())
            }
            assertSurface()
            compose.onNodeWithTag("copy-new").performClick()
            assertSurface()
            compose.runOnIdle { settings = ThemeSettings(ThemePreset.DARK) }
            assertSurface()
            compose.runOnIdle { settings = ThemeSettings(ThemePreset.LIGHT, mapOf("SURFACE" to "#FAF5EE")) }
            assertSurface()
        } finally { controller.close() }
    }

    @Test fun dockShowsBalancesBoundContractsAndActivity() {
        val group = draft.group(demo, CopyWords(false))
        val view = demo.copy(groups = listOf(group), active = setOf(group.id), logs = listOf("12-27 18:00:01  example"),
            bound = mapOf(leader to setOf("NQH7"), child to setOf("NQH27")))
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.7f)) {
                TradingTheme {
                    Column(Modifier.requiredSize(360.dp, 696.dp)) {
                        CopyManager(view, {}, {}, {}, {}) { _, _ -> }
                    }
                }
            }
        }
        compose.onNodeWithText("Alpha").assertIsDisplayed()
        compose.onNodeWithText("Rithmic · 202").assertIsDisplayed()
        compose.onNodeWithText("$5,212.00", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("copy-expand-${group.id}-0").performClick()
        compose.onNodeWithText("$5,212.00", substring = true).assertIsDisplayed()
        compose.onNodeWithText("NQH27", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("copy-log-toggle").performClick()
        compose.onNodeWithText("example").assertIsDisplayed()
        compose.onNodeWithTag("copy-back").performClick()
        compose.onNodeWithTag("copy-groups").assertIsDisplayed()
    }

    private fun renderPauseControls(
        view: () -> CopyView,
        pause: (String) -> Unit = { fail("Unexpected group pause") },
        setFollowerPaused: (String, CopyAccount, Boolean) -> Unit = { _, _, _ -> fail("Unexpected follower pause") },
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.65f)) {
                TradingTheme {
                    Column(Modifier.requiredSize(408.dp, 750.dp)) {
                        CopyManager(view(), {}, {}, pause, {}, setFollowerPaused) { _, _ -> fail("Unexpected group action") }
                    }
                }
            }
        }
    }

    @Test fun resumeReviewRechecksPositionsWithoutAutomaticallyStarting() {
        val other = CopyAccount("tdv", "303")
        val group = draft.group(demo, CopyWords(false)).copy(followers = listOf(
            CopyFollower(child), CopyFollower(other, paused = true)))
        val flat = demo.copy(groups = listOf(group), startedGroups = setOf(group.id),
            trialContracts = mapOf(leader.broker to listOf(tdv)),
            trialSetups = mapOf(group.id to CopyTrialSetup(tdv.symbol, mapOf(leader to 10, child to 10, other to 5))),
            accounts = demo.accounts + CopyChoice(other, "Gamma", false, true, exposure = CopyExposure.POSITION))
        fun exposed(account: CopyAccount, exposure: CopyExposure) = flat.copy(accounts = flat.accounts.map {
            if (it.account == account) it.copy(exposure = exposure) else it
        })
        var view by mutableStateOf(exposed(leader, CopyExposure.POSITION))
        var confirmed = 0
        compose.setContent {
            var review by remember { mutableStateOf<CopyReview?>(null) }
            CompositionLocalProvider(LocalDensity provides Density(.65f)) {
                TradingTheme {
                    Column(Modifier.requiredSize(408.dp, 750.dp)) {
                        CopyManager(view, {}, {}, {}, {}) { action, selected ->
                            review = view.review(action, selected)
                        }
                    }
                    review?.let { snapshot ->
                        CopyActionReview(snapshot, view, { review = null }) { setup ->
                            assertEquals(flat.trialSetups[group.id], setup)
                            confirmed++
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag("copy-toggle-${group.id}").assertIsDisplayed().assertTextEquals("恢复复制").performClick()
        val confirm = compose.onNodeWithTag("copy-confirm-START")
        confirm.assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { view = flat }
        confirm.assertIsEnabled()
        compose.runOnIdle { view = exposed(leader, CopyExposure.WORKING) }
        confirm.assertIsEnabled()
        compose.runOnIdle { view = exposed(leader, CopyExposure.POSITION) }
        confirm.assertIsNotEnabled()
        compose.runOnIdle { view = exposed(child, CopyExposure.POSITION) }
        confirm.assertIsNotEnabled()
        compose.runOnIdle { view = exposed(child, CopyExposure.WORKING) }
        confirm.assertIsNotEnabled()
        compose.runOnIdle { view = exposed(leader, CopyExposure.REVIEW) }
        confirm.assertIsNotEnabled()
        compose.runOnIdle { view = flat }
        confirm.assertIsEnabled()
        compose.runOnIdle { assertEquals(0, confirmed) }
        confirm.performClick()
        compose.runOnIdle { assertEquals(1, confirmed) }
    }

    @Test fun leaderSwitchRejectsBusyOfflineOrReassignedRowsAtNarrowWidth() {
        val group = draft.group(demo, CopyWords(false))
        var view by mutableStateOf(demo.copy(groups = listOf(group)))
        var latest = view
        var enabled by mutableStateOf(false)
        val switches = mutableListOf<CopyAccount>()
        compose.setContent {
            val picker = CopyAccountSelection("other", leader.account, enabled) { login, id -> switches += CopyAccount(login, id) }
            CompositionLocalProvider(LocalCopyAccountSelection provides picker, LocalDensity provides Density(.8f)) {
                TradingTheme {
                    Column(Modifier.requiredSize(360.dp, 680.dp)) {
                        CopyManager(view, {}, {}, {}, {}, latestView = { latest }) { _, _ -> fail("group action") }
                    }
                }
            }
        }
        val button = compose.onNodeWithTag("copy-switch-${group.id}")
        button.assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { enabled = true; view = view.copy(accounts = emptyList()) }
        button.assertIsNotEnabled()
        compose.runOnIdle { view = latest; latest = view.copy(groups = listOf(group.copy(master = child))) }
        button.assertIsEnabled().performClick()
        compose.runOnIdle { assertTrue(switches.isEmpty()); latest = view }
        button.performClick()
        compose.runOnIdle { assertEquals(listOf(leader), switches) }
    }

    @Test fun groupTabAloneDoesNotSwitchTheWindow() {
        val first = draft.group(demo, CopyWords(false))
        val next = CopyGroup(name = "Second", master = CopyAccount("rithmic", "303"),
            followers = listOf(CopyFollower(CopyAccount("tdv", "404"))))
        val view = demo.copy(groups = listOf(first, next), accounts = demo.accounts + listOf(
            CopyChoice(next.master, "Gamma", false, true),
            CopyChoice(next.followers.single().account, "Delta", false, true)))
        val switches = mutableListOf<CopyAccount>()
        compose.setContent {
            val picker = CopyAccountSelection(leader.broker, leader.account, true) { login, id -> switches += CopyAccount(login, id) }
            CompositionLocalProvider(LocalCopyAccountSelection provides picker, LocalDensity provides Density(.8f)) {
                TradingTheme {
                    Column(Modifier.requiredSize(408.dp, 800.dp)) {
                        CopyManager(view, {}, {}, {}, {}) { _, _ -> fail("unexpected group action") }
                    }
                }
            }
        }
        compose.onNodeWithTag("copy-current-${first.id}").assertIsDisplayed()
        compose.onNodeWithTag("copy-select-${next.id}").performClick()
        compose.onNodeWithTag("copy-current-${first.id}").assertDoesNotExist()
        compose.onNodeWithTag("copy-switch-${next.id}").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(next.master), switches) }
    }

    @Test fun continuousPickerConfirmsOnlyTheDisplayedMonthAndInvalidatesARebind() {
        val group = draft.group(demo, CopyWords(false))
        val alias = tdv.copy(symbol = "@NQ", isContinuous = true, tradeSymbol = tdv.symbol, quoteSymbol = "NQM7")
        val next = tdv.copy(symbol = "NQM7")
        val ratios = group.members().associateWith { 10 }
        fun catalog(row: com.unitrading.broker.Instrument) = mapOf(leader.broker to listOf(tdv, next, row))
        var view by mutableStateOf(demo.copy(groups = listOf(group), trialContracts = catalog(alias),
            trialSetups = mapOf(group.id to CopyTrialSetup(tdv.symbol, ratios))))
        val review = view.review(CopyAction.START, group)
        var confirmed: CopyTrialSetup? = null
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.65f)) {
                TradingTheme { CopyActionReview(review, view, {}) { confirmed = it } }
            }
        }
        openMenu("copy-trial-contract")
        compose.onNodeWithTag("copy-trial-contract-search").performTextInput("@nq")
        compose.onNodeWithTag("copy-trial-contract-@NQ").assertTextContains("NQH7", substring = true).performClick()
        compose.onNodeWithTag("copy-trial-contract-done").performClick()
        val confirm = compose.onNodeWithTag("copy-confirm-START")
        confirm.assertIsEnabled()
        compose.runOnIdle { view = view.copy(trialContracts = catalog(alias.copy(tradeSymbol = next.symbol))) }
        confirm.assertIsNotEnabled()
        openMenu("copy-trial-contract")
        compose.onNodeWithTag("copy-trial-contract-@NQ").assertTextContains("NQM7", substring = true).performClick()
        compose.onNodeWithTag("copy-trial-contract-done").performClick()
        confirm.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(CopyTrialSetup("NQM7", ratios, continuousSymbol = "@NQ"), confirmed) }
    }

    @Test fun multiSelectRemembersChoicesAcrossSearchAndDeduplicatesAnAliasAndItsExpiry() {
        val group = draft.group(demo, CopyWords(false))
        val ratios = group.members().associateWith { 10 }
        val alias = tdv.copy(symbol = "@NQ", isContinuous = true, tradeSymbol = tdv.symbol)
        val es = tdv.copy(symbol = "ESH7", name = "S&P")
        val setup = CopyTrialSetup(tdv.symbol, ratios, continuousSymbol = alias.symbol,
            additional = listOf(CopyTrialContract(es.symbol)))
        val view = demo.copy(groups = listOf(group), trialContracts = mapOf(leader.broker to listOf(tdv, alias, es)),
            trialSetups = mapOf(group.id to setup))
        val review = view.review(CopyAction.START, group)
        var confirmed: CopyTrialSetup? = null
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.65f)) {
                TradingTheme { CopyActionReview(review, view, {}) { confirmed = it } }
            }
        }
        val confirm = compose.onNodeWithTag("copy-confirm-START")
        val field = "copy-trial-contract"
        openMenu(field)
        compose.onNodeWithTag("$field-@NQ").assertIsOn()
        compose.onNodeWithTag("$field-ESH7").assertIsOn().performClick().assertIsOff()
        compose.onNodeWithTag("$field-clear").performClick()
        compose.onNodeWithTag("$field-done").performClick()
        confirm.assertIsNotEnabled()
        openMenu(field)
        compose.onNodeWithTag("$field-NQH7").performClick().assertIsOn()
        compose.onNodeWithTag("$field-@NQ").performClick().assertIsOn()
        compose.onNodeWithTag("$field-NQH7").assertIsOff()
        compose.onNodeWithTag("$field-search").performTextReplacement("esh")
        compose.onNodeWithTag("$field-ESH7").performClick().assertIsOn()
        compose.onNodeWithTag("$field-done").performClick()
        compose.onNodeWithText("NQH7、MNQH7、ESH7、MESH7", substring = true).assertExists()
        confirm.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(setup, confirmed) }
    }

    @Test fun batchAdditionDoesNotReuseAnotherAccountsLimit() {
        val other = CopyAccount("tdv", "303")
        val group = draft.group(demo, CopyWords(false))
        val view = demo.copy(groups = listOf(group), accounts = demo.accounts + CopyChoice(other, "Gamma (303)", false, true, alias = "Gamma"),
            trialSetups = mapOf(group.id to CopyTrialSetup("NQH7", group.members().associateWith { 10 })),
            capacities = mapOf(leader to CopyCapacity(20, "TDV", 100), child to CopyCapacity(10, "Rithmic", 100)))
        render(CopyDraft(group), view)
        compose.onNodeWithTag("copy-cap-value", true).assertTextEquals("10")
        compose.onNodeWithTag("copy-batch").performScrollTo().performClick()
        compose.onNodeWithTag("copy-batch-search").performTextInput("Gam")
        compose.onNodeWithText("Gamma", substring = true, useUnmergedTree = true).performClick()
        compose.onNodeWithTag("copy-batch-apply").performClick()
        compose.onNodeWithTag("copy-cap-value", true).assertTextEquals("待试算")
    }

    @Test fun disconnectedLeaderHasOneNextStepEvenWithSavedContracts() {
        val group = draft.group(demo, CopyWords(false))
        val view = demo.copy(groups = listOf(group), accounts = listOf(demo.accounts.first().copy(ready = false), demo.accounts.last()),
            trialContracts = mapOf(leader.broker to listOf(tdv)),
            trialSetups = mapOf(group.id to CopyTrialSetup("NQH7", group.members().associateWith { 10 })))
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.7f)) {
                TradingTheme { CopyActionReview(view.review(CopyAction.START, group), view, {}) { fail("Must not start") } }
            }
        }
        compose.onNodeWithTag("copy-confirm-START").assertIsNotEnabled()
        compose.onNodeWithTag("copy-start-issue").assertExists()
        compose.onNodeWithTag("copy-trial-contract").assertDoesNotExist()
        compose.onNodeWithTag("copy-trial-ratio-tdv-101").assertDoesNotExist()
        compose.onNodeWithText("账户连接").assertDoesNotExist()
        compose.onNodeWithTag("copy-start-details").performClick()
        compose.onNodeWithText("账户连接").assertExists()
        compose.onNodeWithTag("copy-confirm-START").assertIsNotEnabled()
    }

    @Test fun startNeedsADatedLeaderContractAndExplicitRatiosForAllMembers() {
        val group = draft.group(demo, CopyWords(false))
        val duplicate = tdv.copy(symbol = "NQM7")
        val catalog = mapOf(
            leader.broker to listOf(tdv, tdv.copy(symbol = "@NQ", isContinuous = true), duplicate, duplicate,
                tdv.copy(symbol = "ESH7", name = "S&P")),
            child.broker to listOf(rith))
        var view by mutableStateOf(demo.copy(groups = listOf(group), trialContracts = catalog))
        val review = view.review(CopyAction.START, group)
        var result: CopyTrialSetup? = null
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.65f)) {
                TradingTheme { CopyActionReview(review, view, {}) { setup -> result = setup } }
            }
        }
        val confirm = compose.onNodeWithTag("copy-confirm-START")
        confirm.assertIsNotEnabled()
        openMenu("copy-trial-contract")
        compose.onNodeWithTag("copy-trial-contract-@NQ").assertDoesNotExist()
        compose.onNodeWithTag("copy-trial-contract-NQM7").assertDoesNotExist()
        compose.onNodeWithTag("copy-trial-contract-NQH27").assertDoesNotExist()
        compose.onNodeWithTag("copy-trial-contract-search").performTextInput("nq")
        compose.onNodeWithTag("copy-trial-contract-ESH7").assertDoesNotExist()
        compose.onNodeWithTag("copy-trial-contract-NQH7").performClick()
        compose.onNodeWithTag("copy-trial-contract-done").performClick()
        compose.onNodeWithText("NQH7 和 MNQH7", substring = true).assertExists()
        confirm.assertIsNotEnabled()
        val masterRatio = compose.onNodeWithTag("copy-trial-ratio-tdv-101")
        val followerRatio = compose.onNodeWithTag("copy-trial-ratio-rithmic-202")
        val apply = compose.onNodeWithTag("copy-trial-apply-all")
        masterRatio.performScrollTo().performTextReplacement("0")
        apply.assertIsNotEnabled()
        masterRatio.performTextReplacement("10")
        confirm.assertIsNotEnabled()
        apply.performScrollTo().performClick()
        confirm.assertIsEnabled()
        followerRatio.performScrollTo().performTextReplacement("101")
        confirm.assertIsNotEnabled()
        followerRatio.performTextReplacement("5")
        confirm.assertIsEnabled()
        compose.runOnIdle { view = view.copy(trialContracts = emptyMap()) }
        confirm.assertIsNotEnabled()
        compose.runOnIdle { view = view.copy(trialContracts = catalog) }
        confirm.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(CopyTrialSetup("NQH7", mapOf(leader to 10, child to 5)), result) }
    }

    @Test fun resumeDoesNotReuseAnOldDeliveryOrGuessANewMembersRatio() {
        val group = draft.group(demo, CopyWords(false))
        val setup = CopyTrialSetup(tdv.symbol, mapOf(leader to 10), contract = "NQH1997")
        val view = demo.copy(groups = listOf(group), startedGroups = setOf(group.id),
            trialSetups = mapOf(group.id to setup),
            trialContracts = mapOf(leader.broker to listOf(tdv, tdv.copy(symbol = "ZNH7", name = "Treasury"))))
        val review = view.review(CopyAction.START, group)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.65f)) {
                TradingTheme { CopyActionReview(review, view, {}) { _ -> fail("unexpected start") } }
            }
        }
        val confirm = compose.onNodeWithTag("copy-confirm-START")
        compose.onNodeWithText("选择连续合约或到期合约").assertExists()
        openMenu("copy-trial-contract")
        compose.onNodeWithTag("copy-trial-contract-ZNH7").performClick()
        compose.onNodeWithTag("copy-trial-contract-done").performClick()
        compose.onNodeWithText("主账户只能开仓 ZNH7，", substring = true).assertExists()
        confirm.assertIsNotEnabled()
        compose.onNodeWithTag("copy-trial-ratio-rithmic-202").performScrollTo().performTextReplacement("100")
        confirm.assertIsEnabled()
    }

    @Test fun groupPauseRequiresConfirmationAndOnlyTargetsTheSelectedGroup() {
        val first = draft.group(demo, CopyWords(false))
        val second = CopyGroup(name = "B", master = CopyAccount("tdv", "303"),
            followers = listOf(CopyFollower(CopyAccount("rithmic", "404"))))
        val paused = mutableListOf<String>()
        val view = demo.copy(groups = listOf(first, second), active = setOf(first.id, second.id),
            accounts = demo.accounts + listOf(CopyChoice(second.master, "Gamma", false, true),
                CopyChoice(second.followers.single().account, "Delta", false, true)))
        renderPauseControls({ view }, pause = { paused += it })
        val confirm = compose.onNodeWithTag("copy-confirm-pause")
        compose.onNodeWithTag("copy-toggle-${first.id}").performClick()
        confirm.assertIsDisplayed()
        compose.runOnIdle { assertTrue(paused.isEmpty()) }
        compose.onNodeWithTag("copy-cancel-pause").performClick()
        confirm.assertDoesNotExist()
        compose.runOnIdle { assertTrue(paused.isEmpty()) }

        compose.onNodeWithTag("copy-select-${second.id}").performClick()
        compose.onNodeWithTag("copy-toggle-${second.id}").assertIsDisplayed().performClick()
        confirm.assertIsDisplayed()
        compose.runOnIdle { assertTrue(paused.isEmpty()) }
        confirm.performClick()
        confirm.assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(second.id), paused) }
    }

    @Test fun stoppingGroupWhilePauseDialogIsOpenDiscardsThePendingAction() {
        val group = draft.group(demo, CopyWords(false))
        var view by mutableStateOf(demo.copy(groups = listOf(group), active = setOf(group.id)))
        renderPauseControls({ view })
        compose.onNodeWithTag("copy-toggle-${group.id}").performClick()
        compose.onNodeWithTag("copy-confirm-pause").assertIsDisplayed()
        compose.runOnIdle { view = view.copy(active = emptySet()) }
        compose.onNodeWithTag("copy-confirm-pause").assertDoesNotExist()
        compose.runOnIdle { view = view.copy(active = setOf(group.id)) }
        compose.onNodeWithTag("copy-confirm-pause").assertDoesNotExist()
    }

    @Test fun fillsAndLeaderProtectionPricesAreFixedWithoutModeSelectors() {
        render(draft)
        compose.onNodeWithTag("copy-fill-only").assertTextEquals("成交复制").assertIsDisplayed()
        compose.onNodeWithTag("copy-mode-ORDER").assertDoesNotExist()
        compose.onNodeWithTag("copy-mode-FILL").assertDoesNotExist()
        compose.onNodeWithTag("copy-price-protection").assertTextEquals("跟随价格").assertIsDisplayed()
        for (field in listOf("protection", "sl", "tp"))
            compose.onNodeWithTag("copy-follower-0-$field").assertDoesNotExist()
        compose.onNodeWithTag("copy-save").assertIsEnabled()
        assertNull(saved)
        compose.onNodeWithTag("copy-save").performClick()
        compose.runOnIdle {
            assertEquals(CopyFollower(child, maxContracts = COPY_QTY_CEILING, protection = CopyProtection.PRICE), saved?.followers?.single())
        }
    }

    @Test fun pauseOnlyOneFollowerAndConfirmBeforeLiveResume() {
        val other = CopyAccount("tdv", "303")
        val group = draft.group(demo, CopyWords(false)).copy(followers = listOf(CopyFollower(child), CopyFollower(other)))
        val calls = mutableListOf<Pair<CopyAccount, Boolean>>()
        var view by mutableStateOf(demo.copy(groups = listOf(group), active = setOf(group.id),
            accounts = demo.accounts + CopyChoice(other, "Gamma", false, true)))
        renderPauseControls({ view }) { id, key, pause ->
            assertEquals(group.id, id)
            calls += key to pause
            val current = view.groups.single()
            view = view.copy(groups = listOf(current.copy(followers = current.followers.map {
                if (it.account == key) it.copy(paused = pause) else it
            })))
        }
        compose.onNodeWithTag("copy-expand-${group.id}-0").performScrollTo().performClick()
        compose.onNodeWithTag("copy-expand-${group.id}-1").performScrollTo().performClick()
        val first = "copy-follower-toggle-${group.id}-0"
        val second = "copy-follower-toggle-${group.id}-1"
        compose.onNodeWithTag(first).performScrollTo().performClick()
        compose.onNodeWithTag("copy-confirm-pause").assertDoesNotExist()
        compose.onNodeWithTag(first).assertTextEquals("恢复")
        compose.onNodeWithTag(second).assertTextEquals("暂停")
        compose.onNodeWithTag(first).performClick()
        compose.onNodeWithTag("copy-cancel-resume").performClick()
        compose.runOnIdle { assertEquals(listOf(child to true), calls) }
        compose.onNodeWithTag(first).performClick()
        compose.onNodeWithTag("copy-confirm-resume").performClick()
        compose.onNodeWithTag(first).assertTextEquals("暂停")
        compose.runOnIdle {
            assertEquals(listOf(child to true, child to false), calls)
            assertEquals(group, view.groups.single())
        }
    }

    @Test fun lastRunningFollowerRequiresReviewEvenWhenAnotherIsEnabledButOffline() {
        val other = CopyAccount("tdv", "303")
        val group = draft.group(demo, CopyWords(false)).copy(followers = listOf(CopyFollower(child), CopyFollower(other)))
        var view by mutableStateOf(demo.copy(groups = listOf(group), active = setOf(group.id),
            runningFollowers = mapOf(group.id to setOf(child)),
            accounts = demo.accounts + CopyChoice(other, "Gamma", false, false)))
        renderPauseControls({ view })
        compose.onNodeWithTag("copy-expand-${group.id}-0").performScrollTo().performClick()
        compose.onNodeWithTag("copy-follower-toggle-${group.id}-0").performScrollTo().performClick()
        compose.onNodeWithTag("copy-confirm-pause").assertIsDisplayed()
        compose.runOnIdle { view = view.copy(message = "tick") }
        compose.onNodeWithTag("copy-confirm-pause").assertIsDisplayed()
        compose.runOnIdle { view = view.copy(runningFollowers = mapOf(group.id to setOf(child, other))) }
        compose.onNodeWithTag("copy-confirm-pause").assertDoesNotExist()
    }

    @Test fun pausingTheLastEnabledFollowerRequiresConfirmationButKeepsTheFollowerAction() {
        val other = CopyAccount("tdv", "303")
        val group = draft.group(demo, CopyWords(false)).copy(followers = listOf(
            CopyFollower(child, paused = true), CopyFollower(other)))
        val view = demo.copy(groups = listOf(group), active = setOf(group.id),
            accounts = demo.accounts + CopyChoice(other, "Gamma", false, true))
        val calls = mutableListOf<Triple<String, CopyAccount, Boolean>>()
        renderPauseControls({ view }) { id, key, pause -> calls += Triple(id, key, pause) }

        compose.onNodeWithTag("copy-expand-${group.id}-1").performScrollTo().performClick()
        val last = compose.onNodeWithTag("copy-follower-toggle-${group.id}-1")
        val confirm = compose.onNodeWithTag("copy-confirm-pause")
        last.performScrollTo().performClick()
        confirm.assertIsDisplayed()
        compose.runOnIdle { assertTrue(calls.isEmpty()) }
        compose.onNodeWithTag("copy-cancel-pause").performClick()
        confirm.assertDoesNotExist()
        compose.runOnIdle { assertTrue(calls.isEmpty()) }

        last.performClick()
        confirm.performClick()
        confirm.assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(Triple(group.id, other, true)), calls) }
    }

    @Test fun limitSummaryAndSingleAccountRecheckUseTheSelectedMember() {
        val g = draft.group(demo, CopyWords(false))
        val view = demo.copy(groups = listOf(g), capacities = mapOf(
            leader to CopyCapacity(20, "TDV · NQH7 BUY", 1),
            child to CopyCapacity(10, "RMS", 1, unit = "Mini")),
            trialSetups = mapOf(g.id to CopyTrialSetup(tdv.symbol, mapOf(leader to 10, child to 10))),
            limits = mapOf(g.id to CopyLimit(10, 30, 20, 10, 4, setOf(child),
                miniMax = 10, microMax = 100, miniRemaining = 4, microRemaining = 40)))
        var checked: CopyAccount? = null
        compose.setContent {
            TradingTheme {
                Column(Modifier.requiredSize(420.dp, 740.dp)) {
                    CopyManager(view, {}, {}, {}, {}, capacities = CopyCapacityActions(
                        { account, _ -> checked = account }, { _, _, _ -> fail("unexpected edit") })) { _, _ -> }
                }
            }
        }
        compose.onNodeWithTag("copy-limit-max-mini").assertDoesNotExist()
        compose.onNodeWithTag("copy-quota-${g.id}").performScrollTo().performClick()
        compose.onNodeWithTag("copy-limit-max-mini").assertTextEquals("10 Mini")
        compose.onNodeWithTag("copy-limit-max-micro").assertTextEquals("100 Micro")
        compose.onNodeWithTag("copy-limit-remaining-mini").assertTextEquals("4 Mini")
        compose.onNodeWithTag("copy-limit-remaining-micro").assertTextEquals("40 Micro")
        compose.onNodeWithTag("copy-limit-held").assertTextEquals("30")
        compose.onNodeWithTag("copy-shared-${g.id}").assertTextEquals("60 / 100")
        compose.onNodeWithTag("copy-limiting-${g.id}").assertTextContains("Beta", substring = true)
        assertNull(checked)
        compose.onNodeWithTag("copy-expand-${g.id}-0").performScrollTo().performClick()
        compose.onNodeWithTag("copy-limit-rithmic-202").performScrollTo().performClick()
        compose.onNodeWithTag("copy-limit-recheck").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(child, checked) }
    }

    @Test fun changingTheContractToReviewClearsManualLimitsAndRechecksOnlyTheSelectedExpiry() {
        val group = draft.group(demo, CopyWords(false))
        val setup = CopyTrialSetup(tdv.symbol, group.members().associateWith { 10 },
            additional = listOf(CopyTrialContract("ESH7", continuousSymbol = "@ES")))
        val values = setup.selections.associate { it.contract to CopyCapacity(2, "Test", 1, unit = "Mini") }
        val combined = assertNotNull(setup.sharedCapacity(leader, values))
        val view = demo.copy(groups = listOf(group), trialSetups = mapOf(group.id to setup),
            capacities = mapOf(leader to combined))
        var checked: Pair<CopyAccount, String>? = null
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.65f)) {
                TradingTheme {
                    CopyCapacityDialog(leader, group, view, CopyCapacityActions(
                        { account, contract -> checked = account to contract },
                        { _, _, _ -> fail("unexpected edit") })) {}
                }
            }
        }
        val confirm = compose.onNodeWithTag("copy-limit-confirm")
        compose.onNodeWithTag("copy-limit-input").performScrollTo().performTextReplacement("1")
        compose.onNodeWithTag("copy-limit-ack").performScrollTo().performClick()
        confirm.assertIsEnabled()
        openMenu("copy-limit-contract")
        compose.onNodeWithTag("copy-limit-contract-1").performClick()
        confirm.assertIsNotEnabled()
        compose.onNodeWithTag("copy-limit-recheck").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(leader to setup.additional.single().contract, checked) }
    }

    @Test fun abnormalRoutesExpandFirstAndClosingChoicesOnlyRequestReview() {
        val extra = CopyAccount("tdv", "303")
        val g = draft.group(demo, CopyWords(false)).copy(followers = listOf(CopyFollower(child), CopyFollower(extra)))
        val view = demo.copy(groups = listOf(g), active = setOf(g.id), runningFollowers = mapOf(g.id to setOf(child, extra)),
            accounts = demo.accounts + CopyChoice(extra, "Gamma", false, true),
            routes = mapOf(CopyRouteKey(child, "NQH27") to CopyRouteState(CopyRouteMode.READY),
                CopyRouteKey(extra, "MNQH7") to CopyRouteState(CopyRouteMode.READY),
                CopyRouteKey(extra, "NQH7") to CopyRouteState(CopyRouteMode.STOPPED, "核对归属")))
        val requested = mutableListOf<CopyAction>()
        compose.setContent {
            TradingTheme {
                Column(Modifier.requiredSize(408.dp, 540.dp)) {
                    CopyManager(view, {}, {}, {}, {}) { action, selected ->
                        assertEquals(g, selected)
                        requested += action
                    }
                }
            }
        }
        val footer = compose.onNodeWithTag("copy-flatten-${g.id}")
        val bottom = footer.fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("copy-route-303-NQH7").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("copy-route-303-MNQH7").assertExists()
        compose.onNodeWithTag("copy-route-202-NQH27").assertDoesNotExist()
        compose.onNodeWithTag("copy-expand-${g.id}-0").performScrollTo().performClick()
        compose.onNodeWithTag("copy-route-202-NQH27").performScrollTo().assertIsDisplayed()
        assertEquals(bottom, footer.fetchSemanticsNode().boundsInRoot)
        footer.performClick()
        compose.onNodeWithTag("copy-flatten-notice").assertTextContains("已暂停", substring = true)
        compose.onNodeWithText("暂停整组").assertExists()
        compose.onNodeWithText("继续复制").assertExists()
        compose.runOnIdle { assertTrue(requested.isEmpty()) }
        compose.onNodeWithTag("copy-flatten-followers-${g.id}").performClick()
        footer.performClick()
        compose.onNodeWithTag("copy-flatten-all-${g.id}").performClick()
        compose.runOnIdle { assertEquals(listOf(CopyAction.FOLLOWERS, CopyAction.ALL), requested) }
    }

    @Test fun firstFaultIsSelectedButUpdatesCannotRedirectAnOpenReview() {
        val first = draft.group(demo, CopyWords(false))
        val other = CopyAccount("tdv", "303")
        val last = CopyAccount("rithmic", "404")
        val second = CopyGroup(name = "B", master = other, followers = listOf(CopyFollower(last)))
        var view by mutableStateOf(demo.copy(groups = listOf(first, second), active = setOf(first.id, second.id),
            accounts = demo.accounts + listOf(CopyChoice(other, "Gamma", false, true), CopyChoice(last, "Delta", false, true)),
            status = mapOf(last to "未确认，请人工核对"), message = "B · 未确认，请人工核对"))
        renderPauseControls({ view })
        compose.onNodeWithTag("copy-toggle-${second.id}").assertIsDisplayed()
        compose.onNodeWithTag("copy-feedback").performClick()
        compose.runOnIdle { view = view.copy(message = "新消息", status = mapOf(child to "暂停 · 请核对")) }
        compose.onNodeWithText("B · 未确认，请人工核对").assertIsDisplayed()
        compose.onNodeWithTag("copy-feedback-close").performClick()
        compose.onNodeWithTag("copy-toggle-${second.id}").assertIsDisplayed()
        compose.onNodeWithTag("copy-select-${first.id}").performClick()
        compose.onNodeWithTag("copy-toggle-${first.id}").assertIsDisplayed()
    }

    @Test fun lockedAccountCanInspectItsGroupWithoutOpeningTheTradingPanel() {
        val g = draft.group(demo, CopyWords(false)).copy(followers = listOf(CopyFollower(child, size = CopySize.RATIO, value = 1.5, paused = true)))
        val view = demo.copy(groups = listOf(g), trialSetups = mapOf(g.id to CopyTrialSetup("NQH7", mapOf(child to 10))))
        compose.setContent { TradingTheme { DesktopRiskMembership(view, child.broker, child.account) } }
        compose.onNodeWithText("NQH7 / MNQH7").assertIsDisplayed()
        compose.onNodeWithText("跟随账户 · 1.5×").assertIsDisplayed()
        compose.onNodeWithText("已暂停").assertIsDisplayed()
        compose.onNodeWithTag("copy-risk-view").performClick()
        compose.onNodeWithText("Alpha").assertExists()
        compose.onNodeWithTag("copy-toggle-${g.id}").assertDoesNotExist()
        compose.onNodeWithTag("copy-risk-close").performClick()
        compose.onNodeWithText("Alpha").assertDoesNotExist()
    }

    @Test fun capacityRequiresAnExistingContractSetup() {
        val group = draft.group(demo, CopyWords(false))
        compose.setContent {
            TradingTheme {
                CopyCapacityDialog(leader, group, demo, CopyCapacityActions(
                    { _, _ -> fail("unexpected check") }, { _, _, _ -> fail("unexpected edit") })) {}
            }
        }
        compose.onNodeWithTag("copy-limit-recheck").assertDoesNotExist()
        compose.onNodeWithTag("copy-limit-input").assertDoesNotExist()
        compose.onNodeWithText("请先在启动复制时选择试算合约并填写换算比例。").assertExists()
    }
}
