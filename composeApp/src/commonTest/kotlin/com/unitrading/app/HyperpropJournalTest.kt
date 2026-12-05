package com.unitrading.app

import com.unitrading.broker.*
import io.ktor.client.HttpClient
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.*
import kotlin.time.Instant

class HyperpropJournalTest {
    private fun ms(text: String) = Instant.parse(text).toEpochMilliseconds()

    @Test fun newYorkSessionDayHandlesDaylightSavingChange() {
        assertEquals(ms("2026-03-07T23:00:00Z"), hyperpropJournalDayStart(ms("2026-03-08T21:59:00Z"), HyperpropJournalDay.NEW_YORK_SESSION))
        assertEquals(ms("2026-03-08T22:00:00Z"), hyperpropJournalDayStart(ms("2026-03-08T22:00:00Z"), HyperpropJournalDay.NEW_YORK_SESSION))
        assertEquals(ms("2026-11-01T23:00:00Z"), hyperpropJournalDayStart(ms("2026-11-01T23:30:00Z"), HyperpropJournalDay.NEW_YORK_SESSION))
    }

    @Test fun pagesAreFilteredByAccountAndPaginationCannotPretendComplete() {
        fun obj(s: String) = Json.parseToJsonElement(s).jsonObject
        assertFails { hyperpropOrdersPage(obj("""{"success":true,"data":{"orders":[],"hasMore":true,"nextCursor":null}}"""), "a") }
        assertFails { hyperpropOrdersPage(obj("""{"success":true,"data":{"orders":[{"id":"x","account_id":"b"}],"hasMore":false,"nextCursor":null}}"""), "a") }
    }

    @Test fun tradeFeesMustBeExplicitAndValidBeforeNetPnlIsShown() {
        val spec = Instrument("MESZ6", "MES", "futures", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000)
        fun trade(fee: String) = Json.parseToJsonElement("""{"success":true,"data":{"trades":[{"id":"t","account_id":"a","contract":"MESZ6","side":"long","quantity":1,"entry_price":5485.25,"exit_price":5486,"entry_time":"2026-12-04T22:00:00Z","exit_time":"2026-12-04T22:01:00Z","gross_pnl":3.75,"fee":$fee,"commission":0,"liquidation_fee":0}]}}""").jsonObject
        assertEquals(2_750_000L, hyperpropClosedTrades(trade("1"), "a", listOf(spec)).single().netPnlMicros)
        assertNull(hyperpropClosedTrades(trade("-1"), "a", listOf(spec)).single().netPnlMicros)
    }

    @Test fun loadsEveryOrderPageIncludingOldOrdersUpdatedToday() = runTest {
        var pages = 0
        val engine = HyperpropTestEngine { request ->
            val body = when (request.url.encodedPath) {
                "/trade/api-keys/session" -> """{"access_token":"fake","session_type":"personal_api_key","scope":"read","account_ids":["a"]}"""
                "/trade/accounts" -> """{"success":true,"data":[{"id":"a","organization":{"name":"Traders Launch"}}]}"""
                "/platform/v1/user/trading/orders" -> {
                    assertEquals("a", request.url.parameters["accountId"])
                    pages++
                    if (request.url.parameters["cursor"] == null)
                        """{"success":true,"data":{"orders":[{"id":"1","account_id":"a","contract":"MESZ6","status":"filled","quantity":1,"processed_at":"2026-12-04T23:00:00Z"}],"hasMore":true,"nextCursor":"2026-12-04T23:00:00Z|1"}}"""
                    else """{"success":true,"data":{"orders":[{"id":"2","account_id":"a","contract":"MESZ6","status":"cancelled","quantity":2,"processed_at":"2026-12-02T23:00:00Z","updated_at":"2026-12-04T23:10:00Z"}],"hasMore":false,"nextCursor":null}}"""
                }
                "/platform/v1/user/trading/trades" -> """{"success":true,"data":{"trades":[]}}"""
                else -> error("unexpected request")
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val session = HyperpropPersonalSession.connect("hpp_test_example") { HttpClient(engine) }
        try {
            val journal = session.readJournal("a", ms("2026-12-04T18:00:00Z"), emptyList())
            assertEquals(2, pages); assertTrue(journal.complete); assertTrue(journal.tradesLoaded)
            assertEquals(listOf("2", "1"), journal.orders.map { it.id })
        } finally { session.close() }
    }
}
