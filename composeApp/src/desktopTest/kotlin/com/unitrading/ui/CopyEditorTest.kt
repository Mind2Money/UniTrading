package com.unitrading.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
    CopyChoice(leader, "TDV · Alpha (101)", false, true, listOf("NQH7", "NQM7"),
        alias = "Alpha", login = "TDV", balanceMicros = 100_000_500_000),
    CopyChoice(child, "Rithmic · Beta (202)", false, true, listOf("NQH7", "MNQH7"),
        alias = "Beta", login = "Rithmic", risk = "冷静 10 分钟", balanceMicros = 5_212_000_000),
))
private val draft = CopyDraft(name = "A", master = leader, symbol = "NQH7",
    legs = listOf(CopyLegDraft(account = child, symbol = "NQH7")))

class CopyEditorTest {
    private val t = CopyWords(false)

    @Test fun automaticModeDoesNotRequireAWatchlistAndPreservesConversion() {
        val empty = demo.copy(accounts = demo.accounts.map { it.copy(symbols = emptyList()) })
        val auto = draft.matching(true)
        val group = auto.group(empty, t)
        assertEquals(COPY_AUTO, group.symbol)
        assertEquals(COPY_AUTO, group.followers.single().symbol)
        assertTrue(empty.review(CopyAction.START, group).canStart())
        val micro = auto.copy(legs = listOf(auto.legs.single().copy(symbol = COPY_MICRO))).group(empty, t)
        assertEquals(micro, CopyDraft(micro).group(empty, t))
        assertFailsWith<IllegalArgumentException> { auto.matching(false).group(demo, t) }
    }

    @Test fun followerRiskConflictBlocksStartAndMasterBracketsAreAllowed() {
        val allowed = demo.copy(accounts = listOf(demo.accounts.first().copy(conflict = true), demo.accounts.last()))
        val group = draft.group(allowed, t)
        assertTrue(allowed.review(CopyAction.START, group).canStart())
        val blocked = demo.copy(accounts = listOf(demo.accounts.first(), demo.accounts.last().copy(conflict = true)))
        assertFailsWith<IllegalArgumentException> { draft.group(blocked, t) }
        assertFalse(blocked.review(CopyAction.START, group).canStart())
    }

    @Test fun dynamicFlattenReviewRejectsChangedBindingsButAllowsRefreshingBalances() {
        val g = draft.matching(true).group(demo, t)
        val view = demo.copy(groups = listOf(g), bound = mapOf(child to setOf("NQH7")))
        val review = view.review(CopyAction.FOLLOWERS, g)
        assertTrue(review.current(view.copy(accounts = demo.accounts.map { it.copy(balanceMicros = 0, symbols = emptyList()) })))
        assertFalse(review.current(view.copy(bound = mapOf(child to setOf("NQH7", "NQM7")))))
        assertFalse(review.current(view.copy(accounts = demo.accounts.map { it.copy(alias = "different") })))
        assertEquals("—", copyBalance(null))
        assertEquals("$0.00", copyBalance(0))
        assertEquals("$-1,200.01", copyBalance(-1_200_019_000))
    }

    @Test fun roundTripCrossChannelChanges() {
        val leg = draft.legs.single().copy(size = CopySize.RATIO, value = ".5", max = "3",
            protection = CopyProtection.INDEPENDENT, stop = "15", target = "0")
        val g = draft.copy(mode = CopyMode.ORDER, legs = listOf(leg)).group(demo, t)
        assertEquals(g, CopyDraft(g).group(demo.copy(groups = listOf(g)), t))
        assertEquals(0.5, g.followers.single().value)
        assertEquals(15, g.followers.single().stopTicks)
    }

    @Test fun invalidNumbersStayInvalid() {
        val leg = draft.legs.single()
        listOf(
            leg.copy(size = CopySize.RATIO, value = "."),
            leg.copy(size = CopySize.FIXED, value = "1.5"),
            leg.copy(size = CopySize.FIXED, value = "12"),
            leg.copy(size = CopySize.RISK, value = "0"),
            leg.copy(max = ""),
            leg.copy(protection = CopyProtection.INDEPENDENT, stop = ""),
            leg.copy(protection = CopyProtection.INDEPENDENT, stop = "0"),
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
    }

    @Test fun rejectUnavailableLiveFollowersAndDuplicateBindings() {
        val followers = demo.accounts.last()
        listOf(followers.copy(live = true), followers.copy(ready = false), followers.copy(symbols = emptyList())).forEach {
            assertFailsWith<IllegalArgumentException> { draft.group(demo.copy(accounts = listOf(demo.accounts.first(), it)), t) }
        }
        assertFailsWith<IllegalArgumentException> { draft.copy(legs = draft.legs + draft.legs).group(demo, t) }
        assertFailsWith<IllegalArgumentException> { draft.group(demo.copy(active = setOf(draft.id)), t) }
        assertFailsWith<IllegalArgumentException> { draft.group(demo.copy(groups = listOf(draft.group(demo, t).copy(id = "B"))), t) }
    }
}

class CopyEditorUiTest {
    @get:Rule val compose = createComposeRule()

    private var saved: CopyGroup? = null

    private fun render(initial: CopyDraft) {
        compose.setContent {
            var editing by remember { mutableStateOf(initial) }
            CompositionLocalProvider(LocalDensity provides Density(.7f)) {
                TradingTheme {
                    DesktopPanelTheme {
                        Column(Modifier.requiredSize(360.dp, 696.dp)) {
                            CopyEditor(editing, demo, { editing = it }, {}, { saved = it })
                        }
                    }
                }
            }
        }
    }

    private fun choose(tag: String, query: String, match: String) {
        compose.onNodeWithTag(tag).performScrollTo().performClick()
        compose.onNodeWithTag("$tag-search").performTextInput(query)
        compose.onNodeWithText(match).performClick()
    }

    @Test fun automaticByDefaultAndSearchByAliasOrId() {
        render(CopyDraft(name = "Cross"))
        compose.onNodeWithTag("copy-save").assertIsNotEnabled()
        compose.onNodeWithTag("copy-master-symbol").assertDoesNotExist()
        choose("copy-master-account", "Alp", "Alpha")
        choose("copy-follower-0-account", "202", "Beta")
        compose.onNodeWithText("$100,000.50").assertExists()
        compose.onNodeWithText("$5,212.00").assertExists()
        compose.onNodeWithText("冷静 10 分钟", substring = true).assertExists()
        compose.onNodeWithTag("copy-save").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(COPY_AUTO, saved?.symbol)
            assertEquals(COPY_AUTO, saved?.followers?.single()?.symbol)
        }
    }

    @Test fun selectAccountsAndSearchLoadedContracts() {
        render(CopyDraft(name = "Cross"))
        compose.onNodeWithTag("copy-fixed").performClick()
        choose("copy-master-account", "101", "Alpha")
        choose("copy-master-symbol", "NQH", "NQH7")
        choose("copy-follower-0-account", "202", "Beta")
        choose("copy-follower-0-symbol", "MN", "MNQH7")
        compose.onNodeWithTag("copy-save").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(leader, saved?.master)
            assertEquals(child, saved?.followers?.single()?.account)
            assertEquals("MNQH7", saved?.followers?.single()?.symbol)
        }
    }

    @Test fun dockShowsBalancesBoundContractsAndActivity() {
        val group = draft.matching(true).group(demo, CopyWords(false))
        val view = demo.copy(groups = listOf(group), active = setOf(group.id), logs = listOf("12-27 18:00:01  example"),
            bound = mapOf(leader to setOf("NQH7"), child to setOf("NQH27")))
        var paused = ""
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.7f)) {
                TradingTheme {
                    DesktopPanelTheme {
                        Column(Modifier.requiredSize(360.dp, 696.dp)) {
                            CopyManager(view, {}, {}, { paused = it }, {}) { _, _ -> }
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("Alpha").assertIsDisplayed()
        compose.onNodeWithText("Rithmic · 202").assertIsDisplayed()
        compose.onNodeWithText("$5,212.00").assertIsDisplayed()
        compose.onNodeWithText("NQH27", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("copy-toggle-${group.id}").performClick()
        compose.runOnIdle { assertEquals(group.id, paused) }
        compose.onNodeWithTag("copy-log-toggle").performClick()
        compose.onNodeWithText("example").assertIsDisplayed()
        compose.onNodeWithTag("copy-back").performClick()
        compose.onNodeWithTag("copy-groups").assertIsDisplayed()
    }

    @Test fun explicitSaveAndIndependentProtection() {
        render(draft)
        compose.onNodeWithTag("copy-mode-ORDER").performClick()
        compose.onNodeWithTag("copy-follower-0-protection").performScrollTo().performClick()
        compose.onNodeWithTag("copy-follower-0-protection-INDEPENDENT").performClick()
        compose.onNodeWithTag("copy-save").assertIsNotEnabled()
        compose.onNodeWithTag("copy-follower-0-sl").performScrollTo().performTextInput("24")
        compose.onNodeWithTag("copy-save").assertIsEnabled()
        assertNull(saved)
        compose.onNodeWithTag("copy-save").performClick()
        compose.runOnIdle {
            assertEquals(CopyMode.ORDER, saved?.mode)
            assertEquals(24, saved?.followers?.single()?.stopTicks)
        }
    }
}
