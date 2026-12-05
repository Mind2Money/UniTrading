package com.unitrading.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.unitrading.app.*
import com.unitrading.broker.*
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals

class HyperpropSourceUiTest {
    @get:Rule val compose = createComposeRule()
    private val demo = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
    private fun source(id: String, environment: BrokerEnvironment) = object : BrokerPlugin by demo {
        override val descriptor = BrokerDescriptor(id, id, "feed", true, environment)
    }

    @Test fun evenOneSourceRequiresAnExplicitSelection() {
        val source = source("tdv", BrokerEnvironment.REMOTE_DEMO)
        var selected: BrokerPlugin? = null
        compose.setContent { TradingTheme(ThemeSettings()) { HyperpropSourceDialog(listOf(source), onDismiss = {}, onSelected = { broker, _ -> selected = broker }) } }
        compose.onNodeWithTag("hyperprop-source-confirm").assertIsNotEnabled()
        compose.onNodeWithTag("hyperprop-source-tdv-${source.catalog.value.accounts.first().id}").performClick()
        compose.onNodeWithTag("hyperprop-source-confirm").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(source, selected) }
    }

    @Test fun selectingOneOfSeveralSourcesUsesExactlyThatLogin() {
        val tdv = source("tdv", BrokerEnvironment.REMOTE_DEMO)
        val rim = source("rim", BrokerEnvironment.RITHMIC_PAPER)
        var selected: BrokerPlugin? = null
        compose.setContent { TradingTheme(ThemeSettings()) { HyperpropSourceDialog(listOf(tdv, rim), onDismiss = {}, onSelected = { broker, _ -> selected = broker }) } }
        compose.onNodeWithTag("hyperprop-source-confirm").assertIsNotEnabled()
        compose.onNodeWithTag("hyperprop-source-rim-${rim.catalog.value.accounts.first().id}").performClick()
        compose.onNodeWithTag("hyperprop-source-confirm").performClick()
        compose.runOnIdle { assertEquals(rim, selected) }
    }
}
