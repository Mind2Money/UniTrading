package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class RegularHistoryTest {
    @Test fun anUnjoinedRecentTailIsDisplayedButNeverReplacesTheOlderCheckpoint() = runTest {
        val store = Store()
        val at = Instant.parse("2026-07-17T14:00:00Z").toEpochMilliseconds()
        val key = "OTHER" to Timeframe.M1
        val old = listOf(candle("2026-07-10T13:30:00Z"))
        val cache = CandleCache(store, "rth-chi0830-1515-v1-test", 20)
        cache.write(key, old)
        val regular = RegularHistory(store, "test", 2, backgroundScope, { at }, cacheLimit = 20) { _, _, _, _ ->
            HistoricalRangeResult(listOf(candle("2026-07-17T13:30:00Z"), candle("2026-07-17T13:31:00Z")), cacheable = true)
        }
        regular.watch(listOf(key), emptyList()); runCurrent()
        assertEquals(2, regular.history.value[key]?.size)
        assertEquals(old, cache.read(key, at))
    }
    @Test fun clearingARegularSymbolDropsAllItsPeriodsBeforeRefetching() = runTest {
        val store = Store()
        val time = Instant.parse("2026-07-17T14:00:00Z").toEpochMilliseconds()
        var gate: CompletableDeferred<Unit>? = null
        val regular = RegularHistory(store, "test", 2, backgroundScope, { time }) { _, _, _, _ ->
            gate?.await()
            HistoricalRangeResult(listOf(candle("2026-07-17T13:30:00Z"), candle("2026-07-17T13:31:00Z")), cacheable = true)
        }
        val one = "MES" to Timeframe.M1
        val five = "MES" to Timeframe.M5
        val other = "MNQ" to Timeframe.M1
        regular.watch(listOf(one, five, other), emptyList()); runCurrent()
        assertTrue(regular.history.value[one].orEmpty().isNotEmpty())
        assertTrue(regular.history.value[five].orEmpty().isNotEmpty())
        val retained = regular.history.value[other]
        assertTrue(retained.orEmpty().isNotEmpty())
        store.values.keys.removeAll { "-4d4553-" in it }
        gate = CompletableDeferred()
        regular.clearHistory(setOf("MES"), store); runCurrent()
        assertTrue(regular.history.value[one].isNullOrEmpty())
        assertTrue(regular.history.value[five].isNullOrEmpty())
        assertEquals(retained, regular.history.value[other])
        gate.complete(Unit); runCurrent()
        assertTrue(regular.history.value[one].orEmpty().isNotEmpty())
        assertTrue(regular.history.value[five].orEmpty().isNotEmpty())
    }
    private class Store : CandleCacheStore {
        val values = mutableMapOf<String, String>()
        override suspend fun read(key: String) = values[key]
        override suspend fun write(key: String, value: String) { values[key] = value }
    }
    private fun candle(time: String, close: Long = 101) = Candle(Instant.parse(time).toEpochMilliseconds(), 100, 102, 99, close, 1)

    @Test fun cachesRegularSessionSeparatelyAndMergesLiveBars() = runTest {
        val store = Store()
        val regular = RegularHistory(store, "test", 2, backgroundScope,
            { Instant.parse("2026-07-17T14:00:00Z").toEpochMilliseconds() }) { _, source, _, _ ->
            assertEquals(Timeframe.M1, source)
            HistoricalRangeResult(listOf(candle("2026-07-17T13:29:00Z"), candle("2026-07-17T13:30:00Z"), candle("2026-07-17T13:31:00Z")), cacheable = true)
        }
        val key = "OTHER" to Timeframe.M1
        regular.watch(listOf(key), emptyList())
        runCurrent()
        assertEquals(listOf(candle("2026-07-17T13:30:00Z"), candle("2026-07-17T13:31:00Z")), regular.history.value[key])
        assertTrue(store.values.keys.single().contains("rth-chi0830-1515"))
        regular.sourceChanged(key, listOf(candle("2026-07-17T13:31:00Z", 102)))
        runCurrent()
        assertEquals(102L, regular.history.value[key]?.last()?.close)
    }

    @Test fun formingLiveBarIsNotStoredAsAVerifiedCheckpoint() = runTest {
        val store = Store()
        val gate = CompletableDeferred<Unit>()
        val at = Instant.parse("2026-07-17T13:31:30Z").toEpochMilliseconds()
        val regular = RegularHistory(store, "test", 1, backgroundScope, { at }) { _, _, _, _ ->
            gate.await()
            HistoricalRangeResult(listOf(candle("2026-07-17T13:30:00Z")), cacheable = true)
        }
        val key = "OTHER" to Timeframe.M1
        regular.watch(listOf(key), emptyList())
        runCurrent()
        val forming = candle("2026-07-17T13:31:00Z")
        regular.sourceChanged(key, listOf(forming))
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(forming), regular.history.value[key])
        val saved = CandleCache(store, "rth-chi0830-1515-v1-test", 1).read(key, at)
        assertEquals(listOf(candle("2026-07-17T13:30:00Z")), saved)
    }

    @Test fun unverifiedResponsesNeverOverwriteCache() = runTest {
        val store = Store()
        val regular = RegularHistory(store, "test", 2, backgroundScope,
            { Instant.parse("2026-07-17T14:00:00Z").toEpochMilliseconds() }) { _, _, _, _ ->
            HistoricalRangeResult(listOf(candle("2026-07-17T13:30:00Z")), cacheable = false)
        }
        regular.watch(listOf("OTHER" to Timeframe.M1), emptyList())
        runCurrent()
        assertTrue(store.values.isEmpty())
    }

    @Test fun losingVerifiedSourceHidesTheFormingRegularBar() = runTest {
        val at = Instant.parse("2026-07-17T13:31:30Z").toEpochMilliseconds()
        val gate = CompletableDeferred<Unit>()
        val regular = RegularHistory(Store(), "test", 5, backgroundScope, { at }) { _, _, _, _ ->
            gate.await()
            HistoricalRangeResult(emptyList(), cacheable = false)
        }
        val key = "OTHER" to Timeframe.M1
        regular.watch(listOf(key), emptyList()); runCurrent()
        regular.sourceChanged(key, listOf(candle("2026-07-17T13:31:00Z")))
        runCurrent()
        assertEquals(1, regular.history.value[key]?.size)
        regular.sourceChanged(key, emptyList(), allowForming = false)
        runCurrent()
        assertTrue(regular.history.value[key].isNullOrEmpty())
    }

    @Test fun delayedDisconnectDropsLiveOnlyRegularBarsAndReplaysTheirExtremes() = runTest {
        var at = Instant.parse("2026-07-17T13:31:30Z").toEpochMilliseconds()
        val gate = CompletableDeferred<Unit>()
        val repaired = candle("2026-07-17T13:31:00Z").copy(high = 110, low = 90)
        val store = Store()
        val regular = RegularHistory(store, "test", 2, backgroundScope, { at }) { _, _, _, _ ->
            gate.await()
            HistoricalRangeResult(listOf(repaired), cacheable = true)
        }
        val key = "OTHER" to Timeframe.M1
        regular.watch(listOf(key), emptyList()); runCurrent()
        regular.sourceChanged(key, listOf(candle("2026-07-17T13:31:00Z"))); runCurrent()
        assertEquals(102L, regular.history.value[key]?.last()?.high)
        at += 2 * 3_600_000L
        regular.connectionLost(); runCurrent()
        assertTrue(regular.history.value[key].isNullOrEmpty(), "wall time cannot certify a live-only bar")
        gate.complete(Unit)
        regular.reconnected(); runCurrent()
        assertEquals(repaired, regular.history.value[key]?.last())
        assertEquals(repaired, CandleCache(store, "rth-chi0830-1515-v1-test", 2).read(key, at).last())
    }
}
