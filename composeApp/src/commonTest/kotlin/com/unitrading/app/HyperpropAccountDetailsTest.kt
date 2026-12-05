package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

class HyperpropAccountDetailsTest {
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test fun ruleAndFloorAreReportedOnlyWhenReturnedForTheSelectedAccount() {
        val result = obj("""{"success":true,"data":[{"id":"a","high_water_mark":100600,"plan":{"display_name":"NYC 100K"},"rule":{"name":"Legacy NYC","max_contracts":5,"micro_conversion_ratio":10,"max_loss":1000,"drawdown_type":"eod"}},{"id":"b","riskLimits":{"maxLossFloor":101000,"maxLossFloorType":"eod"}}]}""")
        val a = hyperpropAccountDetails(result, "a")
        assertEquals("NYC 100K", a.plan)
        assertEquals("5", a.maxContracts)
        assertEquals("10", a.microRatio)
        assertEquals(DrawdownMode.END_OF_DAY, a.drawdown?.mode)
        assertNull(a.drawdown?.levelMicros, "generic HWM must not be turned into an EOD floor")
        assertNull(accountDrawdown(a.drawdown, null)?.roomMicros)
        assertEquals(101_000_000_000L, hyperpropAccountDetails(result, "b").drawdown?.levelMicros)
        assertFails { hyperpropAccountDetails(result, "missing") }
    }

    @Test fun quoteBasedPnlIsEstimatedAndDisappearsWhenStaleOrDisconnected() {
        val spec = Instrument("MESZ6", "MES", "futures", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000)
        val position = Position("p", "MESZ6", Side.BUY, 100, 548525, 0, marginMicros = 0)
        val snapshot = AccountSnapshot("a", 50_000_000_000L, equityKnown = false, positions = listOf(position))
        val quote = MarketSnapshot(quotes = mapOf("MESZ6" to Quote(548550, 548575, 1_000_000)), connected = true)
        val marked = hyperpropEstimateEquity(snapshot, quote, listOf(spec), 1_001_000)
        assertTrue(marked.equityKnown); assertTrue(marked.equityEstimated)
        assertEquals(50_001_250_000L, marked.equityMicros)
        assertFalse(hyperpropEstimateEquity(marked, quote, listOf(spec), 1_020_000).equityKnown)
        assertFalse(hyperpropEstimateEquity(marked, quote.copy(connected = false), listOf(spec), 1_001_000).equityKnown)
        assertFalse(hyperpropEstimateEquity(marked, quote, emptyList(), 1_001_000).equityKnown)
        val details = HyperpropAccountDetails(drawdown = DrawdownRule(levelMicros = 49_000_000_000L, reported = true))
        assertNull(hyperpropApplyDrawdown(marked, details).drawdown?.roomMicros)
    }

    @Test fun convertsMiniEquivalentAndDisplaysOnlyReportedSessionHours() {
        val response = obj("""{"success":true,"data":[{"id":"a","rule":{"max_contracts":0.5,"micro_conversion_ratio":10,"session_window_start":"09:30","session_window_end":"16:00","session_window_timezone":"America/New_York"}}]}""")
        val details = hyperpropAccountDetails(response, "a")
        assertTrue(details.capacityMessage.contains("0 Mini 或 5 Micro"))
        assertEquals("09:30", details.sessionStart); assertEquals("16:00", details.sessionEnd)
        assertEquals("America/New_York", details.sessionTimezone)
    }
}
