package com.unitrading.chart.pine

import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.SnapshotStore
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.*

class PineHistoryArchiveTest {
    private val store = MemorySnapshotStore()
    private val symbol = Instrument("TEST", "Test", "Stock", 2, tickValueMicrosPerLot = 1)
    private val minutes = List(800) { i -> Candle(i * 60_000L, 100L, 300L, 50L, 100L + i % 30, i.toLong()) }
    private val five = minutes.filterIndexed { i, _ -> i % 5 == 0 }
    private val source = """
        //@version=6
        indicator("Private marker")
        [m, n, b] = request.security(syminfo.tickerid, "5", [ta.sma(close, 3), high[1], close > 1])
        plot(m)
        plot(b ? n : na)
    """.trimIndent()

    private fun run(rows: List<Candle> = five, code: String = source, now: Long = 800L * 60_000,
        replay: Boolean = false, alert: Boolean = false, disk: SnapshotStore = store,
        libraries: Map<String, String> = emptyMap(),
    ): Pair<PineResult, PineExecutionMetrics> {
        // Rebuild the entire application-side cache and script, retaining only serialized bytes.
        val cache = PineTargetCache.forChart(false)
        cache.history = PineHistoryArchive(disk).forChart(code, libraries)
        val context = PineSecurityContext(mapOf(Timeframe.M5 to rows), asOf = now, targetCache = cache,
            replay = replay, alertCalculation = alert)
        val counts = PineExecutionMetrics()
        context.executionMetrics = counts
        val session = PineRealtimeSession(compilePine(code, libraries), symbol, Timeframe.M1, 0, -1, emptyMap())
        return assertNotNull(session.update(minutes, false, true, context)) to counts
    }

    @Test fun restartReusesConfirmedNumericTuplesAndChecksEveryCandle() {
        val (cold, first) = run()
        assertEquals(160L, first.targetBars)
        val (warm, next) = run()
        assertEquals(1L, next.historyHits)
        assertEquals(0L, next.targetBars)
        for (i in cold.plots.indices) assertContentEquals(cold.plots[i].values, warm.plots[i].values)
        assertFalse("Private marker" in store.read(store.keys().single()).orEmpty())
        val revised = five.toMutableList().apply { this[43] = this[43].copy(close = 299) }
        val (changed, counted) = run(revised)
        assertEquals(160L, counted.targetBars)
        assertFalse(changed.plots.first().values.contentEquals(warm.plots.first().values))
        val fresh = run(revised, disk = MemorySnapshotStore()).first
        assertContentEquals(fresh.plots.first().values, changed.plots.first().values)
    }

    @Test fun malformedOrUnavailableStorageIsAMiss() {
        val expected = run().first
        val key = store.keys().single()
        val good = store.read(key)!!
        store.write(key, good.replaceRange(72, 77, "AB12/"))
        val (recomputed, stats) = run()
        assertEquals(0L, stats.historyHits)
        assertContentEquals(expected.plots.first().values, recomputed.plots.first().values)
        assertEquals(good, store.read(key))
        val broken = object : SnapshotStore {
            override fun read(key: String): String? = error("unavailable")
            override fun write(key: String, value: String) = error("read-only")
        }
        assertEquals(160L, run(disk = broken).second.targetBars)
    }

    @Test fun onlyConfirmedResultsWithMatchingScriptAndLibrariesAreEligible() {
        assertNull(PineHistoryArchive(store).forChart(LICENSED_PINE + "45", emptyMap()))
        run(replay = true)
        run(alert = true)
        run(now = 799L * 60_000)
        run(code = source.replace("high[1]", "timenow"))
        assertTrue(store.keys().isEmpty())
        val imported = source.replace("[m, n, b]", "import Local/MA/1\n[m, n, b]").replace("ta.sma(close, 3)", "MA.smooth(close)")
        val lib = "//@version=6\nlibrary(\"MA\")\nexport smooth(float x) => ta.sma(x, 3)"
        val libs = mapOf("Local/MA/1" to lib)
        run(code = imported, libraries = libs)
        assertEquals(1L, run(code = imported, libraries = libs).second.historyHits)
        assertEquals(0L, run(code = imported, libraries = mapOf("Local/MA/1" to lib.replace(", 3", ", 8"))).second.historyHits)
        assertEquals(0L, run(code = source.replace(", 3", ", 9")).second.historyHits)
    }

    @Test fun restartReusesLowerRowsAndInvalidatesChangedSettingsAndSession() {
        val code = """
            //@version=6
            indicator("Lower rows")
            xs = request.security_lower_tf(syminfo.tickerid, "1", close)
            plot(array.sum(xs))
        """.trimIndent()
        fun load(regular: Boolean, settings: Map<String, String>, expected: Long): DoubleArray {
            val cache = PineTargetCache.forChart(false)
            cache.history = PineHistoryArchive(store).forChart(code, emptyMap())
            val data = PineSecurityContext(mapOf(Timeframe.M1 to minutes), regular = regular,
                asOf = 800L * 60_000, targetCache = cache)
            val metrics = PineExecutionMetrics()
            data.executionMetrics = metrics
            val session = PineRealtimeSession(compilePine(code), symbol, Timeframe.M5, 0, -1, settings)
            val result = assertNotNull(session.update(five, false, true, data))
            assertEquals(expected, metrics.targetBars)
            return result.plots.single().values
        }
        val cold = load(false, emptyMap(), 800L)
        assertContentEquals(cold, load(false, emptyMap(), 0L))
        // The fixture starts outside regular trading hours, so switching sessions changes the plot.
        val regular = load(true, emptyMap(), 800L)
        assertFalse(cold.contentEquals(regular))
        assertContentEquals(regular, load(true, emptyMap(), 0L))
        assertContentEquals(cold, load(false, mapOf(PINE_CALCULATED_BARS_INPUT to "160"), 800L))
    }

    @Test fun nestedCallsKeepShadowedCollidingNamesAndTupleSlotsAcrossTicks() {
        val script = compilePine("""
            //@version=6
            indicator("Collisions")
            Aa = close
            BB = open
            f(float x) =>
                [x, x + 1]
            calc(float x) =>
                [Aa, BB] = f(x)
                float sum = 0
                if x > 0
                    float Aa = Aa + BB
                    sum := Aa + BB
                sum
            plot(calc(Aa) + calc(BB))
        """.trimIndent())
        val s = PineRealtimeSession(script, symbol, Timeframe.M1, 0, -1, emptyMap())
        for (price in listOf(110L, 180L)) {
            val input = minutes.take(12).dropLast(1) + minutes[11].copy(close = price)
            val actual = assertNotNull(s.update(input, true, false)).plots.single().values.last()
            assertEquals(3 * price / 100.0 + 7, actual, 1e-9)
        }
    }
}
