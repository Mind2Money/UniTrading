package com.unitrading.app

import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.*

class MarketWatchPreferencesTest {
    private val spec = Instrument("@MES", "Micro S&P", "连续合约", 2, tickValueMicrosPerLot = 1, isContinuous = true)

    @Test fun orderRemovalAndEmptyListSurviveRestartWithoutMixingBrokers() {
        val store = MemorySnapshotStore()
        val prefs = MarketWatchPreferences(store)
        prefs.initialize("demo", listOf(spec, spec.copy(symbol = "@ES")), "@MES")
        prefs.update("demo", listOf("@ES", "@MES", "@ES"))
        prefs.update("live", listOf("@GC"))
        val restored = MarketWatchPreferences(store)
        assertEquals(listOf("@ES", "@MES"), restored.lists.value["demo"])
        assertEquals(listOf("@GC"), restored.lists.value["live"])
        restored.update("demo", emptyList())
        val empty = MarketWatchPreferences(store)
        empty.initialize("demo", listOf(spec), "@MES")
        assertTrue(empty.lists.value.getValue("demo").isEmpty())
    }

    @Test fun backgroundUsesOnlyFourPeriodsAndTheSelectedPeriodFirst() {
        val starred = listOf(Timeframe.H1, Timeframe.M1, Timeframe.M5)
        assertEquals(
            listOf(Timeframe.M5, Timeframe.M1, Timeframe.M15, Timeframe.H1).flatMap { listOf("@ES" to it, "@MES" to it) },
            historyPreloadSeries(listOf("@ES", "@MES"), "@MES", Timeframe.M5, starred))
        assertEquals(listOf(Timeframe.M15, Timeframe.M1, Timeframe.M5, Timeframe.H1).map { "@ES" to it },
            historyPreloadSeries(listOf("@ES"), "MESZ6", Timeframe.M15, listOf(Timeframe.M1)))
        assertTrue(historyPreloadSeries(emptyList(), "@MES", Timeframe.M5, starred).isEmpty())
    }

    @Test fun openTabSymbolsReadTheFourTimeIntervalsFirstWithoutDuplicates() {
        val frames = listOf(5, 1, 15, 60).map(Timeframe::ofMinutes)
        val preloads = historyPreloadSeries(listOf("@ES"), "MESZ6", Timeframe.M5, listOf(Timeframe.M1),
            listOf("MESZ6", "MNQZ6", "MESZ6"))
        assertEquals(frames.flatMap { listOf("MESZ6" to it, "MNQZ6" to it) }, preloads.take(8))
        assertEquals(preloads.size, preloads.distinct().size)
        assertTrue(preloads.contains("@ES" to Timeframe.M5))
    }

    @Test fun futuresDefaultsAreAddedOnlyForANewBrokerList() {
        val store = MemorySnapshotStore()
        val prefs = MarketWatchPreferences(store)
        prefs.initialize("tradovate-demo-1", listOf(spec), "@MES")
        assertEquals(setOf("@ES", "@NQ", "@CL", "@GC", "@MES", "@MNQ", "@MCL", "@MGC"), prefs.lists.value.getValue("tradovate-demo-1").toSet())
        prefs.update("tradovate-demo-1", listOf("@GC"))
        val restored = MarketWatchPreferences(store)
        restored.initialize("tradovate-demo-1", listOf(spec), "@MES")
        assertEquals(listOf("@GC"), restored.lists.value.getValue("tradovate-demo-1"))
    }

    @Test fun emptyStartupCatalogDoesNotPermanentlyInitializeAnEmptyList() {
        val prefs = MarketWatchPreferences(MemorySnapshotStore())
        prefs.initialize("demo", emptyList(), "@MES")
        assertNull(prefs.lists.value["demo"])
        prefs.initialize("demo", listOf(spec), "@MES")
        assertEquals(listOf("@MES"), prefs.lists.value["demo"])
    }
}
