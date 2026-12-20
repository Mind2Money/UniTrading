package com.unitrading.ui

import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class CapacityPersistenceTest {
    private val key = OrderCapacityCache.key("tradovate-demo-test","fake","MESZ6",Side.BUY)

    @Test fun cancelledOlderWriteCannotOverwriteNewerValue() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val memory = MemorySnapshotStore()
        var writes = 0
        val store = object: SnapshotStore by memory {
            override fun write(key: String, value: String) {
                if (++writes == 1) {
                    started.complete(Unit)
                    check(release.await(10,TimeUnit.SECONDS)) // deadlock watchdog, no timed progress
                }
                memory.write(key, value)
            }
        }
        val cache = OrderCapacityCache(store)
        val old = launch { cache.put(key, CachedCapacity(500)) }
        started.await()
        val latest = async { cache.put(key, CachedCapacity(300)) }
        try {
            old.cancel()
            runCurrent()
            assertFalse(latest.isCompleted)
            assertTrue(cache.entries.value.isEmpty())
            assertTrue(OrderCapacityCache(memory).entries.value.isEmpty())
            assertEquals(1, writes)
        } finally { release.countDown() }
        old.join()
        assertTrue(latest.await())
        assertEquals(2, writes)
        assertEquals(CachedCapacity(300), cache.entries.value[key])
        assertEquals(CachedCapacity(300), OrderCapacityCache(memory).entries.value[key])
    }

    @Test fun failedWriteIsVisibleAndAnUnchangedResultRepairsIt() = runTest {
        val memory = MemorySnapshotStore()
        var writes = 0
        val cache = OrderCapacityCache(object: SnapshotStore by memory {
            override fun write(key: String, value: String) {
                if (++writes == 1) throw java.io.IOException("mock")
                memory.write(key, value)
            }
        })
        val value = CachedCapacity(0,"mock lock")
        assertFalse(cache.put(key, value))
        assertEquals(value, cache.entries.value[key])
        assertTrue(OrderCapacityCache(memory).entries.value.isEmpty())
        assertTrue(cache.put(key, value))
        assertEquals(value, OrderCapacityCache(memory).entries.value[key])
        assertTrue(cache.put(key, value))
        assertEquals(2, writes)
    }

    @Test fun historicalZeroCannotControlTheSliderOrOverridePreview() {
        val reference = QuantityCapacityState(0,"history",referenceOnly = true)
        val order = OrderRequest("MESZ6",Side.SELL,OrderKind.MARKET,100)
        assertNull(reference.checkedMaximum)
        assertNull(reference.copy(maximum = 50000).forOrder(order))
        assertTrue(OrderPreview(100).withCapacity(order, reference).valid)
        assertFalse(OrderPreview(100,errors=listOf("risk")).withCapacity(order,reference).valid)
        assertFalse(OrderPreview(100).withCapacity(order, QuantityCapacityState(0)).valid)
    }
}
