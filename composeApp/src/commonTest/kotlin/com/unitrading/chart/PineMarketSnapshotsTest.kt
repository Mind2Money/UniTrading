package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import com.unitrading.chart.pine.PineBarSnapshot
import com.unitrading.chart.pine.PineChartContext
import com.unitrading.chart.pine.PineExecutionMetrics
import com.unitrading.chart.pine.pineSamePrefix
import com.unitrading.ui.PineWarmupCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PineMarketSnapshotsTest {
    private val bars = List(512) { i -> Candle(60_000L * i, 100, 101, 98, 99, i.toLong()) }

    private fun input(data: List<Candle>) = ChartPineInput(data, false, true, mapOf(Timeframe.M1 to bars),
        null, emptySet(), emptyMap(), emptyList(), mapOf(("NQ" to Timeframe.M1) to bars), emptyMap(),
        bars, null, emptySet(), PineChartContext.wholeFeed(data))

    @Test fun onePrefixScanSharedAcrossChartsAndSlices() {
        val cache = PineMarketSnapshots()
        val initial = cache.prepare(input(bars), null)
        var reads = 0
        val revised = object : AbstractList<Candle>() {
            override val size = bars.size
            override fun get(index: Int): Candle {
                reads++
                return if (index == lastIndex) bars[index].copy(close = 100) else bars[index]
            }
        }
        val incoming = input(revised)
        reads = 0 // PineChartContext reads the two chart endpoints. Measure only preparation and validation.
        val a = cache.prepare(incoming, initial)
        val b = cache.prepare(incoming, initial)
        assertSame(a.bars, b.bars)
        assertSame(a.feeds[Timeframe.M1], b.crossFeeds["NQ" to Timeframe.M1])
        assertEquals(0, reads)
        repeat(20) {
            assertTrue(pineSamePrefix(initial.bars, a.bars, bars.lastIndex))
            assertFalse(pineSamePrefix(initial.bars, b.bars, bars.size))
            assertTrue(pineSamePrefix(initial.bars.subList(100, 510), b.bars.subList(100, 510), 410))
            assertEquals(100, pineSampleOffset(b.bars.subList(100, 510), revised))
        }
        assertEquals(bars.size, reads)
    }

    @Test fun skippedRevisionsInteriorRepairAndUnorderedFeedsStayExact() {
        val first = PineBarSnapshot(bars)
        val correction = bars.toMutableList().apply { this[12] = this[12].copy(low = 95) }
        val second = PineBarSnapshot(correction, first)
        val third = PineBarSnapshot(correction + bars.last().copy(timeMs = 90_000_000), second)
        assertTrue(pineSamePrefix(first, second, 12))
        assertFalse(pineSamePrefix(first, second, 13))
        assertFalse(pineSamePrefix(first, third, 13))
        assertTrue(pineSamePrefix(first.subList(20, 510), second.subList(20, 510), 490))
        assertFalse(pineSamePrefix(first.subList(20, 510), second.subList(19, 509), 1))
        assertTrue(first.strictlyOrdered)
        assertFalse(PineBarSnapshot(bars + bars.last()).strictlyOrdered)
        assertNull(pineSampleOffset(first, bars.filterIndexed { i, _ -> i != 100 }))
        assertEquals(bars.hashCode(), first.hashCode())
    }

    @Test fun warmupJoinsReuseTimeAxesButNeverMixRevisionsOrLimits() = runTest {
        val cache = PineMarketSnapshots()
        val visible = bars.takeLast(10)
        val first = cache.prepare(input(visible), null)
        val joined = cache.history(first, 200)
        assertSame(joined, cache.history(cache.prepare(input(visible), null), 200))
        assertEquals(bars.takeLast(200), joined)
        assertEquals(-190, pineSampleOffset(joined, visible))
        assertEquals(-90, pineSampleOffset(joined.subList(100, 200), visible))
        assertEquals(100, cache.history(first, 100).size)
        val changed = visible.dropLast(1) + visible.last().copy(high = 105)
        val next = cache.history(cache.prepare(input(changed), first), 200)
        assertNotSame(joined, next)
        assertEquals(105L, next.last().high)
        assertEquals(101L, joined.last().high)
    }

    @Test fun concurrentWarmupCoalescesAndCancellationCanChangeOwner() = runTest {
        val cache = PineWarmupCache()
        val key = PineWarmupCache.Range("feed", "ES", Timeframe.M1, false, 0L, 90_000L)
        val release = CompletableDeferred<Unit>()
        var count = 0
        val pending = List(4) { async(start = CoroutineStart.UNDISPATCHED) {
            cache.loadOnce(key) { count++; release.await(); bars }
        } }
        release.complete(Unit)
        pending.forEach { assertSame(bars, it.await()) }
        assertEquals(1, count)
        assertNull(cache.get(key.copy(regular = true)))
        assertNull(cache.get(key.copy(source = "other")))
        cache.clear()
        val closed = async(start = CoroutineStart.UNDISPATCHED) { cache.loadOnce(key) { awaitCancellation() } }
        val next = async(start = CoroutineStart.UNDISPATCHED) { cache.loadOnce(key) { bars } }
        closed.cancelAndJoin()
        assertSame(bars, next.await())
    }

    @Test fun latencyWindowDropsOldSamplesAndKeepsWorkerCountersIndependent() {
        val a = PineRunWindow()
        val meter = PineExecutionMetrics().also { it.chartBars = 1; it.targetBars = 2 }
        fun sample(n: Long) = a.record(n, 4, null, meter, 6, 2, 1)
        repeat(64) { sample(10_000L) }
        repeat(63) { sample(it + 1L) }
        val latest = sample(64)
        assertEquals(61L, latest.p95Nanos)
        assertEquals(64, latest.samples)
        assertEquals(1L, latest.chartBars)
        assertEquals(2L, latest.targetBars)
        assertNull(latest.allocatedBytes)
        assertEquals(1, PineRunWindow().record(1, 0, 23, meter, 0, 0, 0).samples)
    }
}
