package com.unitrading.ui

import com.unitrading.broker.FuturesContractSpec
import com.unitrading.broker.Instrument
import kotlin.test.*

class MarketSymbolSearchTest {
    private fun instrument(symbol: String) = Instrument(symbol, "S&P futures", "期货", 2,
        tickValueMicrosPerLot = 1, isContinuous = symbol.startsWith("@"))
    private val catalog = listOf("MESZ6", "@MES", "ESZ6", "@ES").map(::instrument)

    @Test fun aliasesAreNormalizedAndExactContinuousRootRanksFirst() {
        assertEquals("@ES", marketSearchResults(catalog, " es ").first().symbol)
        assertEquals(listOf("@ES"), marketSearchResults(catalog, " @es ").map { it.symbol })
        assertEquals(listOf("@ES"), marketSearchResults(catalog, "ES1!").map { it.symbol })
        assertEquals(listOf("ESZ6"), marketSearchResults(catalog, "esz6").map { it.symbol })
        assertEquals(4, marketSearchResults(catalog, "S&P").size)
        assertTrue(marketSearchResults(catalog, "missing").isEmpty())
    }

    @Test fun explicitDeliveryUsesVerifiedYearEvenWhenTheBrokerReusesTheSymbol() {
        fun listed(symbol: String, root: String, yearMonth: Int) =
            instrument(symbol).copy(futures = FuturesContractSpec(root, "NYMEX", 1.0, deliveryYearMonth = yearMonth))
        val listings = listOf(listed("CLZ1", "CL", 203112), listed("CLZ21", "CL", 202112), listed("GCF7", "GC", 202701))
        assertEquals(listOf("CLZ21"), marketSearchResults(listings, "CL 2021-12").map { it.symbol })
        assertEquals(listOf("CLZ1"), marketSearchResults(listings, "CLZ2031").map { it.symbol })
        assertEquals(listOf("GCF7"), marketSearchResults(listings, "GC202701").map { it.symbol })
    }
}
