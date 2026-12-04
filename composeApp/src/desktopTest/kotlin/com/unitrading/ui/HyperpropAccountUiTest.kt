package com.unitrading.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.junit4.createComposeRule
import com.unitrading.app.*
import com.unitrading.broker.*
import io.ktor.client.HttpClient
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

class HyperpropAccountUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun accountShowsRulesAndOrdersWithoutClaimingAnUnknownFloor() {
        val feed = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
        val now = kotlin.time.Clock.System.now().toString()
        val engine = HyperpropTestEngine { request ->
            val body = when (request.url.encodedPath) {
                "/trade/api-keys/session" -> """{"access_token":"fake","session_type":"personal_api_key","scope":"read","account_ids":["a"]}"""
                "/trade/accounts" -> """{"success":true,"data":[{"id":"a","account_number":"TL-1","organization":{"name":"Traders Launch"},"current_balance":100000,"plan":{"display_name":"NYC"},"rule":{"max_contracts":0.5,"micro_conversion_ratio":10,"drawdown_type":"eod"}}]}"""
                "/trade/positions", "/trade/orders/pending" -> """{"success":true,"data":[]}"""
                "/platform/v1/user/trading/orders" -> """{"success":true,"data":{"orders":[{"id":"o1","account_id":"a","contract":"MESZ6","side":"buy","order_type":"market","quantity":1,"filled_quantity":1,"filled_price":5485.25,"status":"filled","processed_at":"$now"}],"hasMore":false,"nextCursor":null}}"""
                "/platform/v1/user/trading/trades" -> """{"success":true,"data":{"trades":[],"total":0}}"""
                else -> error("Unexpected endpoint")
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val personal = runBlocking { HyperpropPersonalSession.connect("hpp_test_example") { HttpClient(engine) } }
        val broker = HyperpropChartBroker(feed, personal)
        try {
            runBlocking { broker.resynchronize() }
            compose.setContent { TradingTheme(ThemeSettings()) { HyperpropAccountDetailsCard(broker, "a") } }
            compose.onNodeWithTag("hyperprop-rule-capacity").assertTextContains("0 Mini 或 5 Micro", substring = true)
            compose.onNodeWithTag("hyperprop-eod-floor").assertTextContains("未提供", substring = true)
            val captures = File("build/reports/hyperprop-ui").also { it.mkdirs() }
            ImageIO.write(compose.onNodeWithTag("hyperprop-account-details").captureToImage().toAwtImage(), "png", File(captures, "account.png"))
            compose.onNodeWithTag("hyperprop-open-orders").performClick()
            compose.waitUntil(5_000) { broker.journals.value["a"]?.loaded == true }
            compose.onNodeWithTag("hyperprop-history-order-o1").assertExists()
            ImageIO.write(compose.onNodeWithTag("hyperprop-order-history").captureToImage().toAwtImage(), "png", File(captures, "orders.png"))
            compose.onNodeWithTag("hyperprop-day-NEW_YORK_DATE").performClick()
            compose.waitUntil(5_000) {
                broker.journals.value["a"]?.let { it.loaded && !it.loading && it.fromMs == hyperpropJournalDayStart(
                    kotlin.time.Clock.System.now().toEpochMilliseconds(), HyperpropJournalDay.NEW_YORK_DATE) } == true
            }
            compose.onNodeWithTag("hyperprop-history-order-o1").assertExists()
        } finally { broker.disconnect() }
    }
}
