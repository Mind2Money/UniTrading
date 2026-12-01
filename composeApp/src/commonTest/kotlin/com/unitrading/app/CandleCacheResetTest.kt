package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class CandleCacheResetTest {
    private class ChartBroker(val id: String, val disk: SnapshotStore) : BrokerPlugin {
        override val descriptor = BrokerDescriptor(id, id, "", true, BrokerEnvironment.REMOTE_DEMO)
        override val capabilities = BrokerCapabilities()
        override val instruments = emptyList<Instrument>()
        override val accounts = emptyList<AccountInfo>()
        override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
        override val market = MutableStateFlow(MarketSnapshot())
        var cleared: Set<String>? = null
        var cacheGoneBeforeClear = false
        override fun openSession(accountId: String): AccountSession = error("not used")
        override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        override fun chartSymbols() = setOf("@MES", "MESZ6")
        override suspend fun relatedChartSymbols(symbols: Set<String>) =
            if ("@MES" in symbols || "MESZ6" in symbols) symbols + setOf("@MES", "MESZ6") else symbols
        override suspend fun clearChartHistory(symbols: Set<String>?) {
            cleared = symbols
            cacheGoneBeforeClear = disk.keys().none { "-404d4553-" in it || "-4d45535a36-" in it }
        }
    }

    @Test fun clearingRithmicLeavesTradovateChartsAndOlderPagesAlone() = runTest {
        val disk = MemorySnapshotStore()
        val rim = ChartBroker("rithmic-paper-test", disk)
        val tdv = ChartBroker("tradovate-demo-test", disk)
        val runtime = TradingRuntime(disk, additionalPlugins = listOf(rim, tdv))
        val rimKey = "candles-v1-rithmic-v4-paper-404d4553-5"
        val tdvKey = "candles-v1-v2-demo-shared-404d4553-5"
        disk.write(rimKey, "rim"); disk.write(tdvKey, "tdv")
        val oldRim = runtime.candleResetRevision.value.forSymbol("@MES", CandleCacheProvider.RITHMIC)
        val oldTdv = runtime.candleResetRevision.value.forSymbol("@MES", CandleCacheProvider.TRADOVATE)
        assertTrue(runtime.clearCandleCache(setOf("@MES"), CandleCacheProvider.RITHMIC))
        assertEquals(setOf("@MES", "MESZ6"), rim.cleared)
        assertNull(tdv.cleared)
        assertNull(disk.read(rimKey)); assertEquals("tdv", disk.read(tdvKey))
        runtime.saveChartHistoryIfCurrent("@MES", oldRim, CandleCacheProvider.RITHMIC) { disk.write(rimKey, "late") }
        runtime.saveChartHistoryIfCurrent("@MES", oldTdv, CandleCacheProvider.TRADOVATE) { disk.write(tdvKey, "updated") }
        assertNull(disk.read(rimKey)); assertEquals("updated", disk.read(tdvKey))
    }

    @Test fun bothBrokersAndAllLinkedChartsAreClearedAfterDiskAndOldPagesCannotSave() = runTest {
        val disk = MemorySnapshotStore()
        val rim = ChartBroker("rim", disk)
        val tdv = ChartBroker("tdv", disk)
        val runtime = TradingRuntime(disk, additionalPlugins = listOf(rim, tdv))
        val alias = "candles-v1-rithmic-404d4553-5"
        val datedRange = "range-candles-v1-tradovate-4d45535a36-8"
        val other = "candles-v1-tradovate-404d4e51-60"
        listOf(alias, datedRange, other).forEach { disk.write(it, "old") }
        val before = runtime.candleResetRevision.value.forSymbol("@MES")
        assertTrue(runtime.clearCandleCache(setOf("@MES")))
        assertEquals(setOf("@MES", "MESZ6"), rim.cleared)
        assertEquals(rim.cleared, tdv.cleared)
        assertTrue(rim.cacheGoneBeforeClear && tdv.cacheGoneBeforeClear)
        assertEquals("old", disk.read(other))
        assertEquals(runtime.candleResetRevision.value.forSymbol("@MES"), runtime.candleResetRevision.value.forSymbol("MESZ6"))
        runtime.saveChartHistoryIfCurrent("@MES", before) { disk.write(alias, "stale page") }
        assertNull(disk.read(alias))
        runtime.saveChartHistoryIfCurrent("@MES", runtime.candleResetRevision.value.forSymbol("@MES")) { disk.write(alias, "fresh page") }
        assertEquals("fresh page", disk.read(alias))
    }
}
