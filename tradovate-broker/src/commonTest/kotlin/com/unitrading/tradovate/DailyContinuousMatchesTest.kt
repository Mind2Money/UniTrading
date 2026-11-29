package com.unitrading.tradovate

import kotlinx.coroutines.test.runTest
import kotlin.test.*

class DailyContinuousMatchesTest {
    private class Store : CandleCacheStore {
        var value: String? = null
        override suspend fun read(key: String) = value
        override suspend fun write(key: String, value: String) { this.value = value }
    }

    @Test fun matchingDayChangesAtBeijingEightAcrossSeasons() {
        assertEquals("2026-12-30", matchingDay(timestamp("2026-12-30T23:59:59Z")!!))
        assertEquals("2026-12-31", matchingDay(timestamp("2026-12-31T00:00:00Z")!!))
        assertEquals("2026-07-16", matchingDay(timestamp("2026-07-16T00:00:00Z")!!))
        assertEquals("2026-07-15", matchingDay(timestamp("2026-07-15T23:59:59Z")!!))
    }

    @Test fun restoredMappingIsScopedToProductDayAndExpiry() = runTest {
        val store = Store()
        val matches = DailyContinuousMatches(store, "test")
        matches.load()
        val now = timestamp("2026-12-30T21:00:00Z")!!
        val expiry = timestamp("2027-03-20T00:00:00Z")!!
        val record = DailyContinuousMatch(400, 200, "MESZ6", expiry, now)
        matches.put("@MES", record)
        matches.save(matches.snapshot())
        val restored = DailyContinuousMatches(store, "test")
        restored.load()
        assertEquals(record, restored.get("@MES", 400, now + 1000))
        assertNull(restored.get("@MES", 401, now + 1000))
        assertNull(restored.get("@MES", 400, timestamp("2026-12-31T00:00:00Z")!!))
        assertNull(restored.get("@MES", 400, now - 1))
        restored.remove("@MES")
        assertNull(restored.get("@MES", 400, now))
    }
}
