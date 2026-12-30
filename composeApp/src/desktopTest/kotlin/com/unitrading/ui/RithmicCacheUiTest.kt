package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import com.unitrading.app.CandleCacheProvider
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.diagnostics.ApiBroker
import com.unitrading.broker.diagnostics.ApiSource
import com.unitrading.broker.diagnostics.RequestJournal
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class RithmicCacheUiTest {
    @Test fun desktopOpensRithmicBesideTradovate() = openFromSettings(ChartPlatform.DESKTOP, 1200, 890)
    @Test fun tabletOpensRithmicBesideTradovate() = openFromSettings(ChartPlatform.ANDROID, 1100, 900)
    @Test fun phoneOffersBothCacheLimits() = openFromSettings(ChartPlatform.ANDROID, 360, 640)

    private fun openFromSettings(platform: ChartPlatform, width: Int, height: Int) = runDesktopComposeUiTest(width = width, height = height) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        val settings = runtime.candleCacheSettings
        runBlocking {
            assertTrue(settings.setSize(12_000, CandleCacheProvider.TRADOVATE))
            assertTrue(settings.setSize(17_000, CandleCacheProvider.RITHMIC))
        }
        setContent {
            CompositionLocalProvider(LocalChartPlatform provides platform) { TradingScreen(runtime) }
        }
        if (width < 600) onNodeWithTag("nav-3").performClick() else {
            onNodeWithTag("open-settings").performClick()
            onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").performClick()
        }
        val tdv = onNodeWithTag("settings-candle-cache")
        val rim = onNodeWithTag("settings-candle-cache-RITHMIC")
        tdv.performScrollTo().assertTextContains("Tradovate").assertTextContains("12000", substring = true)
        rim.performScrollTo().assertTextContains("Rithmic").assertTextContains("17000", substring = true).performClick()
        onNodeWithTag("candle-cache-provider-RITHMIC").assertIsSelected()
        onNodeWithTag("candle-cache-count-input").assertTextContains("17000").performTextReplacement("18000")
        onNodeWithTag("candle-cache-count-save").performClick()
        waitUntil(timeoutMillis = 5_000) { settings.sizeFor(CandleCacheProvider.RITHMIC).value == 18_000 }
        onNodeWithTag("settings-editor-cancel").performClick()
        rim.performScrollTo().assertTextContains("18000", substring = true)
        tdv.performScrollTo().assertTextContains("12000", substring = true).performClick()
        onNodeWithTag("candle-cache-provider-TRADOVATE").assertIsSelected()
        onNodeWithTag("candle-cache-count-input").assertTextContains("12000")
    }

    @Test fun oneCacheEntrySwitchesProviderAndResetsSelectionsWithoutChangingTdv() = runDesktopComposeUiTest(width = 1200, height = 890) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP) { TradingScreen(runtime) }
        }
        val tdv = "candles-v1-v2-demo-shared-404d4553-5"
        val rim = "candles-v1-rithmic-v4-test-404d4553-5"
        val settings = runtime.candleCacheSettings
        val store = settings.cacheStore
        runBlocking {
            store.write(tdv, "TDV")
            store.write(rim, "Rithmic")
        }
        onNodeWithTag("open-settings").performClick()
        for (query in listOf("Rithmic 缓存", "Rithmic缓存", "rithmicK线缓存", "Tradovate缓存", "TDV缓存", "Rithmic cache")) {
            onNodeWithTag("settings-search").performTextReplacement(query)
            onNodeWithTag("settings-candle-cache-RITHMIC").assertIsDisplayed()
            onNodeWithTag("settings-candle-cache").assertIsDisplayed()
        }
        onNodeWithTag("settings-candle-cache").assertIsDisplayed().performClick()
        onNodeWithTag("candle-cache-provider-TRADOVATE").assertIsSelected()
        val symbol = onNodeWithTag("candle-cache-symbol-@MES")
        waitUntil(timeoutMillis = 5_000) { settings.usageFor(CandleCacheProvider.TRADOVATE).value.isNotEmpty() }
        symbol.performScrollTo().performClick()
        onNodeWithTag("candle-cache-delete").assertIsEnabled()
        val search = onNodeWithTag("candle-cache-search")
        search.performTextReplacement("MES")
        search.assertTextContains("MES")
        onNodeWithTag("candle-cache-provider-RITHMIC").performClick().assertIsSelected()
        waitUntil(timeoutMillis = 5_000) { settings.usageFor(CandleCacheProvider.RITHMIC).value.isNotEmpty() }
        onNodeWithTag("candle-cache-delete").assertIsNotEnabled()
        assertEquals("", search.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        onNodeWithTag("candle-cache-count-input").performTextReplacement("13000")
        onNodeWithTag("candle-cache-count-save").performClick()
        waitUntil(timeoutMillis = 5_000) { settings.sizeFor(CandleCacheProvider.RITHMIC).value == 13_000 }
        assertEquals(10_000, settings.size.value)
        symbol.performScrollTo().performClick()
        onNodeWithTag("candle-cache-delete").performClick()
        onNodeWithText("清理 Rithmic 下 1 个品种的缓存？").assertIsDisplayed()
        onNodeWithTag("candle-cache-confirm-delete").performClick()
        waitUntil(timeoutMillis = 5_000) { settings.usageFor(CandleCacheProvider.RITHMIC).value.isEmpty() }
        runBlocking {
            assertNull(store.read(rim))
            assertEquals("TDV", store.read(tdv))
        }
        onNodeWithTag("candle-cache-provider-TRADOVATE").performClick()
        onNodeWithTag("candle-cache-count-input").assertTextContains("10000")
    }

    @Test fun cacheHitsAreSummaryOnlyAndRealReplayCountsSurviveJournalEviction() {
        val folder = Files.createTempDirectory("chart-cache-export").toFile()
        try {
            val log = RequestJournal(1)
            log.rithmicChartLookup(hit = true, projected = true)
            log.rithmicChartLookup(hit = false, projected = false)
            assertEquals(0, log.snapshot().total)
            log.start(ApiBroker.RITHMIC, 1, "WS", "timeBarReplay", ApiSource.GAP, "M1/GAP", false)(0, "RESPONSE")
            log.start(ApiBroker.RITHMIC, 1, "WS", "tickBarReplay", ApiSource.HISTORY, "RANGE/HISTORY", false)(0, "RESPONSE")
            val file = folder.resolve("requests.zip")
            assertEquals(1, exportApiLog(file, log.snapshot()))
            ZipFile(file).use { zip ->
                assertEquals(4, zip.size())
                val readme = zip.getInputStream(zip.getEntry("README.txt")).bufferedReader().use { it.readText() }
                assertContains(readme, "lookups=2 hits=1 hit_rate=50% projections=1")
                assertContains(readme, "history_requests=2 gap_requests=1")
            }
        } finally { folder.deleteRecursively() }
    }
}
