package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.app.historyPreloadSeries
import com.unitrading.app.ChartSession
import com.unitrading.broker.BrokerCatalog
import com.unitrading.broker.Candle
import com.unitrading.broker.RangeSeries
import com.unitrading.broker.RegularChartHistory
import com.unitrading.chart.PriceAxisSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicLong
import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.Timeframe
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MarketWatchLifecycleTest {
    @get:Rule val compose = createComposeRule()

    @Test fun savedQuotesLoadOnStartupAndSurviveMobileNavigationUntilScreenCloses() {
        val demo = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
        val subscriptions = mutableListOf<Set<String>>()
        var focused: String? = null
        var firstFocus: String? = null
        val plugin = object : BrokerPlugin by demo {
            override fun focusHistory(symbol: String, timeframe: Timeframe?, range: RangeSeries?) { focused = symbol }
            override fun watchQuotes(symbols: Set<String>) {
                if (subscriptions.isEmpty()) firstFocus = focused
                subscriptions += symbols.toSet()
            }
        }
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(plugin)).apply { paused.value = true }
        val saved = demo.instruments.take(2).map { it.symbol }
        runtime.marketWatch.update(plugin.descriptor.id, saved)
        val showing = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.75f)) {
                Box(Modifier.requiredSize(400.dp, 740.dp)) {
                    if (showing.value) TradingScreen(runtime)
                }
            }
        }

        // Startup opens the chart; restoring the list must not wait for a visit to Market.
        compose.onNodeWithTag("nav-1").assertIsSelected()
        compose.runOnIdle {
            assertEquals(saved.first(), firstFocus, "Focus must reach the broker before watch-list matching starts")
            assertEquals(listOf(saved.toSet()), subscriptions)
        }
        compose.onNodeWithTag("nav-0").performClick()
        compose.onNodeWithTag("market-quotes").assertIsDisplayed()
        compose.onNodeWithTag("nav-1").performClick()
        compose.onNodeWithTag("nav-4").performClick()
        compose.onNodeWithTag("account-tab-1").performClick()
        compose.onNodeWithTag("nav-0").performClick()
        compose.runOnIdle { assertEquals(listOf(saved.toSet()), subscriptions) }

        compose.onNodeWithTag("market-edit").performClick()
        compose.onNodeWithTag("market-remove-${saved.first()}").performClick()
        // The open chart still needs quotes for its symbol after removal from the watch list.
        compose.runOnIdle {
            assertEquals(listOf(saved.last()), runtime.marketWatch.lists.value[plugin.descriptor.id])
            assertTrue(subscriptions.all { it == saved.toSet() })
        }
        compose.onNodeWithTag("market-remove-${saved.last()}").performClick()
        compose.runOnIdle {
            assertEquals(emptyList(), runtime.marketWatch.lists.value[plugin.descriptor.id])
            assertEquals(setOf(saved.first()), subscriptions.last())
        }
        compose.runOnIdle { showing.value = false }
        compose.runOnIdle { assertEquals(emptySet(), subscriptions.last()) }
    }

    @Test fun regularChartOpensCachedTargetWhileItsMinuteFeedStaysShallow() {
        val demo = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
        val symbol = "@MES"
        val series = symbol to Timeframe.M5
        val instrument = demo.instruments.first().copy(symbol = symbol)
        val bars = listOf(Candle(1_700_000_040_000L, 10_000, 10_025, 9_975, 10_000))
        var requested = emptyList<Pair<String, Timeframe>>()
        var queued = emptyList<Pair<String, Timeframe>>()
        var physicalFeeds = emptyList<Pair<String, Timeframe>>()
        var deepHistory = emptySet<Pair<String, Timeframe>>()
        val broker = object : BrokerPlugin by demo, RegularChartHistory {
            override val catalog = MutableStateFlow(BrokerCatalog(listOf(instrument), demo.accounts))
            override val instruments get() = catalog.value.instruments
            override val regularHistory = MutableStateFlow(mapOf(series to bars))
            override fun watchRegularHistory(visible: List<Pair<String, Timeframe>>, prefetch: List<Pair<String, Timeframe>>) {
                requested = visible
                queued = prefetch
            }
            override fun watchAllWithExtendedHistory(series: List<Pair<String, Timeframe>>, extended: Set<Pair<String, Timeframe>>) {
                physicalFeeds = series
                deepHistory = extended
            }
            override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        }
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        runtime.marketWatch.update(broker.descriptor.id, listOf(symbol))
        runtime.chartPreferences.selectPriceAxis(PriceAxisSettings(chartOnly = true, fitAllBars = true))
        runBlocking {
            runtime.chartPreferences.setWorkspaces(broker.descriptor.id, mapOf(MAIN_CHART to ChartSplitLayout.TWO_COLUMNS.name),
                emptyMap(), listOf(Triple("split1", symbol, Timeframe.M5)), emptyMap(), emptySet(), MAIN_CHART, listOf(MAIN_CHART))
            runtime.chartPreferences.setChartSessionFor(MAIN_CHART, ChartSession.REGULAR)
        }
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f),
            LocalChartSessionClock provides { 1_700_000_040_000L }) { TradingScreen(runtime) } }
        compose.runOnIdle {
            assertEquals(listOf(series), requested)
            assertEquals(listOf(symbol to Timeframe.M1, series), physicalFeeds)
            assertTrue(deepHistory.isEmpty())
            assertTrue(series in queued)
        }
        val chart = compose.onNodeWithTag("trading-chart")
        assertTrue(chart.chartAxis(.6f).high >= bars.single().high)
        val revised = bars.single().copy(high = 20_000)
        compose.runOnIdle { broker.regularHistory.value = mapOf(series to listOf(revised)) }
        assertTrue(chart.chartAxis(.6f).high >= revised.high)
        compose.runOnIdle { runBlocking { runtime.chartPreferences.setChartSessionFor("main", ChartSession.ELECTRONIC) } }
        compose.runOnIdle {
            assertTrue(requested.isEmpty())
            assertEquals(listOf(series), physicalFeeds)
        }
        chart.assertDoesNotExist()
    }

    @Test fun inactiveTabRetainsRegularSessionHistoryAndItsMinuteFeed() {
        val demo = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
        val mes = demo.instruments[0]
        val mnq = demo.instruments[1]
        val regularSeries = mnq.symbol to Timeframe.M15
        var regularTargets = emptyList<Pair<String, Timeframe>>()
        var physicalFeeds = emptyList<Pair<String, Timeframe>>()
        val broker = object : BrokerPlugin by demo, RegularChartHistory {
            override val catalog = MutableStateFlow(BrokerCatalog(listOf(mes, mnq), demo.accounts))
            override val instruments get() = catalog.value.instruments
            override val regularHistory = MutableStateFlow(mapOf(regularSeries to listOf(Candle(1_700_000_040_000L, 10_000, 10_025, 9_975, 10_000))))
            override fun watchRegularHistory(visible: List<Pair<String, Timeframe>>, prefetch: List<Pair<String, Timeframe>>) { regularTargets = visible }
            override fun watchAllWithExtendedHistory(series: List<Pair<String, Timeframe>>, extended: Set<Pair<String, Timeframe>>) { physicalFeeds = series }
        }
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        runtime.marketWatch.update(broker.descriptor.id, listOf(mes.symbol, mnq.symbol))
        runBlocking {
            runtime.chartPreferences.setLastChart(broker.descriptor.id, mes.symbol, Timeframe.M5)
            runtime.chartPreferences.setExtraCharts(broker.descriptor.id, listOf(Triple("c1", mnq.symbol, Timeframe.M15)))
            runtime.chartPreferences.setChartSessionFor("c1", ChartSession.REGULAR)
        }
        val windows = FakePanelWindows()
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f), LocalChartSessionClock provides { 1_700_000_040_000L },
            LocalChartPlatform provides ChartPlatform.DESKTOP,
            LocalPanelWindowHost provides windows) { TradingScreen(runtime) } }
        compose.waitUntil(5_000) { regularSeries in regularTargets }
        compose.runOnIdle {
            assertEquals(listOf(regularSeries), regularTargets)
            assertTrue((mes.symbol to Timeframe.M5) in physicalFeeds)
            assertTrue((mnq.symbol to Timeframe.M1) in physicalFeeds)
        }
        compose.onNodeWithTag("workspace-tab-c1").performClick()
        compose.onNodeWithTag("workspace-tab-main").performClick()
        compose.runOnIdle { assertTrue(regularSeries in regularTargets) }
    }

    @Test fun openRegularSessionKeepsBothFeedsLiveAcrossSessionAndTabChanges() {
        val demo = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
        val mes = demo.instruments[0]
        val mnq = demo.instruments[1]
        val first = mes.symbol to Timeframe.M5
        val second = mnq.symbol to Timeframe.M15
        var regularTargets = emptyList<Pair<String, Timeframe>>()
        val feedChanges = mutableListOf<List<Pair<String, Timeframe>>>()
        val broker = object : BrokerPlugin by demo, RegularChartHistory {
            override val catalog = MutableStateFlow(BrokerCatalog(listOf(mes, mnq), demo.accounts))
            override val instruments get() = catalog.value.instruments
            override val regularHistory = MutableStateFlow(emptyMap<Pair<String, Timeframe>, List<Candle>>())
            override fun watchRegularHistory(visible: List<Pair<String, Timeframe>>, prefetch: List<Pair<String, Timeframe>>) { regularTargets = visible }
            override fun watchAllWithExtendedHistory(series: List<Pair<String, Timeframe>>, extended: Set<Pair<String, Timeframe>>) { feedChanges += series }
        }
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        runtime.marketWatch.update(broker.descriptor.id, listOf(mes.symbol, mnq.symbol))
        runBlocking {
            runtime.chartPreferences.setLastChart(broker.descriptor.id, mes.symbol, Timeframe.M5)
            runtime.chartPreferences.setExtraCharts(broker.descriptor.id, listOf(
                Triple("c1", mnq.symbol, Timeframe.M15), Triple("c2", mes.symbol, Timeframe.M5)))
            runtime.chartPreferences.setChartSessionFor("c1", ChartSession.REGULAR)
        }
        val windows = FakePanelWindows()
        val chartTime = AtomicLong(1_699_974_000_000L)
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f),
            LocalChartSessionClock provides { chartTime.get() }, LocalChartPlatform provides ChartPlatform.DESKTOP,
            LocalPanelWindowHost provides windows) { TradingScreen(runtime) } }
        compose.waitUntil(5_000) { regularTargets.toSet() == setOf(first, second) }
        compose.runOnIdle {
            assertEquals(listOf(first, mes.symbol to Timeframe.M1, second, mnq.symbol to Timeframe.M1), feedChanges.last())
        }
        val feedCount = feedChanges.size
        compose.runOnIdle { runBlocking { runtime.chartPreferences.setChartSessionFor("main", ChartSession.REGULAR) } }
        compose.runOnIdle { assertEquals(feedCount, feedChanges.size) }
        compose.runOnIdle { runBlocking { runtime.chartPreferences.setChartSessionFor("main", ChartSession.ELECTRONIC) } }
        compose.runOnIdle {
            assertEquals(feedCount, feedChanges.size)
            assertEquals(setOf(first, second), regularTargets.toSet())
        }
        compose.onNodeWithTag("workspace-tab-c1").performClick()
        compose.onNodeWithTag("workspace-tab-main").performClick()
        compose.runOnIdle {
            assertEquals(setOf(first, second), regularTargets.toSet())
            assertEquals(setOf(first, mes.symbol to Timeframe.M1, second, mnq.symbol to Timeframe.M1), feedChanges.last().toSet())
        }
        chartTime.set(1_700_000_040_000L)
        compose.mainClock.advanceTimeBy(15_000)
        compose.waitUntil(5_000) { regularTargets == listOf(second) }
        compose.runOnIdle { assertEquals(setOf(first, mnq.symbol to Timeframe.M1), feedChanges.last().toSet()) }
        chartTime.set(1_699_974_000_000L)
        compose.mainClock.advanceTimeBy(15_000)
        compose.waitUntil(5_000) { regularTargets.toSet() == setOf(first, second) }
        compose.runOnIdle { assertEquals(setOf(first, mes.symbol to Timeframe.M1, second, mnq.symbol to Timeframe.M1), feedChanges.last().toSet()) }
    }

    /** Opening a watch-list chart should find its history cached, so the broker is told what to read ahead. */
    @Test fun watchListHistoryIsReadAheadForStarredIntervalsUntilScreenCloses() {
        val demo = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
        val preloads = mutableListOf<List<Pair<String, Timeframe>>>()
        val plugin = object : BrokerPlugin by demo {
            override fun preloadHistory(series: List<Pair<String, Timeframe>>) { preloads += series }
        }
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(plugin)).apply { paused.value = true }
        val saved = demo.instruments.take(2).map { it.symbol }
        runtime.marketWatch.update(plugin.descriptor.id, saved)
        val showing = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.75f)) {
                Box(Modifier.requiredSize(400.dp, 740.dp)) {
                    if (showing.value) TradingScreen(runtime)
                }
            }
        }

        // The chart opens on the first symbol at five minutes, with the default starred intervals.
        val starred = Timeframe.defaultFavorites
        compose.runOnIdle { assertEquals(listOf(historyPreloadSeries(saved, saved.first(), Timeframe.M5, starred)), preloads) }
        assertEquals(saved.map { it to Timeframe.M5 }, preloads.single().take(2))

        compose.onNodeWithTag("nav-0").performClick()
        compose.onNodeWithTag("market-edit").performClick()
        compose.onNodeWithTag("market-remove-${saved.last()}").performClick()
        compose.runOnIdle { assertEquals(historyPreloadSeries(listOf(saved.first()), saved.first(), Timeframe.M5, starred), preloads.last()) }
        compose.runOnIdle { showing.value = false }
        compose.runOnIdle { assertEquals(emptyList(), preloads.last()) }
    }
}
