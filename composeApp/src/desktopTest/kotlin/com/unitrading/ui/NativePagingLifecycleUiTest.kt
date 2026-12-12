package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.NATIVE_CHART_PAGING_DIAGNOSTICS
import com.unitrading.app.SnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*
import kotlin.time.Instant

class NativePagingLifecycleUiTest {
    @get:Rule val compose = createComposeRule()

    private class Call(val symbol: String, val from: Long, val until: Long) {
        val result = CompletableDeferred<HistoricalRangeResult>()
        val cancelled = CompletableDeferred<Unit>()
    }

    private class Store : SnapshotStore {
        private val values = ConcurrentHashMap<String, String>()
        override fun read(key: String) = values[key]
        override fun write(key: String, value: String) { values[key] = value }
    }

    private fun at(date: String) = Instant.parse(date + "T13:00:00Z").toEpochMilliseconds()
    private fun bars(symbolStart: Long, close: Long) = (0L..3L).map {
        Candle(symbolStart + it * Timeframe.H1.millis, close, close, close, close, 100)
    }

    @Test fun unadjustedPagingSurvivesHistoryPublicationsInTradingScreen() =
        verifyPaging("MES1!", NativeFuturesMode.UNADJUSTED)

    @Test fun backAdjustedPagingSurvivesHistoryPublicationsInTradingScreen() =
        verifyPaging("MES1!", NativeFuturesMode.BACK_ADJUSTED)

    private fun verifyPaging(symbol: String, mode: NativeFuturesMode) {
        val newSymbol = "NQ1!"
        val demo = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
        val store = Store()
        val pending = CopyOnWriteArrayList<Call>()
        val chosen = listOf(symbol, newSymbol)
        val recentStart = at("2026-08-14")
        val original = NativeHistoryVersion(symbol, 1, 1, mode, true, ledgerRevision = 1, coverageStart = recentStart)
        val second = original.copy(seriesId = newSymbol)
        val initialPrice = 5_500_000_000L
        val rebasedPrice = initialPrice + 25_000_000L
        val replacementPrice = 22_000_000_000L
        var version = original
        var snapshot = NativeChartSnapshot(original, bars(recentStart, initialPrice))
        val broker = object : BrokerPlugin by demo, NativeContinuousMarket {
            override val catalog = MutableStateFlow(BrokerCatalog(chosen.map { demo.instruments.first().copy(symbol = it, name = it) }, demo.accounts))
            override val instruments get() = catalog.value.instruments
            override val market = MutableStateFlow(demo.market.value)
            override fun configureNativeFutures(mode: NativeFuturesMode, demoOrders: Boolean) {}
            override fun nativeStatus(symbol: String) = NativeContinuousStatus(1, NativeRollPhase.ACTIVE,
                backAdjusted = mode == NativeFuturesMode.BACK_ADJUSTED)
            override fun nativeHistoryVersion(symbol: String) = if (symbol == newSymbol) second else version
            override fun nativeChartSnapshot(symbol: String, frame: Timeframe, mode: NativeFuturesMode) =
                if (symbol == newSymbol) NativeChartSnapshot(second, bars(recentStart, replacementPrice)) else snapshot
            override suspend fun historicalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long): HistoricalRangeResult {
                assertEquals(Timeframe.H1, timeframe)
                val call = Call(symbol, startMs, endMs)
                pending.add(call)
                try { return call.result.await() }
                finally { if (!call.result.isCompleted) call.cancelled.complete(Unit) }
            }
        }
        val runtime = TradingRuntime(store, listOf(broker)).apply { paused.value = true }
        runtime.marketWatch.update(broker.descriptor.id, chosen)
        runBlocking {
            runtime.chartPreferences.setLastChart(broker.descriptor.id, symbol, Timeframe.H1)
            runtime.chartPreferences.setNativeFuturesMode(mode)
        }
        compose.setContent {
            CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP, LocalDensity provides Density(.7f)) {
                Box(Modifier.requiredSize(1500.dp, 880.dp)) { TradingScreen(runtime) }
            }
        }
        fun state() = compose.onNodeWithTag("trading-chart").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            .split(';').associate { it.substringBefore(':') to it.substringAfter(':') }
        fun checkChart(first: Long, close: Long) {
            compose.waitForIdle()
            val chart = state()
            assertEquals(first.toString(), chart["historyFirst"])
            assertEquals(close.toString(), chart["historyFirstClose"])
            assertEquals(close.toString(), chart["historyLastClose"])
        }
        fun publish(latest: NativeHistoryVersion, recentReady: Boolean, close: Long) = compose.runOnIdle {
            version = latest
            snapshot = NativeChartSnapshot(latest.copy(ready = recentReady), if (recentReady) bars(recentStart, close) else emptyList(),
                if (recentReady) null else "重新核实实际月份")
            broker.market.value = broker.market.value.let { it.copy(revision = it.revision + 1) }
        }
        fun panAndGet(index: Int): Call {
            val chart = compose.onNodeWithTag("trading-chart")
            val size = chart.fetchSemanticsNode().size
            repeat(20) {
                if (pending.size > index) return pending[index].also { assertEquals(symbol, it.symbol) }
                chart.performMouseInput {
                    moveTo(Offset(size.width * .18f, size.height * .38f))
                    press()
                    repeat(6) { moveBy(Offset(size.width * .09f, 0f)) }
                    release()
                }
                compose.waitForIdle()
            }
            error("The chart did not request page ${index + 1}; state=${state()}")
        }
        fun reply(call: Call, rows: List<Candle>, tagged: NativeHistoryVersion) {
            assertTrue(rows.all { it.timeMs in call.from until call.until })
            call.result.complete(HistoricalRangeResult(rows, status = HistoricalRangeStatus.COMPLETE, nativeVersion = tagged))
        }
        fun logs() = store.read(NATIVE_CHART_PAGING_DIAGNOSTICS)?.let { Json.parseToJsonElement(it).jsonArray.map { event -> event.jsonObject } }.orEmpty()
        fun JsonObject.field(key: String) = get(key)?.jsonPrimitive?.contentOrNull

        checkChart(recentStart, initialPrice)
        val first = panAndGet(0)
        assertEquals(recentStart, first.until)
        val august = at("2026-08-13")
        val expanded = original.copy(historyRevision = 2, ledgerRevision = 2, coverageStart = at("2026-06-15"))
        publish(expanded, recentReady = false, initialPrice)
        checkChart(recentStart, initialPrice)
        compose.onNodeWithText("重新核实实际月份").assertDoesNotExist()
        assertFalse(first.cancelled.isCompleted)
        reply(first, bars(august, initialPrice), expanded)
        compose.waitUntil(5_000) { logs().any { it.field("event") == "returned" } }
        checkChart(recentStart, initialPrice)
        publish(expanded, recentReady = true, initialPrice)
        checkChart(august, initialPrice)

        val june = at("2026-06-15")
        val stale = panAndGet(1)
        val rebase = expanded.copy(rollGeneration = 2, historyRevision = 3, ledgerRevision = 3)
        val currentPrice = if (mode == NativeFuturesMode.BACK_ADJUSTED) rebasedPrice else initialPrice
        publish(rebase, recentReady = false, currentPrice)
        checkChart(august, initialPrice)
        assertFalse(stale.cancelled.isCompleted)
        reply(stale, bars(june, initialPrice), expanded)
        compose.waitUntil(5_000) { pending.size == 3 }
        val retry = pending[2]
        assertEquals(stale.from, retry.from)
        assertEquals(recentStart, retry.until)
        reply(retry, bars(june, currentPrice) + bars(august, currentPrice), rebase)
        checkChart(august, initialPrice)
        publish(rebase, recentReady = true, currentPrice)
        checkChart(june, currentPrice)

        val march = at("2026-03-09")
        reply(panAndGet(3), bars(march, currentPrice), rebase)
        checkChart(march, currentPrice)
        val november = at("2025-11-10")
        reply(panAndGet(4), bars(november, currentPrice), rebase)
        checkChart(november, currentPrice)

        val abandoned = panAndGet(5)
        val next = compose.onNodeWithTag("symbol-$newSymbol")
        if (!next.isDisplayed()) compose.onNodeWithTag("nav-0").performClick()
        next.performClick()
        compose.waitUntil(5_000) { abandoned.cancelled.isCompleted }
        checkChart(recentStart, replacementPrice)
        compose.waitUntil(5_000) { logs().any { it.field("event") == "cancelled" } }
        val events = logs().filter { it.field("chartIdentity")?.contains("/$symbol/") == true }
        val committed = events.filter { it.field("event") == "committed" }
        assertEquals(4, committed.size)
        assertEquals("1", committed.first().field("historyRevisionBefore"))
        assertEquals("2", committed.first().field("historyRevisionAfter"))
        assertEquals("1", committed.first().field("ledgerRevisionBefore"))
        assertEquals("2", committed.first().field("ledgerRevisionAfter"))
        assertEquals(august.toString(), committed.first().field("earliestDisplayedAfter"))
        assertEquals(november.toString(), committed.last().field("earliestDisplayedAfter"))
        assertTrue(committed.all { it.field("committedBars")!!.toInt() > 0 })
        assertEquals(1, events.map { it.field("loaderId") }.distinct().size)
        assertEquals(1, events.count { it.field("loaderCreated") == "true" })
        assertEquals(1, events.count { it.field("loaderDisposed") == "true" })
        assertEquals("chart_identity_changed", events.single { it.field("event") == "cancelled" }.field("cancellationReason"))
        val returning = compose.onNodeWithTag("symbol-$symbol")
        if (!returning.isDisplayed()) compose.onNodeWithTag("nav-0").performClick()
        returning.performClick()
        checkChart(november, currentPrice)
        assertEquals(6, pending.size, "switching back must not request any already retained historical page")
        assertTrue(logs().none { it.field("event") == "loaderDisposed" && it.field("reason") == "history_coverage_changed" })
        println("OFFLINE_CHART_PAGING $symbol $mode " + JsonArray(events))
    }
}
