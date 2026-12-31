package com.unitrading.app

import com.unitrading.broker.Timeframe
import com.unitrading.chart.PriceAxisSettings
import com.unitrading.chart.PriceScaleMode
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.offsetAt
import kotlin.test.*

class ChartPreferencesTest {
    @Test fun orderFlowTabRestoresByWorkspaceAndDoesNotLeakIntoReusedIds() = runTest {
        val store = MemorySnapshotStore()
        val prefs = ChartPreferencesController(store)
        suspend fun save(order: List<String>, flow: Set<String>? = null) {
            assertTrue(prefs.setWorkspaces("test", emptyMap(), emptyMap(), emptyList(), emptyMap(), emptySet(),
                "main", order, orderFlow = flow))
        }
        fun restored() = ChartPreferencesController(store).preferences.value.orderFlowWorkspaces
        assertTrue(restored().isEmpty())
        save(listOf("main", "c1"), setOf("c1"))
        save(listOf("c1", "main"))
        assertEquals(setOf("c1"), restored())
        save(listOf("main"))
        save(listOf("main", "c1"))
        assertTrue(restored().isEmpty())
    }

    @Test fun omittedLegacyTimeIsOffWhileExplicitLayoutChoicesRoundTrip() = runTest {
        val store = MemorySnapshotStore()
        store.write("chart-v1", """{"workspaceSync":{"main":{},"extra":{"symbol":true,"crosshair":false}}}""")
        val prefs = ChartPreferencesController(store)
        val saved = prefs.preferences.value.workspaceSync
        assertEquals(ChartSyncSettings(crosshair = true, time = false), saved.getValue("main"))
        assertEquals(ChartSyncSettings(crosshair = false, symbol = true, time = false), saved.getValue("extra"))
        val chosen = saved + ("main" to ChartSyncSettings(time = true))
        assertTrue(prefs.setWorkspaces("test", emptyMap(), emptyMap(), emptyList(), emptyMap(), emptySet(),
            "main", listOf("main"), chosen))
        assertEquals(chosen, ChartPreferencesController(store).preferences.value.workspaceSync)
    }

    @Test fun rangePresetsAreStableAndCustomChoicesSurviveSwitchingAndRestart() = runTest {
        val store = MemorySnapshotStore()
        val controller = ChartPreferencesController(store)
        assertEquals(listOf(10, 50, 100, 200, 1000), ChartPreferences.RANGE_PRESETS)
        assertTrue(controller.preferences.value.customRangeTicks.isEmpty())
        for (tick in listOf(50, 8, 8, 4, 2000, 1000)) {
            assertTrue(controller.setRangeTicksFor(setOf("main"), tick, rememberChoice = true))
        }
        assertTrue(controller.setRangeTicksFor("main", null))
        val restored = ChartPreferencesController(store)
        assertEquals(listOf(4, 8, 2000), restored.preferences.value.customRangeTicks)
        assertTrue(restored.setRangeTicksFor("main", 8))
        assertTrue(restored.forgetCustomRange(8))
        assertEquals(8, restored.preferences.value.chartRangeTicks["main"])
        assertEquals(listOf(4, 2000), ChartPreferencesController(store).preferences.value.customRangeTicks)
    }

    @Test fun selectingRangeAtomicallyChangesOnlyThatChartToElectronicSession() = runTest {
        val backing = MemorySnapshotStore().apply {
            write("chart-v1", """{"chartSession":"REGULAR","chartSessions":{"c1":"REGULAR"}}""")
        }
        val writes = mutableListOf<String>()
        val store = object : SnapshotStore {
            override fun read(key: String): String? = backing.read(key)
            override fun write(key: String, value: String) { writes += value; backing.write(key, value) }
        }
        val controller = ChartPreferencesController(store)
        assertEquals(ChartSession.REGULAR, controller.preferences.value.sessionForChart("main"))

        assertTrue(controller.setRangeTicksFor("main", 100))
        assertEquals(1, writes.size, "Range and its session must be committed in one write")
        val saved = ChartPreferencesController(backing).preferences.value
        assertEquals(100, saved.chartRangeTicks["main"])
        assertEquals(ChartSession.ELECTRONIC, saved.sessionForChart("main"))
        assertEquals(ChartSession.REGULAR, saved.sessionForChart("c1"))
        assertEquals(ChartSession.REGULAR, saved.sessionForChart("other"))

        assertFalse(controller.setChartSessionFor("main", ChartSession.REGULAR))
        assertNotNull(controller.error.value)
        assertEquals(1, writes.size, "A rejected RTH selection must not write preferences")
        assertEquals(ChartSession.ELECTRONIC, controller.preferences.value.sessionForChart("main"))

        assertTrue(controller.setRangeTicksFor("main", null))
        assertEquals(ChartSession.ELECTRONIC, controller.preferences.value.sessionForChart("main"))
        assertTrue(controller.setChartSessionFor("main", ChartSession.REGULAR))
        assertEquals(ChartSession.REGULAR, ChartPreferencesController(backing).preferences.value.sessionForChart("main"))
    }

    @Test fun legacyRangeSessionsAreRepairedWithoutChangingOtherCharts() = runTest {
        val store = MemorySnapshotStore().apply {
            write("chart-v1", """{"chartSession":"REGULAR","chartRangeTicks":{"main":10,"c1":100},"chartSessions":{"c1":"REGULAR","split1":"REGULAR"}}""")
        }
        val controller = ChartPreferencesController(store)
        assertTrue(controller.enforceRangeSessions())
        val restored = ChartPreferencesController(store).preferences.value
        assertEquals(mapOf("main" to 10, "c1" to 100), restored.chartRangeTicks)
        assertEquals(ChartSession.ELECTRONIC, restored.sessionForChart("main"))
        assertEquals(ChartSession.ELECTRONIC, restored.sessionForChart("c1"))
        assertEquals(ChartSession.REGULAR, restored.sessionForChart("split1"))
        assertEquals(ChartSession.REGULAR, restored.sessionForChart("other"))
    }

    @Test fun inactiveRangeFromAnotherBrokerDoesNotBlockRegularTimeCharts() = runTest {
        val store = MemorySnapshotStore().apply {
            write("chart-v1", """{"chartRangeTicks":{"main":10}}""")
        }
        val controller = ChartPreferencesController(store)
        // A broker without Range support displays a time chart even if another broker saved a Range value.
        assertTrue(controller.setChartSessionFor("main", ChartSession.REGULAR, enforceRange = false))
        assertEquals(ChartSession.REGULAR, ChartPreferencesController(store).preferences.value.sessionForChart("main"))
        assertEquals(10, controller.preferences.value.chartRangeTicks["main"])

        // Restoring a broker that supports Range reconciles that saved chart before showing it.
        assertTrue(controller.enforceRangeSessions())
        assertEquals(ChartSession.ELECTRONIC, ChartPreferencesController(store).preferences.value.sessionForChart("main"))
    }

    @Test fun failedRangeSaveLeavesSessionAndRangeUnchanged() = runTest {
        val store = object : SnapshotStore {
            override fun read(key: String) = """{"chartSession":"REGULAR"}"""
            override fun write(key: String, value: String) { error("disk full") }
        }
        val controller = ChartPreferencesController(store)
        val before = controller.preferences.value
        assertFalse(controller.setRangeTicksFor("main", 10))
        assertEquals(before, controller.preferences.value)
        assertNotNull(controller.error.value)
    }

    @Test fun failedLegacyRangeRepairDoesNotPublishPartialSettings() = runTest {
        val store = object : SnapshotStore {
            override fun read(key: String) = """{"chartSession":"REGULAR","chartRangeTicks":{"main":10}}"""
            override fun write(key: String, value: String) { error("disk full") }
        }
        val controller = ChartPreferencesController(store)
        val before = controller.preferences.value
        assertFalse(controller.enforceRangeSessions())
        assertEquals(before, controller.preferences.value)
        assertNotNull(controller.error.value)
    }

    @Test fun concurrentRangeAndRegularSelectionCannotLeaveAnInvalidSession() = runTest {
        val controller = ChartPreferencesController(MemorySnapshotStore())
        val selectRange = async { controller.setRangeTicksFor("main", 10) }
        val selectRegular = async { controller.setChartSessionFor("main", ChartSession.REGULAR) }
        assertTrue(selectRange.await())
        selectRegular.await()
        assertEquals(10, controller.preferences.value.chartRangeTicks["main"])
        assertEquals(ChartSession.ELECTRONIC, controller.preferences.value.sessionForChart("main"))
    }

    @Test fun retiredRangeFavoritesDoNotResetSavedTimePreferences() = runTest {
        val store = MemorySnapshotStore().apply {
            write("chart-v1", """{"favoriteMinutes":[5,15],"favoriteRangeTicks":[10,8],"chartRangeTicks":{"main":4}}""")
        }
        val controller = ChartPreferencesController(store)
        assertTrue(controller.toggleFavorite(Timeframe.H1))
        val restored = ChartPreferencesController(store).preferences.value
        assertEquals(listOf(Timeframe.M5, Timeframe.M15, Timeframe.H1), restored.favorites)
        assertEquals(4, restored.chartRangeTicks["main"])
    }

    @Test fun allIntegerUtcOffsetsAreAvailableAndFixed() {
        val fixed = ChartTimeZone.entries.filter { it.fixedOffsetHours != null }
        assertEquals((-12..14).toList(), fixed.mapNotNull { it.fixedOffsetHours })
        val winter = kotlin.time.Instant.parse("2026-01-15T12:00:00Z")
        val summer = kotlin.time.Instant.parse("2026-07-15T12:00:00Z")
        for (zone in fixed) {
            val actual = kotlinx.datetime.TimeZone.of(zone.zoneId)
            assertEquals(zone.fixedOffsetHours!! * 3600, actual.offsetAt(winter).totalSeconds)
            assertEquals(zone.fixedOffsetHours!! * 3600, actual.offsetAt(summer).totalSeconds)
        }
        assertEquals("Asia/Shanghai", ChartTimeZone.SHANGHAI.zoneId)
        assertEquals("America/New_York", ChartTimeZone.NEW_YORK.zoneId)
    }
    @Test fun sessionsAreIndependentForEachChartAndSurviveRestart() = runTest {
        val store = MemorySnapshotStore().apply { write("chart-v1", """{"chartSession":"REGULAR"}""") }
        val controller = ChartPreferencesController(store)
        assertEquals(ChartSession.REGULAR, controller.preferences.value.sessionForChart("main"))
        assertTrue(controller.setChartSessionFor("main", ChartSession.ELECTRONIC))
        assertTrue(controller.setChartSessionFor("split1", ChartSession.REGULAR))
        assertTrue(controller.setChartSessionFor("c1", ChartSession.ELECTRONIC))
        val restored = ChartPreferencesController(store)
        assertEquals(ChartSession.ELECTRONIC, restored.preferences.value.sessionForChart("main"))
        assertEquals(ChartSession.REGULAR, restored.preferences.value.sessionForChart("split1"))
        assertEquals(ChartSession.ELECTRONIC, restored.preferences.value.sessionForChart("c1"))
        assertTrue(restored.clearChartSessions(setOf("c1", "c1s1")))
        assertEquals(ChartSession.REGULAR, ChartPreferencesController(store).preferences.value.sessionForChart("c1"))
        assertEquals(ChartSession.ELECTRONIC, ChartPreferencesController(store).preferences.value.sessionForChart("main"))
    }
    @Test fun chartZonePersistsAndDefaultsToShanghai() = runTest {
        val store = MemorySnapshotStore()
        val prefs = ChartPreferencesController(store)
        assertEquals(ChartTimeZone.SHANGHAI, prefs.preferences.value.chartTimeZone)
        assertTrue(prefs.setChartTimeZone(ChartTimeZone.NEW_YORK))
        assertEquals(ChartTimeZone.NEW_YORK, ChartPreferencesController(store).preferences.value.chartTimeZone)
    }

    @Test fun sessionPersistsAndDefaultsToElectronic() = runTest {
        val store = MemorySnapshotStore()
        val prefs = ChartPreferencesController(store)
        assertEquals(ChartSession.ELECTRONIC, prefs.preferences.value.chartSession)
        assertTrue(prefs.setChartSession(ChartSession.REGULAR))
        assertEquals(ChartSession.REGULAR, ChartPreferencesController(store).preferences.value.chartSession)
    }

    @Test fun watermarkVisibilityPersists() = runTest {
        val store = MemorySnapshotStore()
        val prefs = ChartPreferencesController(store)
        assertTrue(prefs.preferences.value.showChartWatermark)
        assertTrue(prefs.setChartWatermark(false))
        assertFalse(ChartPreferencesController(store).preferences.value.showChartWatermark)
    }

    @Test fun legendCollapseIsStoredIndependentlyForEachChart() = runTest {
        val store = MemorySnapshotStore()
        val settings = ChartPreferencesController(store)
        assertTrue(settings.setChartLegendCollapsed("main", true))
        assertTrue(settings.setChartLegendCollapsed("split1", false))
        assertTrue(settings.setChartIndicatorListCollapsed("main", false))
        assertTrue(settings.setChartIndicatorListCollapsed("split1", true))
        val restored = ChartPreferencesController(store).preferences.value
        assertEquals(true, restored.chartLegendCollapsed["main"])
        assertEquals(false, restored.chartLegendCollapsed["split1"])
        assertNull(restored.chartLegendCollapsed["c1"])
        assertEquals(mapOf("main" to false, "split1" to true), restored.chartIndicatorListCollapsed)
    }

    @Test fun axisSettingsAreImmediateAndPersistWithOlderChartPreferences() = runTest {
        val store = MemorySnapshotStore().apply { write("chart-v1", """{"favoriteMinutes":[5,15]}""") }
        val controller = ChartPreferencesController(store)
        assertEquals(PriceAxisSettings(), controller.priceAxis.value)
        val next = PriceAxisSettings(mode = PriceScaleMode.LOGARITHMIC, inverted = true, left = true, lockRatio = true, showCountdown = false)
        controller.selectPriceAxis(next)
        assertEquals(next, controller.priceAxis.value)
        assertTrue(controller.savePriceAxis())
        val reopened = ChartPreferencesController(store)
        assertEquals(next, reopened.priceAxis.value)
        assertEquals(listOf(Timeframe.M5, Timeframe.M15), reopened.preferences.value.favorites)
    }
    @Test fun oldLineFlagsMigrateToOneSourceAndTheChoicePersistsPerLayout() = runTest {
        val store = MemorySnapshotStore().apply {
            write("chart-v1", """{"priceAxis":{"showPriceLine":false,"showBidAsk":true,"inverted":true}}""")
        }
        val prefs = ChartPreferencesController(store)
        val before = prefs.priceAxis.value
        assertTrue(before.inverted)
        assertFalse(before.bidAskLines)
        val quotes = before.copy(bidAskLines = true)
        assertTrue(prefs.setLayoutAxis("c1", quotes))
        assertEquals(before, ChartPreferencesController(store).priceAxis.value)
        assertEquals(quotes, ChartPreferencesController(store).preferences.value.workspaceAxes["c1"])
        assertTrue(prefs.setLayoutAxis("main", quotes))
        assertEquals(quotes, ChartPreferencesController(store).priceAxis.value)
        assertTrue(prefs.setLayoutAxis("main", before))
        val reopened = ChartPreferencesController(store)
        assertEquals(before, reopened.priceAxis.value)
        assertEquals(quotes, reopened.preferences.value.workspaceAxes["c1"])
    }

    @Test fun applyingPriceSourceCopiesOnlyThatFieldToOpenLayoutsInOneWrite() = runTest {
        val store = MemorySnapshotStore()
        var fail = false
        val controller = ChartPreferencesController(object : SnapshotStore by store {
            override fun write(key: String, value: String) {
                if (fail) error("disk full")
                store.write(key, value)
            }
        })
        val main = PriceAxisSettings(left = true, inverted = true)
        val other = PriceAxisSettings(showLastPrice = false, mode = PriceScaleMode.LOGARITHMIC)
        val closed = PriceAxisSettings(chartOnly = true, lockRatio = true)
        assertTrue(controller.setLayoutAxis("main", main))
        assertTrue(controller.setLayoutAxis("c1", other.copy(bidAskLines = true)))
        assertTrue(controller.setLayoutAxis("c3", closed))
        val ids = setOf("main", "c1", "c2")
        val before = controller.preferences.value
        fail = true
        assertFalse(controller.applyPriceSourceToAll("c1", ids))
        assertEquals(before, controller.preferences.value)
        assertEquals(main, controller.priceAxis.value)
        assertEquals(before, ChartPreferencesController(store).preferences.value)
        fail = false
        assertTrue(controller.applyPriceSourceToAll("c1", ids))
        val after = ChartPreferencesController(store).preferences.value
        assertEquals(main.copy(bidAskLines = true), controller.priceAxis.value)
        assertEquals(controller.priceAxis.value, after.axisForLayout("main"))
        assertEquals(other.copy(bidAskLines = true), after.axisForLayout("c1"))
        assertTrue(after.axisForLayout("c2").bidAskLines)
        assertEquals(closed, after.axisForLayout("c3"))
        assertFalse(after.axisForLayout("c4").bidAskLines)
        assertTrue(controller.setLayoutAxis("c1", other))
        assertTrue(controller.preferences.value.axisForLayout("main").bidAskLines)
        assertTrue(controller.applyPriceSourceToAll("c1", ids))
        val off = ChartPreferencesController(store).preferences.value
        assertEquals(main, off.axisForLayout("main"))
        assertEquals(other, off.axisForLayout("c1"))
        assertFalse(off.axisForLayout("c2").bidAskLines)
        assertEquals(closed, off.axisForLayout("c3"))
    }

    @Test fun historyVisibilityChangesImmediatelyAndSurvivesRestart() = runTest {
        val store = MemorySnapshotStore()
        val controller = ChartPreferencesController(store)
        assertFalse(controller.historyVisible.value)
        controller.selectHistoryVisible(true)
        assertTrue(controller.saveHistoryVisibility())
        assertTrue(ChartPreferencesController(store).historyVisible.value)
        assertTrue(controller.historyVisible.value)
        controller.selectHistoryVisible(false)
        assertFalse(controller.historyVisible.value)
        assertTrue(controller.saveHistoryVisibility())
        assertFalse(ChartPreferencesController(store).historyVisible.value)
        controller.selectHistoryVisible(true)
        controller.selectHistoryVisible(false)
        assertTrue(controller.saveHistoryVisibility())
        assertFalse(ChartPreferencesController(store).historyVisible.value)
    }

    @Test fun insertingCustomFavoriteSortsSecondsMinutesAndHours() = runTest {
        val store = MemorySnapshotStore().apply { write("chart-v1", """{"favoriteSeconds":[3600,1,300,60]}""") }
        assertTrue(ChartPreferencesController(store).toggleFavorite(Timeframe.ofMinutes(3)))
        assertEquals(listOf(1, 60, 180, 300, 3600), ChartPreferencesController(store).preferences.value.favorites.map { it.seconds })
    }

    @Test fun favoritesReadByLengthWhileTheFileKeepsTheOrderTheyWereStarredIn() = runTest {
        val store = MemorySnapshotStore().apply { write("chart-v1", """{"favoriteSeconds":[3600,1,300,60]}""") }
        fun favorites() = ChartPreferencesController(store).preferences.value.favorites.map { it.seconds }
        fun saved() = store.read("chart-v1")!!.substringAfter("\"favoriteSeconds\":[").substringBefore("]")
        assertEquals(listOf(1, 60, 300, 3600), favorites())
        assertTrue(ChartPreferencesController(store).toggleFavorite(Timeframe.ofMinutes(3)))
        assertEquals("3600,1,300,60,180", saved(), "a new star is appended; the saved order is not rewritten by length")
        assertEquals(listOf(1, 60, 180, 300, 3600), favorites())
        assertTrue(ChartPreferencesController(store).toggleFavorite(Timeframe.ofSeconds(1)))
        assertEquals("3600,300,60,180", saved(), "taking a star away leaves the others where they were")
        assertEquals(listOf(60, 180, 300, 3600), favorites())
        // Minutes saved by an older version keep their order when they are first written again as seconds.
        store.write("chart-v1", """{"favoriteMinutes":[240,5]}""")
        assertTrue(ChartPreferencesController(store).toggleFavorite(Timeframe.M1))
        assertEquals("14400,300,60", saved())
        assertEquals(listOf(60, 300, 14_400), favorites())
        val given = ChartPreferences().withFavorites(listOf(Timeframe.ofMinutes(120), Timeframe.M1, Timeframe.ofSeconds(15)))
        assertEquals(listOf(7_200, 60, 15), given.favoriteSeconds, "a list is saved as it is given")
        assertEquals(listOf(15, 60, 7_200), given.favorites.map { it.seconds })
    }

    @Test fun indicatorPaneSizesPersistAndLegacyPreferencesUseDefaultSizes() = runTest {
        val store = MemorySnapshotStore().apply { write("chart-v1", """{"favoriteMinutes":[5,15]}""") }
        val controller = ChartPreferencesController(store)
        assertEquals(emptyMap(), controller.preferences.value.indicatorPaneFractions)
        assertTrue(controller.setIndicatorPaneFractions(mapOf("rsi" to .45f, "macd" to .15f)))
        assertEquals(mapOf("rsi" to .45f, "macd" to .15f), ChartPreferencesController(store).preferences.value.indicatorPaneFractions)
        assertEquals(listOf(Timeframe.M5, Timeframe.M15), controller.preferences.value.favorites)
        for (invalid in listOf(0f, -.1f, .76f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertFailsWith<IllegalArgumentException> { controller.setIndicatorPaneFractions(mapOf("rsi" to invalid)) }
        }
    }
    @Test fun lastChartSymbolPerBrokerAndIntervalPersistAcrossRestart() = runTest {
        val store = MemorySnapshotStore().apply { write("chart-v1", """{"favoriteMinutes":[5,15]}""") }
        val first = ChartPreferencesController(store)
        assertNull(first.preferences.value.lastTimeframe, "older files open with the default interval")
        assertTrue(first.setLastChart("tradovate-demo-1", "@GC", Timeframe.ofMinutes(60)))
        assertTrue(first.setLastChart("atlas-demo", "XAUUSD", Timeframe.M15))
        assertTrue(first.setLastChart("tradovate-demo-1", null, Timeframe.ofMinutes(240)), "a pending restore keeps the saved symbol")
        val reopened = ChartPreferencesController(store).preferences.value
        assertEquals(mapOf("tradovate-demo-1" to "@GC", "atlas-demo" to "XAUUSD"), reopened.lastSymbols)
        assertEquals(Timeframe.ofMinutes(240), reopened.lastTimeframe)
        assertEquals(listOf(Timeframe.M5, Timeframe.M15), reopened.favorites)
        assertFailsWith<IllegalArgumentException> { first.setLastChart("tradovate-demo-1", "", Timeframe.ofMinutes(60)) }
        assertFailsWith<IllegalArgumentException> { first.apply(ChartPreferences(lastTimeframeMinutes = 0)) }
        assertFailsWith<IllegalArgumentException> { first.apply(ChartPreferences(lastTimeframeSeconds = 0)) }
    }
    @Test fun chartWindowsPersistWithASymbolPerBrokerAndTheirInterval() = runTest {
        val store = MemorySnapshotStore().apply { write("chart-v1", """{"favoriteMinutes":[5,15],"lastSymbols":{"tradovate-demo-1":"@GC"},"lastTimeframeSeconds":300}""") }
        val first = ChartPreferencesController(store)
        assertTrue(first.preferences.value.extraCharts.isEmpty(), "a file from before chart windows opens with the main chart alone")
        assertTrue(first.setExtraCharts("tradovate-demo-1", listOf(Triple("c1", "@ES", Timeframe.ofSeconds(30)), Triple("c2", "@NQ", Timeframe.H1))))
        // The same windows at another broker show that broker's symbols; the first broker's are kept for when it is back.
        assertTrue(first.setExtraCharts("atlas-demo", listOf(Triple("c1", "XAUUSD", Timeframe.M15), Triple("c2", "EURUSD", Timeframe.H1))))
        val reopened = ChartPreferencesController(store).preferences.value
        assertEquals(listOf(
            SavedChart("c1", mapOf("tradovate-demo-1" to "@ES", "atlas-demo" to "XAUUSD"), 900),
            SavedChart("c2", mapOf("tradovate-demo-1" to "@NQ", "atlas-demo" to "EURUSD"), 3_600),
        ), reopened.extraCharts)
        assertEquals(mapOf("tradovate-demo-1" to "@GC"), reopened.lastSymbols, "the main chart's symbol is saved apart")
        assertEquals(Timeframe.M5, reopened.lastTimeframe)

        // A closed window is forgotten, with the symbols it showed anywhere.
        assertTrue(first.setExtraCharts("atlas-demo", listOf(Triple("c2", "EURUSD", Timeframe.H1))))
        assertEquals(listOf("c2"), ChartPreferencesController(store).preferences.value.extraCharts.map { it.id })
        val base = first.preferences.value
        val tooMany = (1..ChartPreferences.MAX_EXTRA_CHARTS + 1).map { SavedChart("c$it", mapOf("atlas-demo" to "EURUSD"), 60) }
        for (invalid in listOf(tooMany, listOf(SavedChart("c1", timeframeSeconds = 60), SavedChart("c1", timeframeSeconds = 300)), listOf(SavedChart("", timeframeSeconds = 60)),
            listOf(SavedChart("c1", timeframeSeconds = 0)), listOf(SavedChart("c1", mapOf("atlas-demo" to ""), 60)))) {
            assertFailsWith<IllegalArgumentException> { first.apply(base.copy(extraCharts = invalid)) }
        }
        store.write("chart-v1", """{"extraCharts":[{"id":"c1","timeframeSeconds":0}]}""")
        val broken = ChartPreferencesController(store)
        assertNotNull(broken.error.value)
        assertEquals(ChartPreferences(), broken.preferences.value)
    }

    @Test fun weeklyIntervalRestoresAcrossChartsAndDoesNotDuplicateLegacySevenDays() = runTest {
        val store = MemorySnapshotStore()
        val first = ChartPreferencesController(store)
        assertTrue(first.toggleFavorite(Timeframe.W1))
        assertTrue(first.addCustom(Timeframe.ofMinutes(10080)))
        assertTrue(first.setLastChart("tradovate-demo", "@MNQ", Timeframe.W1))
        assertTrue(first.setExtraCharts("rithmic-test", listOf(Triple("c1", "@NQ", Timeframe.W1))))
        val reopened = ChartPreferencesController(store).preferences.value
        assertEquals(Timeframe.W1, reopened.lastTimeframe)
        assertEquals(604800, reopened.extraCharts.single().timeframeSeconds)
        assertEquals(1, reopened.favorites.count { it == Timeframe.W1 })
        assertTrue(reopened.custom.isEmpty())
    }

    @Test fun favoritesAndCustomIntervalsPersistAcrossRestart() = runTest {
        val store = MemorySnapshotStore()
        val first = TradingRuntime(store)
        assertEquals(Timeframe.defaultFavorites, first.chartPreferences.preferences.value.favorites)
        assertTrue(first.chartPreferences.toggleFavorite(Timeframe.ofMinutes(240)))
        assertTrue(first.chartPreferences.toggleFavorite(Timeframe.M1))
        assertTrue(first.chartPreferences.addCustom(Timeframe.ofMinutes(7)))
        assertTrue(first.chartPreferences.addCustom(Timeframe.ofMinutes(7)), "re-adding is a no-op")
        assertTrue(first.chartPreferences.addCustom(Timeframe.M15), "presets are never duplicated as custom intervals")
        val reopened = TradingRuntime(store)
        assertEquals(listOf(5, 15, 60, 240).map(Timeframe::ofMinutes), reopened.chartPreferences.preferences.value.favorites)
        assertEquals(listOf(Timeframe.ofMinutes(7)), reopened.chartPreferences.preferences.value.custom)
    }
    @Test fun secondIntervalsAreSavedBesideMinuteOnesAndAFileFromBeforeThemStillLoads() = runTest {
        val store = MemorySnapshotStore().apply { write("chart-v1", """{"favoriteMinutes":[5,240],"customMinutes":[7],"lastTimeframeMinutes":240}""") }
        val first = ChartPreferencesController(store)
        assertEquals(listOf(Timeframe.M5, Timeframe.ofMinutes(240)), first.preferences.value.favorites, "minutes saved by an older version")
        assertEquals(listOf(Timeframe.ofMinutes(7)), first.preferences.value.custom)
        assertEquals(Timeframe.ofMinutes(240), first.preferences.value.lastTimeframe)
        assertTrue(first.toggleFavorite(Timeframe.ofSeconds(30)))
        assertTrue(first.addCustom(Timeframe.ofSeconds(45)))
        assertTrue(first.addCustom(Timeframe.ofSeconds(30)), "a preset is not added as a custom interval")
        assertTrue(first.setLastChart("atlas-demo", "EURUSD", Timeframe.ofSeconds(5)))
        val reopened = ChartPreferencesController(store).preferences.value
        assertEquals(listOf(Timeframe.ofSeconds(30), Timeframe.M5, Timeframe.ofMinutes(240)), reopened.favorites)
        assertEquals(listOf(Timeframe.ofMinutes(7), Timeframe.ofSeconds(45)), reopened.custom)
        assertEquals(Timeframe.ofSeconds(5), reopened.lastTimeframe)
        assertTrue(first.toggleFavorite(Timeframe.ofSeconds(30)))
        assertEquals(listOf(Timeframe.M5, Timeframe.ofMinutes(240)), ChartPreferencesController(store).preferences.value.favorites)
    }
    @Test fun legendFoldIsRememberedAcrossRestartAndOlderFilesStillLoad() = runTest {
        val store = MemorySnapshotStore()
        store.write("chart-v1", """{"favoriteMinutes":[5,15],"customMinutes":[]}""")
        val first = TradingRuntime(store)
        assertNull(first.chartPreferences.preferences.value.legendCollapsed, "a file saved before the legend was remembered keeps each layout's default")
        assertTrue(first.chartPreferences.setLegendCollapsed(true))
        val reopened = TradingRuntime(store).chartPreferences
        assertEquals(true, reopened.preferences.value.legendCollapsed)
        assertEquals(listOf(Timeframe.M5, Timeframe.M15), reopened.preferences.value.favorites)
        assertTrue(reopened.setLegendCollapsed(false))
        assertEquals(false, ChartPreferencesController(store).preferences.value.legendCollapsed)
    }
    @Test fun invalidOrCorruptPreferencesFallBackToDefaults() = runTest {
        val controller = ChartPreferencesController(object : SnapshotStore {
            override fun read(key: String) = "{bad"
            override fun write(key: String, value: String) { error("disk full") }
        })
        assertEquals(ChartPreferences(), controller.preferences.value)
        assertNotNull(controller.error.value)
        assertFailsWith<IllegalArgumentException> { controller.apply(ChartPreferences(favoriteMinutes = listOf(0))) }
        assertFailsWith<IllegalArgumentException> { controller.apply(ChartPreferences(favoriteMinutes = listOf(5, 5))) }
        assertFailsWith<IllegalArgumentException> { controller.apply(ChartPreferences(favoriteMinutes = listOf(Int.MAX_VALUE))) }
        assertFailsWith<IllegalArgumentException> { controller.apply(ChartPreferences(favoriteSeconds = listOf(30, 30))) }
        assertFailsWith<IllegalArgumentException> { controller.apply(ChartPreferences(customSeconds = listOf(Timeframe.MAX_SECONDS + 1))) }
        assertFalse(controller.addCustom(Timeframe.ofMinutes(7)))
        assertEquals(ChartPreferences(), controller.preferences.value)
    }
    @Test fun favoritesAreCappedAndPreferencesAreReadLazily() = runTest {
        val reads = mutableListOf<String>()
        val runtime = TradingRuntime(object : SnapshotStore {
            override fun read(key: String): String? { reads += key; return null }
            override fun write(key: String, value: String) {}
        })
        // Cache settings and theme are read at startup; the analytics cache is trimmed in the background.
        runtime.analyticsTrim.join()
        assertEquals(listOf("candle-cache-settings-v1", "theme-v1", "analytics-trades-v1", "analytics-history-v1"), reads)
        val controller = runtime.chartPreferences
        assertEquals(listOf("candle-cache-settings-v1", "theme-v1", "analytics-trades-v1", "analytics-history-v1", "chart-v1"), reads)
        for (minutes in listOf(2, 3, 10, 30, 45, 120, 180, 240)) assertTrue(controller.toggleFavorite(Timeframe.ofMinutes(minutes)))
        assertEquals(ChartPreferences.MAX_FAVORITES, controller.preferences.value.favorites.size)
        assertFalse(controller.toggleFavorite(Timeframe.ofMinutes(360)))
        assertNotNull(controller.error.value)
    }

    @Test fun quoteModeBelongsToOneCellUntilExplicitCopyAndSurvivesReopen() = runTest {
        val store = MemorySnapshotStore()
        val controller = ChartPreferencesController(store)
        val right = PriceAxisSettings(bidAskLines = true, inverted = true)
        assertTrue(controller.setLayoutAxis("split1", right))
        val saved = ChartPreferencesController(store).preferences.value
        assertFalse(saved.axisForLayout("main").bidAskLines)
        assertEquals(right, saved.axisForLayout("split1"))
        assertFalse(saved.axisForLayout("c1s1").bidAskLines)
        assertTrue(controller.applyPriceSourceToAll("split1", setOf("main", "split1", "c1s1", "order-flow")))
        val again = ChartPreferencesController(store)
        assertTrue(again.preferences.value.axisForLayout("main").bidAskLines)
        assertTrue(again.preferences.value.axisForLayout("c1s1").bidAskLines)
        assertTrue(again.preferences.value.axisForLayout("order-flow").bidAskLines)
        assertFalse(again.preferences.value.axisForLayout("c1").bidAskLines)
        assertTrue(again.setLayoutAxis("main", PriceAxisSettings()))
        assertEquals(right, again.preferences.value.axisForLayout("split1"))
    }
}
