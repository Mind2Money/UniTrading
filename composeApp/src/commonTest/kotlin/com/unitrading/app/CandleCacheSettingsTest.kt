package com.unitrading.app

import com.unitrading.broker.CandleCacheStore
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class CandleCacheSettingsTest {
    @Test fun clearingOneProviderDoesNotDeleteOrFenceTheOtherProvider() = runTest {
        val disk = MemorySnapshotStore()
        val settings = CandleCacheSettings(disk, 10_000, 100_000)
        val old = settings.cacheStore.newSession()
        val rim = "candles-v1-rithmic-v4-rithmic-paper-shared-404d4553-5"
        val tdv = "candles-v1-v2-demo-shared-404d4553-5"
        val rimRange = "range-candles-v1-rithmic-shared-404d4553-8"
        val tdvRange = "range-candles-v1-tradovate-demo-shared-404d4553-8"
        listOf(rim, tdv, rimRange, tdvRange).forEach { old.write(it, "old") }
        assertTrue(settings.clear(setOf("@MES"), CandleCacheProvider.RITHMIC))
        assertNull(disk.read(rim)); assertNull(disk.read(rimRange))
        assertEquals("old", disk.read(tdv)); assertEquals("old", disk.read(tdvRange))
        old.write(rim, "late"); old.write(tdv, "still current")
        assertNull(disk.read(rim)); assertEquals("still current", disk.read(tdv))
        val fresh = old.newSession()
        fresh.write(rim, "fresh")
        assertTrue(settings.clear(null, CandleCacheProvider.TRADOVATE))
        assertEquals("fresh", disk.read(rim)); assertNull(disk.read(tdv)); assertNull(disk.read(tdvRange))
        assertTrue(settings.setSize(100_000)); assertFalse(settings.setSize(100_001)); assertFalse(settings.setSize(9_999))
    }
    @Test fun deletingWhileChartIsOpenDoesNotAllowOldConnectionToRestoreIt() = runTest {
        val disk = MemorySnapshotStore()
        val settings = CandleCacheSettings(disk, 10_000)
        val old = CrossAccountCandleCacheStore(settings.cacheStore.newSession(), "demo-1", "demo-shared")
        val accountKey = "candles-v1-v2-demo-1-404d4553-1"
        val sharedKey = "candles-v1-v2-demo-shared-404d4553-1"
        old.write(accountKey, "old chart")
        assertTrue(settings.clear(setOf("@MES")))
        // Disconnect and delayed chart saves are both allowed to complete after deletion.
        old.update(accountKey) { "old chart" }
        assertNull(disk.read(sharedKey))
        val fresh = old.newSession()
        fresh.write(accountKey, "reloaded chart")
        old.write(accountKey, "old chart again")
        assertEquals("reloaded chart", disk.read(sharedKey))
    }

    @Test fun resetFencesAllOldProvidersAndRangeButLeavesOtherSymbolsWritable() = runTest {
        val disk = MemorySnapshotStore()
        val settings = CandleCacheSettings(disk, 10_000)
        val rim = CrossAccountCandleCacheStore(settings.cacheStore.newSession(), "rim-one", "rim-shared")
        val tdv = CrossAccountCandleCacheStore(settings.cacheStore.newSession(), "demo-1", "demo-shared")
        val mes = "candles-v1-rim-one-404d4553-60"
        val range = "range-candles-v1-demo-1-404d4553-8"
        val mnq = "candles-v1-demo-1-404d4e51-5"
        rim.write(mes, "bad hour")
        tdv.write(range, "bad range")
        tdv.write(mnq, "keep")
        assertTrue(settings.clear(setOf("@MES")))
        rim.write(mes, "late hour")
        tdv.update(range) { "late range" }
        tdv.write(mnq, "other update")
        assertNull(disk.read("candles-v1-rim-shared-404d4553-60"))
        assertNull(disk.read("range-candles-v1-demo-shared-404d4553-8"))
        assertEquals("other update", disk.read("candles-v1-demo-shared-404d4e51-5"))
        val fresh = rim.newSession()
        fresh.write(mes, "broker history")
        assertEquals("broker history", disk.read("candles-v1-rim-shared-404d4553-60"))
        assertTrue(settings.clear(null))
        fresh.write(mes, "late history")
        tdv.write(mnq, "late other")
        assertTrue(disk.keys().isEmpty())
        tdv.newSession().write(mnq, "fresh other")
        assertEquals("fresh other", disk.read("candles-v1-demo-shared-404d4e51-5"))
    }

    @Test fun limitsPersistAndCannotGoBelowDeviceMinimum() = runTest {
        val store = MemorySnapshotStore()
        val settings = CandleCacheSettings(store, 50_000)
        assertEquals(50_000, settings.size.value)
        assertFalse(settings.setSize(49_999))
        assertFalse(settings.setSize(100_001))
        assertTrue(settings.setSize(75_000))
        assertEquals(75_000, CandleCacheSettings(store, 50_000).size.value)
        val mobile = CandleCacheSettings(MemorySnapshotStore(), 10_000)
        assertEquals(10_000, mobile.size.value)
        assertFalse(mobile.setSize(50_001))
        store.write(CandleCacheSettings.KEY, "10000")
        assertEquals(50_000, CandleCacheSettings(store, 50_000).size.value)
    }

    @Test fun selectedDeletionSpansPeriodsAndSessionsButLeavesOtherData() = runTest {
        val store = MemorySnapshotStore()
        val mes = "404d4553"
        val es = "404553"
        val keys = listOf("candles-v1-v2-demo-shared-$mes-1", "candles-v1-rth-demo-shared-$mes-5",
            "candles-v1-v2-demo-shared-$es-1", "range-candles-v1-tradovate-demo-shared-$mes-8")
        keys.forEach { store.write(it, "data") }
        store.write("account-data", "keep")
        val settings = CandleCacheSettings(store, 10_000)
        settings.refresh()
        assertEquals(mapOf("@ES" to 4L, "@MES" to 12L), settings.usage.value)
        assertTrue(settings.clear(setOf("@MES")))
        assertNull(store.read(keys[0])); assertNull(store.read(keys[1])); assertNull(store.read(keys[3]))
        assertEquals("data", store.read(keys[2])); assertEquals("keep", store.read("account-data"))
        assertTrue(settings.clear(null))
        assertNull(store.read(keys[2])); assertEquals("keep", store.read("account-data"))
    }

    @Test fun continuousOnlyDeletionCountsUsageAndRejectsOldWritesWithoutDeletingDatedHistory() = runTest {
        val store = MemorySnapshotStore()
        val settings = CandleCacheSettings(store, 10_000)
        val old = CrossAccountCandleCacheStore(settings.cacheStore.newSession(), "demo-42", "demo-shared")
        val es = "native-continuous-v1-tradovate-demo-42-hash-index-45533121-60"
        val chunk = "native-continuous-v1-tradovate-demo-42-hash-block-aa-45533121-60"
        val nq = "native-continuous-v1-tradovate-demo-42-hash-index-4e513121-60"
        val raw = "candles-v1-native-dated-v2-tradovate-demo-42-L1-45535a36-60"
        listOf(es, chunk, nq, raw).forEach { old.write(it, "data") }
        settings.refresh(CandleCacheProvider.TRADOVATE)
        assertEquals(mapOf("ES1!" to 8L, "ESZ6" to 4L, "NQ1!" to 4L), settings.usage.value)
        assertTrue(settings.clearContinuous(setOf("ES1!")))
        old.update(es) { "stale index" }
        old.write(chunk, "stale block")
        assertNull(store.read(es))
        assertNull(store.read(chunk))
        assertEquals("data", store.read(raw))
        assertEquals("data", store.read(nq))
        val fresh = old.newSession()
        fresh.write(es, "new index")
        old.delete(es)
        assertEquals("new index", store.read(es))
        assertTrue(settings.clear(setOf("ESZ6"), CandleCacheProvider.TRADOVATE))
        assertNull(store.read(raw))
        assertNotNull(store.read(nq))
    }

    @Test fun accountMigrationSharesCandlesButKeepsOtherStatePrivate() = runTest {
        class Store : CandleCacheStore {
            val values = mutableMapOf<String, String>()
            override suspend fun read(key: String) = values[key]
            override suspend fun write(key: String, value: String) { values[key] = value }
        }
        val base = Store()
        val first = CrossAccountCandleCacheStore(base, "demo-1", "demo-shared")
        val second = CrossAccountCandleCacheStore(base, "demo-2", "demo-shared")
        val a = "candles-v1-v2-demo-1-404d4553-1"
        val b = "candles-v1-v2-demo-2-404d4553-1"
        base.write(a, "legacy candles")
        assertEquals("legacy candles", first.read(a))
        assertEquals("legacy candles", second.read(b))
        first.write("range-candles-v1-tradovate-demo-1-404d4553-8", "range candles")
        assertEquals("range candles", second.read("range-candles-v1-tradovate-demo-2-404d4553-8"))
        first.write("daily-match-demo-1", "account one")
        assertNull(second.read("daily-match-demo-2"))
    }
}
