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
    CopyChoice(leader, "TDV 101", false, true, listOf("NQH7", "NQM7")),
    CopyChoice(child, "Rithmic 202", false, true, listOf("NQH7", "MNQH7")),
))
private val draft = CopyDraft(name = "A", master = leader, symbol = "NQH7",
    legs = listOf(CopyLegDraft(account = child, symbol = "NQH7")))

class CopyEditorTest {
    private val t = CopyWords(false)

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
                        Column(Modifier.requiredSize(860.dp, 650.dp)) {
                            CopyEditor(editing, demo, { editing = it }, {}, { saved = it })
                        }
                    }
                }
            }
        }
    }

    @Test fun selectAccountsAndSearchLoadedContracts() {
        render(CopyDraft(name = "Cross"))
        compose.onNodeWithTag("copy-save").assertIsNotEnabled()
        fun choose(tag: String, query: String, match: String) {
            compose.onNodeWithTag(tag).performClick()
            compose.onNodeWithTag("$tag-search").performTextInput(query)
            compose.onNodeWithText(match).performClick()
        }
        choose("copy-master-account", "101", "TDV 101 · 模拟")
        choose("copy-master-symbol", "NQH", "NQH7")
        choose("copy-follower-0-account", "202", "Rithmic 202 · 模拟")
        choose("copy-follower-0-symbol", "MN", "MNQH7")
        compose.onNodeWithTag("copy-save").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(leader, saved?.master)
            assertEquals(child, saved?.followers?.single()?.account)
            assertEquals("MNQH7", saved?.followers?.single()?.symbol)
        }
    }

    @Test fun explicitSaveAndIndependentProtection() {
        render(draft)
        compose.onNodeWithTag("copy-mode-ORDER").performClick()
        compose.onNodeWithTag("copy-follower-0-protection").performClick()
        compose.onNodeWithTag("copy-follower-0-protection-INDEPENDENT").performClick()
        compose.onNodeWithTag("copy-save").assertIsNotEnabled()
        compose.onNodeWithTag("copy-follower-0-sl").performTextInput("24")
        compose.onNodeWithTag("copy-save").assertIsEnabled()
        assertNull(saved)
        compose.onNodeWithTag("copy-save").performClick()
        compose.runOnIdle {
            assertEquals(CopyMode.ORDER, saved?.mode)
            assertEquals(24, saved?.followers?.single()?.stopTicks)
        }
    }
}
