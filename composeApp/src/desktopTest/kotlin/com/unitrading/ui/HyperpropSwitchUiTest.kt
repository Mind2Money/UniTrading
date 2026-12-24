package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.broker.*
import io.ktor.client.HttpClient
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

class HyperpropSwitchUiTest {
    @get:Rule val compose = createComposeRule()
    @Test fun choosingHyperpropPromptsForTheOneFeedAndKeepsItsQuotesWhenSwitchingBack() {
        val demo = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
        val subscriptions = mutableListOf<Set<String>>()
        val feed = object : BrokerPlugin by demo {
            override val descriptor = BrokerDescriptor("tradovate-demo-1", "Tradovate", "test", true, BrokerEnvironment.REMOTE_DEMO)
            override fun watchQuotes(symbols: Set<String>) { subscriptions += symbols.toSet() }
        }
        val engine = HyperpropTestEngine { request ->
            val body = when (request.url.encodedPath) {
                "/trade/api-keys/session" -> """{"access_token":"fake","session_type":"personal_api_key","scope":"read","account_ids":["a","b"]}"""
                "/trade/accounts" -> """{"success":true,"data":[{"id":"a","organization":{"name":"Traders Launch"},"account_number":"TEST","current_balance":50000},{"id":"b","organization":{"name":"Traders Launch"},"account_number":"TEST-2","current_balance":50000}]}"""
                "/trade/positions", "/trade/orders/pending" -> """{"success":true,"data":[]}"""
                else -> error("Unexpected trading endpoint")
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val personal = runBlocking { HyperpropPersonalSession.connect("hpp_example_test") { HttpClient(engine) } }
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(feed, HyperpropUnboundBroker(personal))).apply { paused.value = true }
        val symbols = demo.instruments.take(2).map { it.symbol }
        runtime.marketWatch.update(feed.descriptor.id, symbols)
        try {
            compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f)) { TradingScreen(runtime) } }
            compose.onNodeWithTag("quick-account-picker").performClick()
            compose.onNodeWithTag("quick-login-$HYPERPROP_BROKER_ID").performClick()
            compose.onNodeWithTag("hyperprop-source-confirm").assertDoesNotExist()
            compose.onNodeWithTag("quick-account-a").performClick()
            compose.onNodeWithTag("hyperprop-source-confirm").assertIsNotEnabled()
            compose.onNodeWithTag("hyperprop-source-${feed.descriptor.id}-${feed.catalog.value.accounts.first().id}").performClick()
            compose.onNodeWithTag("hyperprop-source-confirm").performClick()
            compose.waitUntil(5_000) { runtime.registry.plugins.any { it is HyperpropChartBroker } }
            compose.waitForIdle()
            val bound = runtime.registry.plugins.filterIsInstance<HyperpropChartBroker>().single()
            compose.onNodeWithTag("quick-account-picker").performClick()
            compose.onNodeWithTag("picker-hide-readonly").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("quick-account-b").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("quick-account-b").performClick()
            compose.onNodeWithTag("hyperprop-source-confirm").assertDoesNotExist()
            compose.runOnIdle { assertSame(bound, runtime.registry.plugins.filterIsInstance<HyperpropChartBroker>().single()) }
            compose.onNodeWithTag("quick-account-picker").performClick()
            compose.onNodeWithTag("quick-login-${feed.descriptor.id}").performClick()
            compose.onNodeWithTag("quick-account-${feed.catalog.value.accounts.first().id}").performClick()
            compose.runOnIdle {
                assertTrue(subscriptions.isNotEmpty())
                assertTrue(subscriptions.none { it.isEmpty() }, "switching within the same feed must not unsubscribe it")
                assertEquals(symbols.toSet(), subscriptions.last())
            }
        } finally { runtime.registry.unregister(HYPERPROP_BROKER_ID) }
    }
}
