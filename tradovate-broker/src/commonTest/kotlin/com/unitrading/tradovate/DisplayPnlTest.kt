package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlin.test.*
import kotlinx.serialization.json.*

class DisplayPnlTest {
    // Independent settlement tape in cents. Fixed totals include -$7.50 already settled.
    // Prices encoded as cents for this fixture. Long liquidation +4 ticks, short -4 ticks.
    @Test fun tenIndependentContractTapesBothSides() {
        data class Tape(val root:String,val tick:Long,val value:Long,val buy:Long,val sell:Long)
        val rows = listOf(
            Tape("ES",25,12500000,4250,-5750), Tape("MES",25,1250000,-250,-1250),
            Tape("NQ",25,5000000,1250,-2750), Tape("MNQ",25,500000,-550,-950),
            Tape("YM",100,5000000,1250,-2750), Tape("MYM",100,500000,-550,-950),
            Tape("GC",10,10000000,3250,-4750), Tape("MGC",10,1000000,-350,-1150),
            Tape("CL",1,10000000,3250,-4750), Tape("MCL",1,1000000,-350,-1150))
        for (row in rows) for (side in listOf(Side.BUY, Side.SELL)) {
            val symbol = row.root+"Z6"
            val spec = Instrument(symbol,symbol,"Futures",2,row.tick,row.value)
            val held = Position("1:12",symbol,side,100,10000,0,marginMicros=0)
            val bid = 10000L + 4*row.tick - if (side == Side.SELL) row.tick else 0
            val observed = checkedAdd(-7500000L, positionPnl(spec, held, Quote(bid, bid+row.tick, 0)))
            val expected = (if (side == Side.BUY) row.buy else row.sell)*10000L
            assertEquals(expected, observed, symbol)
        }
    }

    @Test fun reportedTotalAlreadyIncludesCosts() {
        val values = buildJsonObject {
            put("totalPnL", 8)
            put("realizedPnL", -2)
            put("openPnL", 10)
            put("commission", 2)
        }
        assertEquals(8000000L, mapDailyPnl(values, null, 0)?.totalMicros)
        assertNull(mapDailyPnl(JsonObject(values - "totalPnL"), null, 0))
        assertFails { checkedAdd(Long.MAX_VALUE, 1) }
    }

    @Test fun distinctProductsRetainTheirOwnContractValues() {
        val es = Instrument("ESH7", "ES", "Futures", 2, 25, 12500000)
        val mes = Instrument("MESH7", "MES", "Futures", 2, 25, 1250000)
        val a = Position("1:1", "ESH7", Side.BUY, 100, 10000, 0, marginMicros = 0)
        val b = Position("1:2", "MESH7", Side.SELL, 100, 10000, 0, marginMicros = 0)
        assertEquals(45000000L, checkedAdd(positionPnl(es, a, Quote(10100, 10125, 100)),
            positionPnl(mes, b, Quote(10075, 10100, 100))))
    }

    @Test fun bothEnvironmentsReportPnlWithoutAppLock() {
        for (environment in TradovateEnvironment.entries) {
            val broker = TradovateBroker(TradovateSession(environment, "x".repeat(26), null, 42, "offline", 4102444800000),
                MockTradovateWire())
            assertTrue(broker.capabilities.tradingDayPnl)
            assertFalse(broker.capabilities.allowLocalPnlRules)
            assertTrue(broker.capabilities.ocoProtection)
        }
    }

    @Test fun displayRetainsBrokerTradingDayAndSignedAmounts() {
        for ((day, total) in listOf(18 to -125, 21 to 0, 22 to 125)) {
            val cash = buildJsonObject { putJsonObject("tradeDate") {
                put("year", 2026)
                put("month", 12)
                put("day", day)
            } }
            val daily = assertNotNull(mapDailyPnl(buildJsonObject { put("totalPnL", total) }, cash, 1))
            assertEquals("2026-12-$day", daily.tradingDay)
            assertEquals(total * 1000000L, daily.totalMicros)
        }
    }
}
