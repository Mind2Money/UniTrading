package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

class CopyCapacityUiTest {
    @get:Rule val compose = createComposeRule()

    private val master = CopyAccount("a", "001")
    private val child = CopyAccount("b", "002")
    private val group = CopyGroup(name = "team", master = master, followers = listOf(CopyFollower(child)))
    private val setup = CopyTrialSetup("NQH7", group.members().associateWith { 10 })
    private val view = CopyView(groups = listOf(group), accounts = listOf(CopyChoice(master, "Alpha", false, true),
        CopyChoice(child, "Beta", false, true, alias = "Beta")), trialSetups = mapOf(group.id to setup))

    @Test fun changingFromManualEditToRemovalRequiresSeparateApproval() {
        val cache = CopyCapacity(3, "自定义", 1, ceilings = CopyCeilings(10, 3, 3))
        var cleared: Pair<CopyAccount, String>? = null
        val actions = CopyCapacityActions({ _, _ -> fail("Unrequested trial") },
            { _, _, _ -> fail("Unrequested edit") }, { key, code -> cleared = key to code })
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.65f)) {
                TradingTheme {
                    CopyCapacityDialog(child, group, view.copy(capacities = mapOf(child to cache)), actions) {}
                }
            }
        }
        compose.onNodeWithTag("copy-limit-breakdown").assertTextContains("10", substring = true)
        val ack = compose.onNodeWithTag("copy-limit-ack")
        val confirm = compose.onNodeWithTag("copy-limit-confirm")
        compose.onNodeWithTag("copy-limit-input").performScrollTo().performTextReplacement("2")
        ack.performScrollTo().performClick()
        confirm.assertIsEnabled()
        compose.onNodeWithTag("copy-limit-clear").performScrollTo().performClick()
        confirm.assertIsNotEnabled()
        compose.runOnIdle { assertNull(cleared) }
        ack.performScrollTo().performClick()
        confirm.performClick()
        compose.runOnIdle { assertEquals(child to setup.contract, cleared) }
    }

    @Test fun sharedPoolAndActualOrderBottleneckAreSeparate() {
        val member = CopyBinding(2, mapOf(child to CopyConstraint.SHARED))
        val lower = CopyBinding(7, mapOf(child to CopyConstraint.TICKET))
        val limit = CopyLimit(2, 0, 0, 0, 2, setOf(child), 2, 22, 2, 7,
            usageDetail = CopyLimitDetail(2200, member, lower))
        compose.setContent {
            TradingTheme { CopyLimitSummary(group, view.copy(limits = mapOf(group.id to limit))) }
        }
        compose.onNodeWithTag("copy-shared-${group.id}").assertTextEquals("0 / 22")
        compose.onNodeWithTag("copy-limit-remaining-micro").assertTextEquals("7 Micro")
        compose.onNodeWithTag("copy-constraint-Micro").assertTextContains("Beta", substring = true)
    }
}
