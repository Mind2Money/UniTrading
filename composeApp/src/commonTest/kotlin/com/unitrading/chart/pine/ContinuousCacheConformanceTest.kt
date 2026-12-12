package com.unitrading.chart.pine

import com.unitrading.broker.*
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.Instant

class ContinuousCacheConformanceTest {
    private class Snapshots : CandleCacheStore {
        private val values = mutableMapOf<String, String>()
        var interruptLedger = false
        override suspend fun read(key: String) = values[key]
        override suspend fun write(key: String, value: String) {
            check(!(interruptLedger && key == "rolls"))
            values[key] = value
        }
    }

    private val frame = Timeframe.M1
    private val product = FuturesProductId("CME", "MES", "America/Chicago")
    private fun date(value: String) = LocalDate.parse(value)
    private fun ms(value: String) = Instant.parse(value).toEpochMilliseconds()
    private fun month(id: Long, symbol: String, expiry: String) = date(expiry).let { end ->
        DatedFuturesContract(product, BrokerFuturesId("fixture", 500, id + 10, id, symbol), end.year, end.month.ordinal + 1,
            end, cmeIndexLastTradeAt(end), 2, 25, 5.0, "USD", true)
    }
    private val months = listOf(month(1, "MESM6", "2026-06-19"), month(2, "MESU6", "2026-09-18"), month(3, "MESZ6", "2026-12-18"))
    private val days = listOf(date("2026-06-12"), date("2026-06-15"), date("2026-09-14"))
    private val opens = listOf(ms("2026-06-11T22:00:00Z"), ms("2026-06-14T22:00:00Z"), ms("2026-09-13T22:00:00Z"))
    private val boundaries = (1..2).map { i -> FuturesRollBoundary(months[i - 1], months[i], opens[i], days[i],
        if (i == 1) days[0] else date("2026-09-11"), "CME_CALENDAR", "fixture") }
    private val timeline = FuturesTimeline(months.first(), boundaries)
    private val effectiveEnd = opens.last() + 181 * frame.millis
    private val indicator = compilePine("""
        //@version=6
        indicator("Continuous replay conformance", overlay=true, max_boxes_count=20)
        plot(ta.ema(close, 12))
        plot(ta.sma(close, 8))
        plot(ta.rsi(close, 14))
        plot(ta.atr(10))
        [macd, sig, hist] = ta.macd(close, 12, 26, 9)
        plot(hist)
        plot(ta.vwap(hlc3))
        [trail, direction] = ta.supertrend(2.0, 10)
        plot(trail)
        float other = request.security("MNQZ6", "5", close)
        plot(ta.ema(other, 5))
        gap = low > high[2]
        plot(gap ? 1.0 : 0.0)
        if gap
            box.new(bar_index - 2, low, bar_index, high[2])
    """.trimIndent())

    private fun candles(): List<List<Candle>> {
        val random = Random(8841)
        return opens.mapIndexed { month, begin ->
            var prior = 540_000L + 1000 * month
            List(180) { i ->
                val open = prior + if (i % 24 == 11) 125 else 0
                prior = open + 25L * random.nextInt(-3, 4)
                Candle(begin + i * frame.millis, open, maxOf(open, prior) + 25, minOf(open, prior) - 25,
                    prior, random.nextLong(5, 50))
            }
        }
    }

    private fun evidence(i: Int): FuturesRollEvidence {
        val roll = boundaries[i]
        fun quote(contract: BrokerFuturesId, price: Long) = FuturesReferenceQuote(contract, roll.referenceDate,
            FuturesReferencePriceType.DAILY_CLOSE, price, "ETH", "deterministic", roll.effectiveAt - 600_000)
        return FuturesRollEvidence(roll, quote(roll.old.broker, 540_000), quote(roll.next.broker, 540_000L + if (i == 0) 4_000 else -750))
    }

    @Test fun coldWarmRestartAndInterruptedCommitYieldTheSamePricesIndicatorsAndDrawings() = runTest {
        val expectedRaw = candles()
        val store = Snapshots()
        val chartInstrument = Instrument("MES1!", "MES", "Futures", 2, 25, 1)
        val target = chartInstrument.copy(symbol = "MNQZ6")
        val targetPeriod = Timeframe.M5
        val targetKey = target.symbol to targetPeriod
        fun cache(store: Snapshots) = CandleCache(store, "native-conformance", provenance = "verified-fixture", requireExplicitCoverage = true)
        suspend fun ingest(writer: CandleCache, n: Int) {
            val bars = expectedRaw[n]
            writer.saveRange(months[n].broker.symbol to frame, bars,
                CandleHistorySpan(bars.first().timeMs, bars.last().timeMs + frame.millis), effectiveEnd)
        }
        suspend fun read(writer: CandleCache) = months.map { writer.history(it.broker.symbol to frame, effectiveEnd).candles }
        fun assemble(raw: List<List<Candle>>, rows: List<FuturesRollRecord>) = NativeFuturesHistory(timeline,
            raw.flatMapIndexed { i, candles -> candles.map { DatedFuturesBar(months[i].broker, it, days[i],
                it.timeMs + frame.millis, opens[i], "verified-v1") } }, frame, emptyList(), rows)
        fun compute(data: NativeFuturesHistory, runtime: PineRealtimeSession, at: Long, targets: PineTargetCache): PineResult {
            val chart = data.project(frame, NativeFuturesMode.BACK_ADJUSTED, at).candles
            val targetBars = data.project(targetPeriod, NativeFuturesMode.UNADJUSTED, at).candles.map { bar ->
                bar.copy(open = bar.open * 3, high = bar.high * 3, low = bar.low * 3, close = bar.close * 3)
            }
            val version = NativeHistoryVersion(chartInstrument.symbol, 1, data.sourceRevisionFingerprint, NativeFuturesMode.BACK_ADJUSTED,
                true, ledgerRevision = data.timeline.priceBasis(data.records, NativeFuturesMode.BACK_ADJUSTED, at).revision)
            val market = PineSecurityContext(emptyMap(), asOf = at, instruments = listOf(chartInstrument, target),
                crossFeeds = mapOf(targetKey to targetBars), targetCache = targets, versions = PineHistoryVersions(version))
            return assertNotNull(runtime.update(chart, realtime = false, lastConfirmed = true, security = market))
        }
        fun runtime() = PineRealtimeSession(indicator, chartInstrument, frame, 0, 0, emptyMap())

        val cold = Snapshots()
        val coldLedger = FuturesRollLedger(cold, "rolls")
        val coldWriter = cache(cold)
        for (i in months.indices) ingest(coldWriter, i)
        coldLedger.commit(boundaries.indices.map(::evidence), effectiveEnd)
        val reference = assemble(read(coldWriter), coldLedger.snapshot())
        val expected = compute(reference, runtime(), effectiveEnd, PineTargetCache())
        assertTrue(expected.drawings.isNotEmpty())
        assertTrue(expected.plots[7].values.any { it.isFinite() })

        val warmWriter = cache(store)
        ingest(warmWriter, 0)
        ingest(warmWriter, 1)
        val warmLedger = FuturesRollLedger(store, "rolls")
        warmLedger.record(evidence(0), opens[1])
        val warmRuntime = runtime()
        val warmTargets = PineTargetCache()
        val earlier = assemble(read(warmWriter), warmLedger.snapshot())
        compute(earlier, warmRuntime, opens[1] + 181 * frame.millis, warmTargets)
        ingest(warmWriter, 2)
        store.interruptLedger = true
        assertFailsWith<IllegalStateException> { warmLedger.record(evidence(1), effectiveEnd) }
        val interrupted = FuturesRollLedger(store, "rolls")
        assertEquals(listOf(evidence(0).id), interrupted.snapshot().map { it.evidence.id })
        val blocked = assemble(read(cache(store)), interrupted.snapshot())
        assertFalse(blocked.project(frame, NativeFuturesMode.BACK_ADJUSTED, effectiveEnd).adjustmentComplete)
        assertEquals(expectedRaw.last(), blocked.project(frame, NativeFuturesMode.BACK_ADJUSTED, effectiveEnd).candles)

        store.interruptLedger = false
        interrupted.record(evidence(1), effectiveEnd)
        val restarted = assemble(read(cache(store)), FuturesRollLedger(store, "rolls").snapshot())
        val warm = assemble(read(warmWriter), warmLedger.apply { record(evidence(1), effectiveEnd) }.snapshot())
        for ((data, result) in listOf(warm to compute(warm, warmRuntime, effectiveEnd, warmTargets),
            restarted to compute(restarted, runtime(), effectiveEnd, PineTargetCache()))) {
            assertEquals(expectedRaw, data.sourceBars.groupBy { it.contract }.values.map { rows -> rows.map { it.candle } })
            for (period in listOf(frame, Timeframe.M5, Timeframe.M15, Timeframe.H1)) {
                assertEquals(reference.project(period, NativeFuturesMode.BACK_ADJUSTED, effectiveEnd),
                    data.project(period, NativeFuturesMode.BACK_ADJUSTED, effectiveEnd))
            }
            assertEquals(expected.plots.map { it.values.toList() }, result.plots.map { it.values.toList() })
            assertEquals(expected.drawings, result.drawings)
        }
    }

    @Test fun sevenIndependentPathsConvergeOnPricesActualMonthsPineSignalsAndDrawings() = runTest {
        val raw = candles()
        val revisions = evidence(0).let { evidence ->
            evidence.copy(next = evidence.next.copy(price = evidence.next.price + 500, sourceRevision = "verified-correction",
                availableAt = opens[2] + 1))
        }
        val instrument = Instrument("MES1!", "MES", "Futures", 2, 25, 1)
        val peer = instrument.copy(symbol = "MNQZ6")
        val targetFrame = Timeframe.M5
        val targetKey = peer.symbol to targetFrame
        fun writer(store: Snapshots) = CandleCache(store, "seven-paths", provenance = "dated-fixture", requireExplicitCoverage = true)
        fun ledger(store: Snapshots) = FuturesRollLedger(store, "rolls")
        fun runtime() = PineRealtimeSession(indicator, instrument, frame, 0, 0, emptyMap())
        suspend fun load(store: Snapshots, index: Int, rows: List<Candle> = raw[index]) {
            val span = CandleHistorySpan(raw[index].first().timeMs, raw[index].last().timeMs + frame.millis)
            writer(store).saveRange(months[index].broker.symbol to frame, rows, span, effectiveEnd)
        }
        suspend fun join(store: Snapshots): NativeFuturesHistory {
            val cache = writer(store)
            val bars = months.flatMapIndexed { i, month ->
                val snapshot = cache.history(month.broker.symbol to frame, effectiveEnd)
                snapshot.candles.map { candle -> DatedFuturesBar(month.broker, candle, days[i],
                    candle.timeMs + frame.millis, opens[i], "${month.broker.contractId}/${snapshot.sourceRevision}") }
            }
            return NativeFuturesHistory(timeline, bars, frame, emptyList(), ledger(store).snapshot())
        }
        suspend fun finish(store: Snapshots) {
            for (i in months.indices) load(store, i)
            ledger(store).commit(listOf(revisions, evidence(1)), effectiveEnd)
        }
        fun target(data: NativeFuturesHistory, before: Long) = data.project(targetFrame, NativeFuturesMode.UNADJUSTED, before)
            .candles.map { c -> c.copy(open = 3 * c.open, high = 3 * c.high, low = 3 * c.low, close = 3 * c.close) }
        fun evaluate(data: NativeFuturesHistory, at: Long, session: PineRealtimeSession, cache: PineTargetCache,
            targetBars: List<Candle> = target(data, at), fingerprint: Long = 13L): PineResult {
            val version = NativeHistoryVersion(instrument.symbol, 1L, 0L, NativeFuturesMode.BACK_ADJUSTED, true,
                ledgerRevision = timeline.priceBasis(data.records, NativeFuturesMode.BACK_ADJUSTED, at).ledgerFingerprint,
                sourceRevisionFingerprint = data.sourceRevisionFingerprint)
            val context = PineSecurityContext(emptyMap(), asOf = at, instruments = listOf(instrument, peer),
                crossFeeds = mapOf(targetKey to targetBars), targetCache = cache, versions = PineHistoryVersions(version,
                    cross = mapOf(targetKey to version.copy(seriesId = peer.symbol, sourceRevisionFingerprint = fingerprint))))
            val chart = data.project(frame, NativeFuturesMode.BACK_ADJUSTED, at).candles
            return assertNotNull(session.update(chart, realtime = false, lastConfirmed = true, security = context))
        }
        val cold = Snapshots().also { finish(it) }
        val reference = join(cold)
        val expected = evaluate(reference, effectiveEnd, runtime(), PineTargetCache())
        fun checkPath(name: String, current: NativeFuturesHistory, result: PineResult) {
            assertEquals(reference.sourceBars.map { it.contract to it.candle }, current.sourceBars.map { it.contract to it.candle }, name)
            for (period in listOf(frame, Timeframe.M5, Timeframe.M15, Timeframe.H1)) {
                for (mode in listOf(NativeFuturesMode.UNADJUSTED, NativeFuturesMode.BACK_ADJUSTED)) {
                    val wanted = reference.project(period, mode, effectiveEnd)
                    val actual = current.project(period, mode, effectiveEnd)
                    assertEquals(wanted.candles, actual.candles, "$name $period $mode")
                    assertEquals(wanted.active, actual.active, name)
                    assertEquals(wanted.adjustmentComplete, actual.adjustmentComplete, name)
                }
            }
            val adjusted = timeline.priceBasis(current.records, NativeFuturesMode.BACK_ADJUSTED, effectiveEnd)
            assertEquals(listOf(3_750L, -750L, 0L), months.map { adjusted.offset(it.broker) }, name)
            assertEquals(expected.plots.map { it.values.toList() }, result.plots.map { it.values.toList() }, name)
            assertEquals(expected.drawings, result.drawings, name)
        }
        checkPath("A cold", reference, expected)

        val warm = Snapshots()
        load(warm, 0)
        load(warm, 1)
        ledger(warm).record(evidence(0), opens[1])
        val live = runtime()
        val targets = PineTargetCache()
        evaluate(join(warm), opens[1] + 181 * frame.millis, live, targets)
        load(warm, 2)
        ledger(warm).commit(listOf(revisions, evidence(1)), effectiveEnd)
        val rolled = join(warm)
        checkPath("B warm rollover", rolled, evaluate(rolled, effectiveEnd, live, targets))
        val restarted = join(warm)
        checkPath("C restart", restarted, evaluate(restarted, effectiveEnd, runtime(), PineTargetCache()))

        val incomplete = Snapshots()
        load(incomplete, 0, raw[0].filterIndexed { i, _ -> i != 17 && i > 2 })
        load(incomplete, 1)
        load(incomplete, 2)
        ledger(incomplete).commit(listOf(revisions, evidence(1)), effectiveEnd)
        val backfillRuntime = runtime()
        val backfillCache = PineTargetCache()
        evaluate(join(incomplete), effectiveEnd, backfillRuntime, backfillCache)
        load(incomplete, 0)
        val backfilled = join(incomplete)
        checkPath("D backfill", backfilled, evaluate(backfilled, effectiveEnd, backfillRuntime, backfillCache))

        val prior = Snapshots()
        for (i in months.indices) load(prior, i)
        ledger(prior).commit(boundaries.indices.map(::evidence), effectiveEnd)
        val priorRuntime = runtime()
        val priorCache = PineTargetCache()
        evaluate(join(prior), effectiveEnd, priorRuntime, priorCache)
        ledger(prior).record(revisions, effectiveEnd)
        val revised = join(prior)
        checkPath("E older reference revised", revised, evaluate(revised, effectiveEnd, priorRuntime, priorCache))

        val interrupted = Snapshots()
        for (i in months.indices) load(interrupted, i)
        interrupted.interruptLedger = true
        assertFailsWith<IllegalStateException> { ledger(interrupted).commit(listOf(revisions, evidence(1)), effectiveEnd) }
        assertTrue(ledger(interrupted).snapshot().isEmpty())
        interrupted.interruptLedger = false
        ledger(interrupted).commit(listOf(revisions, evidence(1)), effectiveEnd)
        val recovered = join(interrupted)
        checkPath("F crash recovery", recovered, evaluate(recovered, effectiveEnd, runtime(), PineTargetCache()))

        val peerRuntime = runtime()
        val peerCache = PineTargetCache()
        val before = target(reference, effectiveEnd).mapIndexed { i, bar -> if (i == 4) bar.copy(close = bar.close + 10) else bar }
        evaluate(reference, effectiveEnd, peerRuntime, peerCache, before, fingerprint = 12L)
        checkPath("G peer history revision", reference, evaluate(reference, effectiveEnd, peerRuntime, peerCache))
    }
}
