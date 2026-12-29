package com.unitrading.ui

import com.unitrading.broker.*
import com.unitrading.app.candleCacheProviderForBroker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class DesktopOlderHistoryTest {
    private class Broker : BrokerPlugin {
        override val descriptor = BrokerDescriptor("history-test", "Test", "", true, BrokerEnvironment.REMOTE_DEMO)
        override val capabilities = BrokerCapabilities()
        override val instruments = emptyList<Instrument>()
        override val accounts = emptyList<AccountInfo>()
        override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
        override val market = MutableStateFlow(MarketSnapshot())
        var calls = 0
        var available = true
        var gate: CompletableDeferred<Unit>? = null
        var writes = 0
        var saved = CachedCandleHistory()
        override suspend fun cachedHistory(symbol: String, timeframe: Timeframe, regular: Boolean) = saved
        override fun openSession(accountId: String): AccountSession = error("not used")
        override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        override suspend fun cacheHistory(symbol: String, timeframe: Timeframe, span: CandleHistorySpan,
            candles: List<Candle>, regular: Boolean) { writes++ }
        override suspend fun historicalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long): HistoricalRangeResult {
            calls++
            gate?.await()
            if (!available) return HistoricalRangeResult(emptyList(), "历史不可用", cacheable = false)
            return HistoricalRangeResult(listOf(bar(endMs - 120_000), bar(endMs - 60_000)), cacheable = true)
        }
        override fun disconnect() {}
    }
    companion object { private fun bar(time: Long) = Candle(time, 100, 102, 99, 101) }

    @Test fun weeklyPagingAnchorsAtMondaysAndDoesNotMixElectronicAndRegularBars() = runTest {
        fun ms(day: String) = kotlin.time.Instant.parse("2026-11-${day}T00:00:00Z").toEpochMilliseconds()
        val monday = ms("23")
        val end = ms("30")
        for (regular in listOf(false, true)) {
            val broker = Broker()
            val loader = DesktopOlderHistory(broker, "@NQ", Timeframe.W1, regular, backgroundScope,
                weeklyTarget = 1, fetchRange = { source, from, until ->
                    assertEquals(if (regular) Timeframe.M1 else Timeframe.W1, source)
                    assertEquals(monday, from)
                    assertEquals(end, until)
                    val open = monday + 14 * 3_600_000L + 30 * 60_000L
                    HistoricalRangeResult(listOf(bar(if (regular) open else monday)), cacheable = true)
                })
            loader.retainDisplaced(listOf(bar(end)))
            loader.request(end)
            runCurrent()
            assertEquals(listOf(bar(monday)), loader.older)
            assertEquals(1, broker.writes)
        }
    }

    @Test fun aUserRequestPrependsOlderBarsAndKeepsRollingRecentHistory() = runTest {
        val broker = Broker()
        val loader = DesktopOlderHistory(broker, "@ES", Timeframe.M1, false, backgroundScope)
        val recent = listOf(bar(1_000_000_000), bar(1_000_060_000), bar(1_000_120_000))
        loader.retainDisplaced(recent)
        assertEquals(0, broker.calls)
        loader.request(recent.first().timeMs)
        runCurrent()
        assertEquals(1, broker.calls)
        assertEquals(5, loader.displayed(recent).size)
        loader.retainDisplaced(recent.drop(1) + bar(1_000_180_000))
        assertEquals(6, loader.displayed(recent.drop(1) + bar(1_000_180_000)).size)
        assertTrue(loader.displayed(recent).zipWithNext().all { (a, b) -> a.timeMs < b.timeMs })
    }

    @Test fun panningReadsTheLocalPageBeforeRequestingMoreFromTheBroker() = runTest {
        val before = 1_000_000_000L
        val earliest = before - 120_000
        val broker = Broker().apply {
            saved = CachedCandleHistory(listOf(bar(earliest), bar(before - 60_000)),
                listOf(CandleHistorySpan(earliest, before)))
        }
        val loader = DesktopOlderHistory(broker, "@ES", Timeframe.M1, false, backgroundScope)
        loader.request(before)
        runCurrent()
        assertEquals(0, broker.calls)
        assertEquals(listOf(earliest, before - 60_000), loader.older.map { it.timeMs })

        loader.request(earliest)
        runCurrent()
        assertEquals(1, broker.calls)
        assertEquals(earliest - 120_000, loader.older.first().timeMs)
    }

    @Test fun incompleteBrokerResultsAreNotShownAsConfirmedHistory() = runTest {
        val broker = Broker().apply { available = false }
        val loader = DesktopOlderHistory(broker, "@ES", Timeframe.M1, false, backgroundScope)
        loader.request(1_000_000_000)
        runCurrent()
        assertTrue(loader.older.isEmpty())
        assertNotNull(loader.notice)
    }

    @Test fun disposingAnOlderPageDuringClearCancelsItsWriteAndDisplay() = runTest {
        val broker = Broker().apply { gate = CompletableDeferred() }
        val loader = DesktopOlderHistory(broker, "@ES", Timeframe.M1, false, backgroundScope)
        loader.request(1_000_000_000); runCurrent()
        loader.dispose()
        broker.gate?.complete(Unit)
        runCurrent()
        assertTrue(loader.older.isEmpty())
        assertEquals(0, broker.writes)
    }

    @Test fun threeEmptyWindowsRequireOneNewGestureStartingAtTheOriginalEdge() = runTest {
        val before = 1_800_000_000_000L
        val ends = mutableListOf<Long>()
        val loader = DesktopOlderHistory(Broker(), "@ES", Timeframe.M5, false, backgroundScope,
            fetchRange = { _, _, end ->
                ends += end
                HistoricalRangeResult(if (ends.size <= 3) emptyList() else listOf(bar(end - 300_000)), cacheable = true)
            })
        loader.request(before, automatic = true)
        runCurrent()
        assertEquals((0L..2L).map { before - it * 3_000 * Timeframe.M5.millis }, ends)
        assertEquals(before, loader.retryBefore)
        repeat(100) { loader.request(before, automatic = true) }
        advanceTimeBy(120_000)
        assertEquals(3, ends.size)
        assertNotNull(loader.dragAction()).invoke(before)
        runCurrent()
        assertEquals(4, ends.size)
        assertEquals(before, ends.last())
        assertNull(loader.notice)
        assertEquals(before - 300_000, loader.older.single().timeMs)
    }

    @Test fun lateOldFrameCannotWriteOrClearNewFrameWhileLoading() = runTest {
        val broker = Broker()
        val gate = CompletableDeferred<Unit>()
        val before = 1_800_000_000_000L
        val old = DesktopOlderHistory(broker, "@ES", Timeframe.M5, false, backgroundScope,
            fetchRange = { _, _, _ ->
                withContext(NonCancellable) { gate.await() }
                HistoricalRangeResult(listOf(bar(before - 300_000)), cacheable = true)
            })
        old.request(before)
        runCurrent()
        old.dispose()
        broker.gate = CompletableDeferred()
        val current = DesktopOlderHistory(broker, "@ES", Timeframe.M1, false, backgroundScope)
        current.request(before)
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        old.request(before)
        runCurrent()
        assertEquals(0, broker.writes)
        assertTrue(old.older.isEmpty())
        assertNull(old.notice)
        assertNotNull(current.notice)
        assertEquals(1, broker.calls)
        broker.gate?.complete(Unit)
        runCurrent()
        assertEquals(1, broker.writes)
        assertEquals(2, current.older.size)
        assertNull(current.notice)
    }

    @Test fun confirmedBarsSurviveCacheFailureAndLargerThanDiskWindow() = runTest {
        for (size in listOf(10_000, 50_000, 100_000)) {
            val broker = Broker()
            val recent = (0 until size).map { bar(1_800_000_000_000L + it * 60_000L) }
            val loader = DesktopOlderHistory(broker, "@ES", Timeframe.M1, false, backgroundScope,
                writeCache = { _, _, _ -> error("mock store unavailable") })
            loader.retainDisplaced(recent)
            repeat(50) {
                val edge = loader.older.firstOrNull()?.timeMs ?: recent.first().timeMs
                repeat(100) { loader.request(edge, automatic = true) }
                runCurrent()
                assertEquals(it + 1, broker.calls)
                assertNull(loader.notice)
            }
            val all = loader.displayed(recent)
            assertEquals(size + 100, all.size)
            assertTrue((1 until all.size).all { all[it].timeMs == all[it - 1].timeMs + 60_000L })
        }
    }

    private fun utc(t: String) = kotlin.time.Instant.parse(t).toEpochMilliseconds()

    @Test fun onlySupportedHistoryFeedsUseTheConfiguredWeeklyTarget() {
        for (source in listOf("tradovate-demo", "rithmic-paper")) {
            val provider = assertNotNull(candleCacheProviderForBroker(source))
            for (target in listOf(2_500, 10_000, 50_000))
                assertEquals(target, weeklyHistoryTarget(provider, target))
        }
        assertNull(weeklyHistoryTarget(candleCacheProviderForBroker("demo-local"), 10_000))
    }

    @Test fun rithmicFiveMinuteChartFillsThePartialWeekOnceAndPansOneWeekAtATime() = runTest {
        val root = utc("2026-12-13T23:00:00Z")
        val edge = utc("2026-12-15T23:00:00Z")
        val week = 7 * 86_400_000L
        val step = Timeframe.M5.millis
        val visible = List(10_000) { bar(edge + it * step) }
        val calls = mutableListOf<Pair<Long, Long>>()
        val plugin = Broker()
        val loader = DesktopOlderHistory(plugin, "@MES", Timeframe.M5, false, backgroundScope,
            useCache = false, weeklyTarget = weeklyHistoryTarget(candleCacheProviderForBroker("rithmic-test"), 10_000),
            fetchRange = { frame, start, until ->
                assertEquals(Timeframe.M5, frame)
                calls += start to until
                val open = (start until until step step).filter { cmeElectronicSessionAt(it) != null }
                HistoricalRangeResult(open.map(::bar), cacheable = true)
            })
        loader.retainDisplaced(visible.takeLast(256))
        loader.alignInitialWeek()
        runCurrent()
        assertTrue(calls.isEmpty())
        loader.retainDisplaced(visible)
        repeat(10) { loader.alignInitialWeek(); runCurrent() }
        assertEquals(listOf(root to edge), calls)
        val pull = assertNotNull(loader.dragAction())
        repeat(100) { pull(loader.displayed(visible).first().timeMs); runCurrent() }
        assertEquals(listOf(root to edge, (root - week) to root), calls)
        val rows = loader.displayed(visible)
        assertEquals(root - week, rows.first().timeMs)
        assertEquals(10_000 + 7 * 23 * 12, rows.size)
        assertTrue(rows.zipWithNext().all { (a, b) -> a.timeMs < b.timeMs })
        assertEquals(0, plugin.writes)
    }

    @Test fun rithmicMissingMondayDoesNotCreateBarsOrTrapTheLeftEdge() = runTest {
        val day = 86_400_000L
        val monday = utc("2026-09-07T00:00:00Z")
        val tuesday = monday + day
        val calls = mutableListOf<Pair<Long, Long>>()
        val loader = DesktopOlderHistory(Broker(), "@ES", Timeframe.D1, false, backgroundScope,
            useCache = false, weeklyTarget = weeklyHistoryTarget(candleCacheProviderForBroker("rithmic-paper"), 1),
            fetchRange = { frame, start, until ->
                assertTrue(frame.isDaily)
                calls += start to until
                val available = if (start == monday) emptyList() else listOf(bar(start), bar(start + 4 * day))
                HistoricalRangeResult(available, cacheable = true)
            })
        val recent = listOf(bar(tuesday))
        loader.retainDisplaced(recent)
        loader.alignInitialWeek()
        runCurrent()
        assertEquals(listOf(monday to tuesday), calls)
        assertNull(loader.notice)
        assertNotNull(loader.dragAction()).invoke(tuesday)
        runCurrent()
        assertEquals((monday - 7 * day) to monday, calls.last())
        assertEquals(listOf(monday - 7 * day, monday - 3 * day, tuesday), loader.displayed(recent).map { it.timeMs })
    }

    @Test fun weeklyEthRecomputesBothDstTransitionsFromTheChicagoOpening() {
        val boundaries = listOf(
            "2026-03-01T23:00:00Z", "2026-03-08T22:00:00Z", "2026-03-15T22:00:00Z",
            "2026-10-25T22:00:00Z", "2026-11-01T23:00:00Z", "2026-11-08T23:00:00Z",
            "2026-12-27T23:00:00Z", "2027-01-03T23:00:00Z"
        ).map(::utc)
        for (frame in Timeframe.presets.filterNot { it.isDaily }) {
            boundaries.forEach { assertEquals(it, tradingWeekStart(it, frame, false)) }
            for ((a, b) in boundaries.zipWithNext()) if (b - a <= 169L * 3_600_000) {
                assertEquals(a, tradingWeekStart(b - 1, frame, false))
                assertEquals(a, tradingWeekStart(a + 48 * 3_600_000L, frame, false))
            }
        }
    }

    @Test fun weeklyDailyLabelsAndRegularSourceUseTheirOwnClocks() {
        val fri = utc("2026-04-10T00:00:00Z")
        assertEquals(utc("2026-04-06T00:00:00Z"), tradingWeekStart(fri, Timeframe.D1, false))
        assertEquals(utc("2026-04-06T13:30:00Z"), tradingWeekStart(fri, Timeframe.M5, true))
        assertEquals(utc("2026-01-05T14:30:00Z"), tradingWeekStart(utc("2026-01-06T00:00:00Z"), Timeframe.D1, true))
    }

    @Test fun weeklyFirstPaintNeverLoadsAndTheTargetOnlyTopsUpOnce() = runTest {
        for (count in listOf(10_000, 50_000, 100_000)) {
            val first = 1775664900000L
            val open = 1775426400000L // Apr 5, 17:00 Chicago
            assertEquals(utc("2026-04-05T22:00:00Z"), open)
            val rows = List(count) { bar(first + it * Timeframe.M5.millis) }
            val calls = mutableListOf<Pair<Long, Long>>()
            val loader = DesktopOlderHistory(Broker(), "@MES", Timeframe.M5, false, backgroundScope, weeklyTarget = 10_000,
                fetchRange = { frame, from, end ->
                    assertEquals(Timeframe.M5, frame)
                    calls += from to end
                    HistoricalRangeResult(listOf(bar(from)), cacheable = true)
                })
            loader.retainDisplaced(rows.takeLast(256))
            loader.alignInitialWeek()
            runCurrent()
            assertTrue(calls.isEmpty())
            loader.retainDisplaced(rows)
            repeat(100) { loader.alignInitialWeek() }
            runCurrent()
            assertEquals(listOf(open to first), calls)
            assertEquals(count + 1, loader.displayed(rows).size)
            loader.request(open)
            runCurrent()
            assertEquals(1774821600000L to open, calls.last())
            assertEquals(count + 2, loader.displayed(rows).size)
            assertEquals(2, calls.size)
        }
    }

    @Test fun weeklyEveryPresetFetchesOnePriorWeekAndIgnoresRecomposition() = runTest {
        for (id in listOf("tradovate-demo", "rithmic-test")) for (frame in Timeframe.presets) {
            val daily = frame.isDaily
            val end = utc(if (daily) "2026-11-02T00:00:00Z" else "2026-11-01T23:00:00Z")
            val until = if (frame.isSeconds) utc("2026-10-30T21:00:00Z") else end
            val start = utc(if (frame.isSeconds) "2026-10-29T22:00:00Z" else if (daily) "2026-10-26T00:00:00Z" else "2026-10-25T22:00:00Z")
            val calls = mutableListOf<Pair<Long, Long>>()
            val loader = DesktopOlderHistory(Broker(), "@ES", frame, false, backgroundScope,
                useCache = id.startsWith("tradovate-"), weeklyTarget = weeklyHistoryTarget(candleCacheProviderForBroker(id), 1),
                fetchRange = { requested, from, until ->
                    assertEquals(frame, requested)
                    calls += from to until
                    HistoricalRangeResult(listOf(bar(from), bar(from), bar(until)), cacheable = true)
                })
            loader.retainDisplaced(listOf(bar(end)))
            loader.alignInitialWeek()
            runCurrent()
            assertTrue(calls.isEmpty())
            val gesture = assertNotNull(loader.dragAction())
            repeat(100) { gesture(end); runCurrent(); loader.request(start, automatic = true) }
            assertEquals(listOf(start to until), calls)
            assertEquals(listOf(bar(start)), loader.older)
        }
    }

    @Test fun weeklyPartialCacheOnlyReadsMissingPrefixAndFullCacheSendsNothing() = runTest {
        val start = utc("2026-03-29T22:00:00Z")
        val end = utc("2026-04-05T22:00:00Z")
        for (split in listOf(start, start + 90_000_000L)) {
            val backend = Broker().apply { saved = CachedCandleHistory(listOf(bar(split)), listOf(CandleHistorySpan(split, end))) }
            val calls = mutableListOf<Pair<Long, Long>>()
            val loader = DesktopOlderHistory(backend, "@MGC", Timeframe.M5, false, backgroundScope, weeklyTarget = 10_000,
                fetchRange = { _, from, until ->
                    calls += from to until
                    HistoricalRangeResult(listOf(bar(from)), cacheable = true)
                })
            loader.request(end)
            runCurrent()
            assertEquals(if (split == start) emptyList() else listOf(start to split), calls)
            assertEquals(listOf(start, split).distinct(), loader.older.map { it.timeMs })
        }
    }

    @Test fun weeklyEohWithLateFirstBarDoesNotLoopAndFailureDoesNotSkipAWeek() = runTest {
        val end = utc("2026-04-05T22:00:00Z")
        val start = utc("2026-03-29T22:00:00Z")
        val earlier = utc("2026-03-22T22:00:00Z")
        val calls = mutableListOf<Pair<Long, Long>>()
        val loader = DesktopOlderHistory(Broker(), "@MGC", Timeframe.M5, false, backgroundScope, weeklyTarget = 10_000,
            fetchRange = { _, from, until ->
                calls += from to until
                if (calls.size == 1) error("simulated page failure")
                HistoricalRangeResult(listOf(bar(from + 300_000L)), cacheable = true)
            })
        loader.request(end)
        runCurrent()
        repeat(100) { loader.request(end, automatic = true) }
        runCurrent()
        assertEquals(1, calls.size)
        assertNotNull(loader.dragAction())(end)
        runCurrent()
        assertNotNull(loader.dragAction())(loader.older.first().timeMs)
        runCurrent()
        assertEquals(listOf(start to end, start to end, earlier to start), calls)
        assertNull(loader.notice)
    }

    @Test fun weeklyInitialReadKeepsDisplacedBarsAndCancellationCannotPublish() = runTest {
        val start = utc("2026-04-05T22:00:00Z")
        val before = start + 600_000L
        for (dispose in listOf(true, false)) {
            val gate = CompletableDeferred<Unit>()
            val backend = Broker()
            val loader = DesktopOlderHistory(backend, "@MGC", Timeframe.M5, false, backgroundScope, weeklyTarget = 2,
                fetchRange = { _, from, _ ->
                    withContext(NonCancellable) { gate.await() }
                    HistoricalRangeResult(listOf(bar(from), bar(from + 300_000)), cacheable = true)
                })
            val recent = listOf(bar(before), bar(before + 300_000))
            loader.retainDisplaced(recent)
            loader.alignInitialWeek()
            runCurrent()
            val next = recent.drop(1) + bar(before + 600_000)
            loader.retainDisplaced(next)
            if (dispose) loader.dispose()
            gate.complete(Unit)
            runCurrent()
            assertEquals(if (dispose) 0 else 1, backend.writes)
            assertEquals(if (dispose) 3 else 5, loader.displayed(next).size)
            assertEquals(if (dispose) before else start, loader.displayed(next).first().timeMs)
        }
    }

    @Test fun weeklyConfirmedEmptyPrefixAndFiftyWeeklyPans() = runTest {
        val first = utc("2026-04-06T00:00:00Z")
        val calls = mutableListOf<Pair<Long, Long>>()
        val loader = DesktopOlderHistory(Broker(), "@SI", Timeframe.M5, false, backgroundScope, weeklyTarget = 1,
            fetchRange = { _, from, until ->
                calls += from to until
                HistoricalRangeResult(if (calls.size == 1) emptyList() else listOf(bar(from)), cacheable = true)
            })
        val recent = listOf(bar(first))
        loader.retainDisplaced(recent)
        loader.alignInitialWeek()
        runCurrent()
        assertEquals(1, calls.size)
        repeat(50) {
            assertNotNull(loader.dragAction())(loader.displayed(recent).first().timeMs)
            runCurrent()
        }
        assertEquals(51, calls.size)
        assertTrue(calls.zipWithNext().all { (a,b) -> a.first == b.second })
        assertEquals(51, loader.displayed(recent).size)
        assertTrue(loader.displayed(recent).zipWithNext().all { (a,b) -> a.timeMs < b.timeMs })
    }

    @Test fun weeklyUntouchedLiveChartReleasesThePreviousWeekAsItsTailRolls() = runTest {
        val sunday = utc("2026-04-05T22:00:00Z")
        val first = sunday + 300_000L
        val loader = DesktopOlderHistory(Broker(), "@NQ", Timeframe.M5, false, backgroundScope, weeklyTarget = 1,
            fetchRange = { _, from, _ -> HistoricalRangeResult(listOf(bar(from)), cacheable = true) })
        loader.retainDisplaced(listOf(bar(first)))
        loader.alignInitialWeek()
        runCurrent()
        assertEquals(sunday, loader.older.first().timeMs)
        loader.retainDisplaced(listOf(bar(first + 300_000L)))
        assertEquals(2, loader.older.size)
        loader.retainDisplaced(listOf(bar(utc("2026-04-12T22:00:00Z"))))
        assertTrue(loader.older.isEmpty())
    }

    @Test fun weeklyRegularMinutesAreAggregatedAndAnEmptyWeekCannotSkipAhead() = runTest {
        val end = utc("2026-11-02T14:30:00Z")
        val start = utc("2026-10-26T13:30:00Z")
        var calls = 0
        val loader = DesktopOlderHistory(Broker(), "@NQ", Timeframe.M5, true, backgroundScope, weeklyTarget = 10_000,
            fetchRange = { frame, from, until ->
                assertEquals(Timeframe.M1, frame)
                assertEquals(start to end, from to until)
                calls++
                HistoricalRangeResult(if (calls == 1) emptyList() else List(10) { bar(from + it * 60_000L) }, cacheable = true)
            })
        loader.request(end)
        runCurrent()
        repeat(100) { loader.request(end, automatic = true) }
        assertEquals(1, calls)
        assertNotNull(loader.dragAction())(end)
        runCurrent()
        assertEquals(2, calls)
        assertEquals(listOf(start, start + 300_000L), loader.older.map { it.timeMs })
    }

    @Test fun secondsTargetFillsOnlyTodaysPrefixAndEachGestureAddsOneSession() = runTest {
        val frame = Timeframe.ofSeconds(1)
        val open = utc("2026-11-01T23:00:00Z")
        val first = open + 10_000L
        val recent = List(10_000) { bar(first + 1_000L * it) }
        val calls = mutableListOf<Pair<Long, Long>>()
        val loader = DesktopOlderHistory(Broker(), "@MES", frame, false, backgroundScope,
            weeklyTarget = 10_000, fetchRange = { tf, from, until ->
                assertEquals(frame, tf)
                calls += from to until
                HistoricalRangeResult(listOf(bar(from),bar(until - 1_000)), cacheable = true)
            })
        loader.retainDisplaced(recent.take(9_999)); loader.alignInitialWeek(); runCurrent()
        assertTrue(calls.isEmpty())
        loader.retainDisplaced(recent); loader.alignInitialWeek(); runCurrent()
        assertEquals(listOf(open to first), calls)
        val move = assertNotNull(loader.dragAction())
        repeat(100) { move(open); runCurrent(); loader.request(loader.older.first().timeMs, automatic = true) }
        assertEquals(2, calls.size)
        assertEquals(utc("2026-10-29T22:00:00Z") to utc("2026-10-30T21:00:00Z"), calls.last())
        assertNotNull(loader.dragAction()).invoke(loader.older.first().timeMs); runCurrent()
        assertEquals(utc("2026-10-28T22:00:00Z") to utc("2026-10-29T21:00:00Z"), calls.last())
        assertEquals(10_006, loader.displayed(recent).size)
    }

    @Test fun datedCalendarOverridesWeekdayAndSkipsMissingTradingDate() = runTest {
        val market = Broker()
        val wed = CmeElectronicSession(utc("2026-12-22T23:30:00Z"), utc("2026-12-23T18:00:00Z"))
        val fri = CmeElectronicSession(utc("2026-12-24T23:00:00Z"), utc("2026-12-25T18:00:00Z"))
        market.market.value = MarketSnapshot(sessionCalendar = MarketSessionCalendar(true, mapOf("ESH7" to listOf(wed, fri))))
        var calls = 0
        val loader = DesktopOlderHistory(market, "ESH7", Timeframe.ofSeconds(30), false, backgroundScope,
            weeklyTarget = 1, fetchRange = { _, from, until ->
                assertEquals(wed.openMs to wed.closeMs, from to until)
                calls++
                HistoricalRangeResult(listOf(bar(from)), cacheable = calls > 1)
            })
        loader.retainDisplaced(listOf(bar(fri.openMs)));loader.alignInitialWeek()
        loader.request(fri.openMs); runCurrent()
        assertTrue(loader.older.isEmpty())
        assertNotNull(loader.dragAction()).invoke(fri.openMs); runCurrent()
        assertEquals(2, calls)
        assertEquals(wed.openMs, loader.older.single().timeMs)
    }

    @Test fun secondsUseChicagoSpringClockSpecialClosesAndRth() {
        fun day(at: String, regular: Boolean = false) = tradingSessionAtOrBefore("@MES", utc(at) - 1, regular, emptyList())
        assertEquals(CmeElectronicSession(utc("2026-03-05T23:00:00Z"), utc("2026-03-06T22:00:00Z")),
            day("2026-03-08T22:00:00Z"))
        assertEquals(CmeElectronicSession(utc("2026-11-26T23:00:00Z"), utc("2026-11-27T18:15:00Z")),
            day("2026-11-29T23:00:00Z"))
        assertEquals(CmeElectronicSession(utc("2026-11-25T14:30:00Z"), utc("2026-11-25T21:15:00Z")),
            day("2026-11-27T14:30:00Z", true))
    }
}
