package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.broker.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Switching the trading account must not unsubscribe the shared physical quote feed. */
class HyperpropSwitchUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun switchingBackToTradovateKeepsQuotesSubscribed() = verifySwitch("tradovate-demo-1", BrokerEnvironment.REMOTE_DEMO)
    @Test fun switchingBackToRithmicKeepsQuotesSubscribed() = verifySwitch("rithmic-test-1", BrokerEnvironment.RITHMIC_TEST)

    private fun verifySwitch(id: String, environment: BrokerEnvironment) {
        val demo = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
        val subscriptions = mutableListOf<Set<String>>()
        val feed = object : BrokerPlugin by demo {
            override val descriptor = BrokerDescriptor(id, "Feed", "test", true, environment)
            override fun watchQuotes(symbols: Set<String>) { subscriptions += symbols.toSet() }
        }
        val engine = MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/trade/api-keys/session" -> """{"success":true,"data":{"access_token":"fake","session_type":"personal_api_key","scope":"read","account_ids":["a"]}}"""
                "/trade/accounts" -> """{"success":true,"data":[{"id":"a","account_number":"TEST","current_balance":50000}]}"""
                "/trade/positions", "/trade/orders/pending" -> """{"success":true,"data":[]}"""
                else -> error("Unexpected endpoint")
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val personal = runBlocking { HyperpropPersonalSession.connect("hpp_example_test") { HttpClient(engine) } }
        val hyperprop = HyperpropChartBroker(feed, personal)
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(feed, hyperprop)).apply { paused.value = true }
        val symbols = demo.instruments.take(2).map { it.symbol }
        runtime.marketWatch.update(id, symbols)
        try {
            compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f)) { TradingScreen(runtime) } }
            compose.runOnIdle { assertEquals(symbols.toSet(), subscriptions.last()) }
            compose.onNodeWithTag("quick-login-picker").performClick()
            compose.onNodeWithTag("quick-login-${hyperprop.descriptor.id}").performClick()
            compose.onNodeWithTag("quick-login-picker").performClick()
            compose.onNodeWithTag("quick-login-$id").performClick()
            compose.runOnIdle {
                assertTrue(subscriptions.none { it.isEmpty() }, "switching within one feed must not clear its quote subscriptions")
                assertEquals(symbols.toSet(), subscriptions.last())
            }
        } finally { hyperprop.disconnect() }
    }
}
