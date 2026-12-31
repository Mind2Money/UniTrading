package com.unitrading.ui

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.chart.drawing.AccountDrawingTemplates
import kotlinx.coroutines.runBlocking
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class DesktopAccountPickerTest {
    private val store = MemorySnapshotStore()
    private val aliases = AccountAliasesController(store)
    private val firms = listOf("FundedNext", "Lucid Trading", "Apex", "Topstep", "Take Profit Trader", "Tradeify", "MyFundedFutures", "Bulenox")
    private fun brokers(n: Int = 8) = List(n) { i ->
        val f = RiskFixture(login = "tradovate-demo-$i", children = listOf(
            AccountInfo("100", "FNFT-8024817"), AccountInfo("200", "FNFT-6146391"), AccountInfo("300", "Read only", readOnly = true)))
        runBlocking {
            aliases.setLogin(f.descriptor.id, firms.getOrNull(i) ?: "Firm $i")
            aliases.setAccount(f.descriptor.id, "100", "25K 出金")
            aliases.setAccount(f.descriptor.id, "200", "50K 考试")
        }
        f
    }
    private fun ComposeUiTest.render(brokers: List<BrokerPlugin>, community: CommunityActions? = null,
                                     pick: (BrokerPlugin, String) -> Unit = { _, _ -> fail("Unexpected switch") }) {
        val registry = BrokerRegistry(brokers)
        setContent {
            CompositionLocalProvider(LocalCommunity provides community) {
                TradingTheme {
                    DesktopAccountPicker(registry, brokers.first(), "100", aliases, Modifier.width(320.dp),
                        true, true, pick, {}, null, {})
                }
            }
        }
        onNodeWithTag("quick-account-picker").performClick()
        onNodeWithTag("quick-account-menu").assertIsDisplayed()
    }

    @Test fun toolbarFitsTheAccountWithoutShrinkingTheMenu() = runDesktopComposeUiTest(width = 1320, height = 830) {
        val child = AccountInfo("1466817", "FNFT-8024817")
        val broker = RiskFixture(login = "tradovate-demo-0", children = listOf(child))
        val runtime = TradingRuntime(store, listOf(broker)).apply { paused.value = true }
        fun rename(name: String, alias: String) = runBlocking {
            runtime.accountAliases.setLogin(broker.descriptor.id, name)
            runtime.accountAliases.setAccount(broker.descriptor.id, child.id, alias)
        }
        rename("PaperDesk", "50K考试")
        setContent { TradingScreen(runtime) }
        val picker = onNodeWithTag("quick-account-picker")
        picker.assertTextContains("PaperDesk").assertTextContains("50K考试").assertTextContains("· 6817")
        val toolbar = onNodeWithTag("desktop-trade-accounts")
        val normal = toolbar.fetchSemanticsNode().boundsInRoot.width
        assertTrue(normal in 180f..252f, "Unexpected account width: $normal")
        rename("ABC", "A")
        picker.assertTextContains("ABC").assertTextContains("A")
        assertTrue(toolbar.fetchSemanticsNode().boundsInRoot.width < normal)
        rename("Take Profit Trader", "Very long account alias for testing")
        picker.assertTextContains("· 6817")
        assertTrue(toolbar.fetchSemanticsNode().boundsInRoot.width <= 280f)
        picker.performClick()
        onNodeWithTag("quick-account-menu").assertWidthIsEqualTo(444.dp)
        assertTrue(broker.events.isEmpty())
    }

    @Test fun browsingPinningAndEditingAreIndependentOfTrading() = runDesktopComposeUiTest(width = 1100, height = 800) {
        val all = brokers()
        val picks = mutableListOf<Pair<String,String>>()
        render(all) { f, id -> picks.add(f.descriptor.id to id) }
        onNodeWithTag("picker-more").assertTextContains("更多 5").performClick()
        onNodeWithTag("picker-pin-tradovate-demo-4").performClick()
        waitUntil(timeoutMillis = 5000) { aliases.desktopPicker.settings.value.pinned.isNotEmpty() }
        onNodeWithTag("quick-login-tradovate-demo-4").performClick()
        onNodeWithTag("quick-account-100").assertIsNotSelected()
        onNodeWithTag("rename-account-100").performClick()
        onNodeWithTag("alias-field").performTextReplacement("新别名")
        onNodeWithTag("alias-save").performClick()
        waitUntil(timeoutMillis = 5000) { aliases.aliases.value.accounts["tradovate-demo-4"]?.get("100") == "新别名" }
        onNodeWithTag("quick-account-picker").assertTextContains("FundedNext")
        onNodeWithTag("quick-account-300").assertDoesNotExist()
        onNodeWithTag("picker-hide-readonly").performClick()
        waitUntil(timeoutMillis = 5000) { !aliases.desktopPicker.settings.value.hideReadOnly }
        onNodeWithTag("quick-account-300").assertIsDisplayed()
        val fresh = AccountAliasesController(store)
        assertEquals(listOf("tradovate-demo-4"), fresh.desktopPicker.settings.value.pinned)
        assertEquals("25K 出金", fresh.aliases.value.accounts["tradovate-demo-0"]?.get("100"))
        assertTrue(picks.isEmpty())
        onNodeWithTag("account-search").performTextReplacement("6391")
        onNodeWithTag("quick-account-tradovate-demo-4-200").assertIsDisplayed().performClick()
        assertEquals(listOf("tradovate-demo-4" to "200"), picks)
        assertTrue(all.all { it.events.isEmpty() })
    }

    @Test fun saveUploadLoadAndUndoAreInline() = runDesktopComposeUiTest(width = 970, height = 650) {
        val all = brokers(1)
        val actions = CommunityActions({}, {})
        actions.drawingTemplates = AccountDrawingTemplates({ 7L }) { _, _ -> error("no network") }
        val key = all.first().descriptor.id to "100"
        val calls = mutableListOf<Boolean>()
        var upload = ""
        actions.aliasSync = { epoch, save, select ->
            assertEquals(7L, epoch)
            val current = aliases.aliases.value
            val local = current.accounts.getValue(key.first).getValue(key.second)
            calls.add(save)
            if (save) upload = local else {
                val choice = select(listOf(AliasChange(key, local, "cloud")))
                assertEquals(setOf(key), choice)
                check(aliases.mergeAccounts(current, mapOf(key to "cloud")) { true })
            }
            1
        }
        render(all, actions)
        onNodeWithTag("picker-firms").assertDoesNotExist()
        onNodeWithTag("rename-account-100").performClick()
        onNodeWithTag("alias-field").performTextReplacement("Local")
        onNodeWithTag("aliases-true").performClick()
        waitUntil(timeoutMillis = 5000) { upload == "Local" }
        onNodeWithTag("alias-dialog").assertDoesNotExist()
        onNodeWithTag("quick-account-100").assertTextContains("Local")
        onNodeWithTag("aliases-false").performClick()
        waitUntil(timeoutMillis = 5000) { aliases.aliases.value.accounts[key.first]?.get(key.second) == "cloud" }
        onNodeWithTag("picker-alias-action").performClick()
        waitUntil(timeoutMillis = 5000) { aliases.aliases.value.accounts[key.first]?.get(key.second) == "Local" }
        assertEquals(listOf(true, false), calls)
        onNodeWithTag("quick-account-menu").assertIsDisplayed()
        onNodeWithTag("rename-account-200").performClick()
        onNodeWithTag("alias-field").performTextReplacement("discard")
        onNodeWithTag("alias-field").performKeyInput { pressKey(Key.Escape) }
        onNodeWithTag("alias-field").assertDoesNotExist()
        onNodeWithTag("quick-account-200").assertTextContains("50K 考试")
    }

    @Test fun directCrossLoginSelectionUsesRequestedChildEvenWhenIdsOverlap() = runDesktopComposeUiTest(width = 1320, height = 830) {
        val all = brokers(2)
        val runtime = TradingRuntime(store, all).apply { paused.value = true }
        setContent { TradingScreen(runtime) }
        onNodeWithTag("quick-account-picker").performClick()
        onNodeWithTag("quick-login-tradovate-demo-1").performClick()
        onNodeWithTag("quick-account-picker").assertTextContains("FundedNext")
        onNodeWithTag("quick-account-200").performClick()
        onNodeWithTag("quick-account-picker").assertTextContains("Lucid Trading").assertTextContains("50K 考试")
        waitUntil(timeoutMillis = 5000) { runtime.savedLogins.selectedAccount("tradovate-demo-1") == "200" }
        assertTrue(all.all { it.events.isEmpty() })
    }

    @Test fun copyGroupsSwitchTheMainPickerByLoginAndChildWithoutTrading() = runDesktopComposeUiTest(width = 1440, height = 940) {
        val all = brokers(2)
        val runtime = TradingRuntime(store, all).apply { paused.value = true }
        fun group(index: Int) = CopyGroup("g$index", "Group $index", CopyAccount(all[index].descriptor.id, "200"),
            followers = listOf(CopyFollower(CopyAccount(all[index].descriptor.id, "100"))))
        val groups = listOf(group(0), group(1))
        val view = CopyView(groups = groups, active = setOf("g1"), accounts = groups.flatMap { g ->
            g.members().map { CopyChoice(it, it.account, false, true) }
        })
        val dock = CopyDock(rail = { open, toggle -> CopyRailButton(open, 1, false, toggle) }, panel = { close ->
            CopyManager(view, close, { fail("save") }, { fail("pause") }, { fail("check") }) { _, _ -> fail("group action") }
        })
        setContent { CompositionLocalProvider(LocalCopyDock provides dock) { TradingScreen(runtime) } }
        onNodeWithTag("rail-copy").performScrollTo().performClick()
        onNodeWithTag("copy-warning-continue").assertDoesNotExist()
        onNodeWithTag("copy-pick-g0").assertDoesNotExist()
        onNodeWithTag("copy-pick-g1").assertIsDisplayed().performClick()
        onNodeWithTag("copy-expand-leader-g1").performClick()
        onNodeWithTag("copy-current-g1").assertIsDisplayed()
        onNodeWithTag("copy-account-close").performClick()
        onNodeWithTag("quick-account-picker").assertDoesNotExist()
        onNodeWithTag("workspace-tab-copy").assertIsDisplayed()
        onNodeWithTag("close-workspace-copy").performClick()
        onNodeWithTag("quick-account-picker").assertTextContains(firms[1]).assertTextContains("50K 考试")
        onNodeWithTag("rail-copy").performScrollTo().performClick()
        onNodeWithTag("copy-leader-chooser").assertDoesNotExist()
        onNodeWithTag("copy-expand-leader-g1").performClick()
        onNodeWithTag("copy-current-g1").assertIsDisplayed()
        onNodeWithTag("copy-account-close").performClick()
        onNodeWithTag("copy-expand-g1-0").performClick()
        onNodeWithTag("copy-switch-g1-0").performClick()
        onNodeWithTag("copy-current-g1-0").assertIsDisplayed()
        onNodeWithTag("copy-account-close").performClick()
        waitUntil(timeoutMillis = 5000) { runtime.savedLogins.selectedAccount(all[1].descriptor.id) == "100" }
        for (index in listOf(0, 1, 0)) {
            onNodeWithTag("copy-select-g$index").performScrollTo().performClick()
            onNodeWithTag("copy-expand-leader-g$index").performClick()
            onNodeWithTag("copy-switch-g$index").performClick()
            onNodeWithTag("copy-current-g$index").assertIsDisplayed().assertHasNoClickAction()
            onNodeWithTag("copy-account-close").performClick()
            onNodeWithTag("workspace-tab-main").performClick()
            onNodeWithTag("quick-account-picker").assertTextContains(firms[index]).assertTextContains("50K 考试")
            onNodeWithTag("workspace-tab-copy").performClick()
            waitUntil(timeoutMillis = 5000) { runtime.savedLogins.selectedAccount(all[index].descriptor.id) == "200" }
            onNodeWithTag("desktop-copy").assertIsDisplayed()
        }
        assertTrue(all.all { it.events.isEmpty() && it.placed.isEmpty() })
    }

    @Test fun loginRequiredAndEnterToRenameStayInsideThePicker() = runDesktopComposeUiTest(width = 900, height = 610) {
        val all = brokers(4)
        val actions = CommunityActions({}, {})
        var attempted = false
        actions.aliasSync = { _, _, _ -> attempted = true; 0 }
        render(all, actions)
        onNodeWithTag("picker-more").assertDoesNotExist()
        onNodeWithTag("quick-login-tradovate-demo-3").assertIsDisplayed()
        onNodeWithTag("rename-account-200").performClick()
        onNodeWithTag("alias-field").performTextReplacement("新名称")
        onNodeWithTag("alias-field").performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 5000) { aliases.aliases.value.accounts["tradovate-demo-0"]?.get("200") == "新名称" }
        onNodeWithTag("aliases-true").performClick()
        onNodeWithTag("picker-alias-action").assertTextContains("登录社区")
        onNodeWithTag("quick-account-200").assertTextContains("新名称")
        onNodeWithTag("alias-dialog").assertDoesNotExist()
        assertFalse(attempted)
    }

    @Test fun largeFirmListSearchPromotesTheBrowsedLoginWithoutSelectingIt() = runDesktopComposeUiTest(width = 980, height = 610) {
        render(brokers(12))
        onNodeWithTag("picker-more").assertTextContains("更多 9").performClick()
        onNodeWithTag("account-search").performTextReplacement("Firm 11")
        onNodeWithTag("picker-company-tradovate-demo-11").performClick()
        onNodeWithTag("quick-login-tradovate-demo-11").assertIsSelected()
        onNodeWithTag("quick-login-tradovate-demo-0").assertIsDisplayed()
        onNodeWithTag("quick-account-picker").assertTextContains("FundedNext")
        onNodeWithTag("quick-account-100").assertIsNotSelected()
        onNodeWithTag("picker-connect").performClick()
        onNodeWithTag("picker-connect-Tradovate").assertIsDisplayed()
    }

    @Test fun shortcutsAndUndoRespectIdentity() = runBlocking {
        val p = DesktopPickerSettings(pinned = listOf("8", "2"), recent = listOf("3"))
        val ids = (1..12).map { it.toString() }
        for (n in 1..4) assertEquals(ids.take(n), p.shortcuts(ids.take(n), "1", "1"))
        assertEquals(listOf("8", "1", "12"), p.shortcuts(ids, "1", "12"))
        val k = "login" to "id"
        aliases.setAccount("login", "id", "after")
        val change = mapOf(k to ("" to "cloud"))
        assertFalse(aliases.undoLoad(change) { true })
        aliases.setAccount("login", "id", "cloud")
        assertFalse(aliases.undoLoad(change) { false })
        assertTrue(aliases.undoLoad(change) { true })
        assertTrue(aliases.aliases.value.accounts.isEmpty())
    }
}
