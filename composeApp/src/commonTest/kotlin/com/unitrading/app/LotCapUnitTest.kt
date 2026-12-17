package com.unitrading.app

import com.unitrading.broker.*
import kotlin.test.*

class LotCapUnitTest {
    private val futures = Instrument("MESZ6", "Micro E-mini S&P", "期货", 2, 25, 1_250_000, quantityUnit = "张", quantityDecimals = 0)
    private val fx = Instrument("EURUSD", "EUR/USD", "外汇", 5, 1, 1_000_000)
    private val buy = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)

    @Test fun aLoginOfWholeContractsTakesWholeNumbersInTheirUnit() {
        val unit = LotCapUnit.of(listOf(futures, futures.copy(symbol = "NQZ6")))
        assertTrue(unit.whole)
        assertEquals("张", unit.label)
        assertEquals("3", unit.format(300))
        assertEquals(300, unit.parse("3"))
        assertEquals(300, unit.parse(" 3 "))
        assertNull(unit.parse("2.5"), "a fraction of a contract cannot be traded")
        assertNull(unit.parse("3.0"))
        assertNull(unit.parse("0"))
        assertNull(unit.parse("-1"))
        assertNull(unit.parse("三"))
        assertEquals(999_999_900, unit.parse("9999999"))
        assertNull(unit.parse("10000000"), "beyond the largest cap the rules keep")
        assertNull(unit.parse("99999999999999999"))
        // A login whose contract specs have not loaded yet lists none: only the demo trades fractions, and it lists its own.
        val unloaded = LotCapUnit.of(emptyList())
        assertTrue(unloaded.whole)
        assertEquals("张", unloaded.label)
    }

    @Test fun anyFractionalInstrumentKeepsTwoDecimalsOfLots() {
        for (unit in listOf(LotCapUnit.of(listOf(futures, fx)), LotCapUnit.of(listOf(fx)))) {
            assertFalse(unit.whole)
            assertEquals("手", unit.label)
            assertEquals("2.50", unit.format(250))
            assertEquals(250, unit.parse("2.5"))
            assertEquals(1, unit.parse("0.01"))
            assertNull(unit.parse("0.001"))
            assertNull(unit.parse("0"))
        }
    }

    @Test fun theRefusalNamesTheCapInTheLoginsUnitAndTheCapStaysInHundredths() {
        val limits = AccountOrderLimits(maxLots = 300)
        val over = ExposureEffect(300, 400, false)
        // The total is the largest position the holdings and every working order could leave, exits included.
        assertEquals("超过子账户最大持仓 3 张（按持仓和全部挂单成交后的最大持仓计）。", limits.refusal(buy, over, LotCapUnit.of(listOf(futures))))
        assertEquals("超过子账户最大持仓 3.00 手（按持仓和全部挂单成交后的最大持仓计）。", limits.refusal(buy, over, LotCapUnit.of(listOf(fx))))
        assertNull(limits.refusal(buy, ExposureEffect(200, 300, false), LotCapUnit.of(listOf(futures))))
        // Already over the cap, a new order passes only as an exit, even where it leaves the total as it was.
        assertNull(limits.refusal(buy, ExposureEffect(400, 400, true)))
        assertNull(limits.refusal(buy, ExposureEffect(400, 300, true)))
        assertNotNull(limits.refusal(buy, ExposureEffect(400, 400, false)))
        assertNotNull(limits.refusal(buy, ExposureEffect(500, 400, false)))
        // An edit that raises no lots passes there while it leaves no more than there was: an entry order moved or made smaller.
        assertNull(limits.refusal(buy, ExposureEffect(500, 400, false, grows = false)))
        assertNull(limits.refusal(buy, ExposureEffect(400, 400, false, grows = false)))
        assertNotNull(limits.refusal(buy, ExposureEffect(400, 500, false, grows = false)))
        // One that raises them is held to the same rule as a new order, wherever the total ends up.
        assertNotNull(limits.refusal(buy, ExposureEffect(500, 400, false, grows = true)))
        assertNull(limits.refusal(buy, ExposureEffect(500, 400, true, grows = true)))
    }

    @Test fun rootAndMonthRestrictionsKeepDifferentScopes() {
        val limits = AccountOrderLimits(blockedSymbols = requireNotNull(parseRestrictedSymbols("mes MNQ，clz6")))
        val open = ExposureEffect(0, 100, false)
        for (code in listOf("@MES", "MESH7", "MESZ26", "MESM2027", "@MNQ", "MNQH7", "CLZ6"))
            assertNotNull(limits.refusal(buy.copy(symbol = code), open), code)
        for (code in listOf("ESZ6", "@CL", "CLH7", "MCLZ6", "MNQX"))
            assertNull(limits.refusal(buy.copy(symbol = code), open), code)
        assertNotNull(limits.refusal(buy.copy(symbol = "CLZ6", sourceSymbol = "@CL"), open))
        assertNull(limits.refusal(buy.copy(symbol = "CLH7", sourceSymbol = "@CL"), open))
        assertNull(limits.refusal(buy, ExposureEffect(100, 0, true)))
    }

    @Test fun aBlockedSymbolTakesExitsAndSaysWhyAReductionBesideOthersIsNone() {
        val blocked = AccountOrderLimits(blockedSymbols = setOf("MES"))
        assertNull(blocked.refusal(buy, ExposureEffect(300, 300, true)))
        assertNull(blocked.refusal(buy, ExposureEffect(300, 300, false, reduces = true, grows = false)), "moved or made smaller")
        assertEquals(EXITS_COVER_POSITION, blocked.refusal(buy, ExposureEffect(300, 300, false, reduces = true)))
        assertEquals("该子账户禁止交易品种 MES。", blocked.refusal(buy, ExposureEffect(300, 400, false)))
        assertEquals("该子账户禁止交易品种 MES。", blocked.refusal(buy, ExposureEffect(300, 300, false, grows = false)), "an entry only goes")
    }
}
