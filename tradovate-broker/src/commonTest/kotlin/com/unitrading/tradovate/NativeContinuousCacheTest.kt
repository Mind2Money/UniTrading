package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.*
import kotlin.time.Instant

class NativeContinuousCacheTest {
    private class Disk : CandleCacheStore {
        val files = linkedMapOf<String, String>()
        val writes = mutableListOf<String>()
        var stopBeforeIndex = false
        override suspend fun read(key: String) = files[key]
        override suspend fun write(key: String, value: String) {
            if (stopBeforeIndex && "-index-" in key) error("simulated interrupted index write")
            writes += key
            files[key] = value
        }
        override suspend fun keys(prefix: String) = files.keys.filter { it.startsWith(prefix) }
        override suspend fun delete(key: String) { files.remove(key) }
    }

    private val source = "fixture-rest/fixture-md"
    private val broker = "tradovate-demo-42"
    private val product = FuturesProductId("CME", "ES", "America/Chicago")
    private val dates = (1..5).map { LocalDate(2026, 6, it) }
    private val sessions = dates.map { requireNotNull(reviewedGlobexSession(product, it)) }
    private val calendar = FuturesExchangeCalendar("test-hours", sessions)
    private val now = Instant.parse("2026-06-06T03:00:00Z").toEpochMilliseconds()
    private val start = nativeDateStamp(dates.first())
    private val end = nativeDateStamp(dates.last()) + Timeframe.D1.millis
    private val series = NativeCacheSeries(broker, source, "ES1!", Timeframe.ofSeconds(7 * Timeframe.DAY))

    private fun month(id: Long, name: String, date: String): DatedFuturesContract {
        val expiry = LocalDate.parse(date)
        return DatedFuturesContract(product, BrokerFuturesId(broker, 8, id + 1_000, id, name), expiry.year,
            expiry.month.ordinal + 1, expiry, cmeIndexLastTradeAt(expiry), 6, 250_000, 50.0, "USD", true)
    }

    private val months = listOf(month(20, "ESM6", "2026-06-19"), month(21, "ESU6", "2026-09-18"), month(22, "ESZ6", "2026-12-18"))

    private fun roll(i: Int, day: Int, delta: Long, gen: Long, at: Long? = null): FuturesRollRecord {
        val old = months[i]
        val next = months[i + 1]
        val reference = sessions[day - 1]
        val cut = sessions[day]
        val boundary = FuturesRollBoundary(old, next, cut.opensAt, cut.tradingDate, reference.tradingDate,
            DAILY_CLOSE_VOLUME_ROLL, "daily-close-15/v1",
            ConfirmedFuturesVolume(reference.tradingDate, 100, 200, reference.closesAt, reference.closesAt))
        val revisionTime = at ?: reference.closesAt
        fun quote(month: DatedFuturesContract, price: Long) = FuturesReferenceQuote(month.broker, reference.tradingDate,
            FuturesReferencePriceType.DAILY_CLOSE, price, "ETH", "daily-${month.broker.contractId}-$gen", revisionTime, source,
            marketAvailableAt = reference.closesAt, revisionAvailableAt = at)
        return FuturesRollRecord(gen, FuturesRollEvidence(boundary, quote(old, 1000), quote(next, 1000 + delta)),
            revisionTime, supersedes = 1L.takeIf { at != null })
    }

    private fun history(cuts: List<FuturesRollRecord>, days: IntRange): NativeFuturesHistory {
        val timeline = FuturesTimeline(months.first(), cuts.distinctBy { it.evidence.boundary.effectiveAt }.map { it.evidence.boundary }, sessions.first())
        val rows = days.map { i ->
            val session = sessions[i]
            val owner = assertNotNull(timeline.forDate(session.tradingDate))
            val t = nativeDateStamp(session.tradingDate)
            val price = 1000 + owner.broker.contractId * 50 + i
            DatedFuturesBar(owner.broker, Candle(t, price, price + 12, price - 9, price + 1, 10L + i),
                session.tradingDate, session.closesAt, session.opensAt, "L1-${owner.broker.contractId}", session.closesAt)
        }
        return NativeFuturesHistory(timeline, rows, Timeframe.D1, emptyList(), cuts,
            coverage = CandleHistorySpan(rows.first().candle.timeMs, rows.last().candle.timeMs + Timeframe.D1.millis))
    }

    private suspend fun cycle(cache: NativeContinuousCache, data: NativeFuturesHistory, withWrites: Boolean = true,
        key: NativeCacheSeries = series): NativeCacheCycle {
        val cycle = NativeCacheCycle(cache, key, cache.index(key))
        if (withWrites) for (row in data.sourceBars) {
            val owner = months.single { it.broker == row.contract }
            val t = row.candle.timeMs
            cycle.writes += NativeCacheWrite(owner, CandleHistorySpan(t, t + Timeframe.D1.millis),
                listOf(row.candle), nativeCacheDigest(row.sourceRevision), calendar)
        }
        return cycle
    }

    @Test fun disconnectedProjectionPriceAndProvenanceMatchAnIndependentBarOracle() {
        val records = listOf(roll(0, 2, 65, 1), roll(1, 4, -90, 2))
        val source = history(records, 1..4)
        val first = sessions[0]
        val raw = Candle(start, -500, -498, -509, -507, 17)
        val normalized = raw.shiftPrices(20)
        val prefix = OfficialReferenceHistory("@ES", months[0].broker, 180, first.closesAt, "fixture-basis",
            listOf(OfficialReferenceBar(normalized, first.tradingDate, first.opensAt, first.closesAt, raw, 20, "wire-v1")),
            901L, first.tradingDate, sessions[1], listOf(CandleHistorySpan(start, start + Timeframe.D1.millis)))
        val data = source.copy(official = prefix, coverage = CandleHistorySpan(start, end))
        val gap = CandleHistorySpan(start + 2 * Timeframe.D1.millis, start + 3 * Timeframe.D1.millis)
        val broken = data.copy(missing = listOf(gap))
        for (mode in listOf(NativeFuturesMode.UNADJUSTED, NativeFuturesMode.BACK_ADJUSTED)) {
            val offsets = if (mode == NativeFuturesMode.BACK_ADJUSTED) listOf(180 + 65 - 90L, -25L, -90L, -90L, 0L) else List(5) { 0L }
            val baseline = listOf(normalized) + source.sourceBars.map { it.candle }
            val expected = baseline.mapIndexed { i, row -> row.shiftPrices(offsets[i]) }
            val projected = data.chartProjection(Timeframe.D1, mode, now)
            assertEquals(expected, projected.candles)
            for ((i, candle) in projected.candles.withIndex()) {
                assertEquals(dates[i], nativeUtcDate(candle.timeMs))
                assertEquals(baseline[i].volume, candle.volume)
                assertEquals(if (i == 0) null else source.sourceBars[i-1].contract, data.origin(candle)?.broker)
            }
            assertEquals(prefix.fingerprint, data.cachedReference(Timeframe.D1, now)?.fingerprint)
            assertEquals(listOf(requireNotNull(data.coverage)), projected.verifiedCoverage)
            val partial = broken.chartProjection(Timeframe.D1, mode, now)
            assertEquals(expected.drop(3), partial.candles)
            assertEquals(gap.end, partial.connected?.start)
            assertEquals(listOf(gap), partial.gaps)
            assertTrue(broken.chartProjection(series.frame, mode, now).candles.isEmpty())
            assertEquals(expected, data.chartProjection(Timeframe.D1, mode, now).candles)
        }
        val saved = requireNotNull(data.cachedReference(Timeframe.D1, now))
        assertEquals(20L, saved.segments.single().normalization)
        assertEquals(-25L, saved.rollOffset)
        assertEquals(180L, saved.bridgeOffset)
        assertEquals("wire-v1", saved.segments.single().rawDigest)
        val far = saved.copy(segments = listOf(saved.segments.single().copy(span = CandleHistorySpan(gap.end, end))))
        assertEquals(2, requireNotNull(saved.merge(far)).ranges.size)
        assertNull(saved.merge(far.copy(fingerprint = "another-proof")))
        assertNull(saved.merge(far.copy(officialId = 999)))
    }

    @Test fun corruptThousandPointLegacyOrRestampedPreviewCannotReplaceRawFacts() = runTest {
        val disk = Disk()
        val cache = NativeContinuousCache(disk, 50_000)
        val source = history(emptyList(), 0..4)
        val key = series.copy(frame = Timeframe.D1)
        val rows = source.sourceBars.map { it.candle }
        val mode = NativeFuturesMode.BACK_ADJUSTED
        cache.commit(cycle(cache, source, key = key), source, mode, now, rows) { true }
        val index = assertNotNull(cache.index(key))
        val p = assertNotNull(cache.preview(index, mode, now))
        val bogus = p.copy(candles = p.candles.map { it.shiftPrices(1_000_000_000L) })
        assertNull(cache.preview(index.copy(preview = bogus, alternatePreview = null), mode, now))
        val chunks = disk.files.filterKeys { it != key.manifestKey }
        val payload = kotlinx.serialization.json.Json.encodeToString(index.copy(schemaVersion = 1, preview = bogus))
        disk.files[key.manifestKey] = "${nativeCacheDigest(payload)}\n$payload"
        assertNull(NativeContinuousCache(disk, 50_000).index(key))
        assertTrue(chunks.isNotEmpty() && chunks.all { (k, v) -> disk.files[k] == v })
        cache.commit(cycle(cache, source, key = key), source, mode, now, rows) { true }
        assertEquals(rows, cache.preview(requireNotNull(cache.index(key)), mode, now)?.candles)
    }

    @Test fun knownClosureUnknownHoursZeroVolumeAndGenuinePriceGapHaveDifferentEvidence() {
        val hole = sessions[1]
        val absent = run {
            val bars = sessions.filter { it != hole }.map { Candle(it.opensAt, 0, 2, -5, -4, 10) }
            unobservedSessions(calendar, Timeframe.H1, CandleHistorySpan(sessions.first().opensAt, sessions.last().closesAt), bars, now)
        }
        assertEquals(listOf(CandleHistorySpan(hole.opensAt, hole.closesAt)), absent)
        assertTrue(unobservedSessions(calendar, Timeframe.H1, absent.single(), emptyList(), now, setOf(hole.tradingDate)).isEmpty())
        val calendarWithUnknown = FuturesExchangeCalendar("exchange", sessions.filter { it != hole }, setOf(hole.tradingDate))
        val checked = scopedNativeSessions(product, calendarWithUnknown, dates.first(), dates.last())
        assertTrue(hole.tradingDate in checked.unknownTradingDates)
        val data = history(emptyList(), 0..4)
        val overnight = data.sourceBars.mapIndexed { i, row -> if (i < 2) row else row.copy(candle = row.candle.shiftPrices(5_000_000_000L)) }
        assertEquals(overnight.map { it.candle }, data.copy(sourceBars = overnight).chartProjection(Timeframe.D1,
            NativeFuturesMode.BACK_ADJUSTED, now).candles)
    }

    @Test fun officialPrefixRepeatsSafelyAcrossTwoDatedRollsAndAggregatesOnTheSourceFrame() {
        val rolls = listOf(roll(0, 2, 65, 1), roll(1, 4, -90, 2))
        val data = history(rolls, 1..4)
        val early = Candle(start, -20, -8, -30, -11, 16)
        val first = sessions.first()
        val official = OfficialReferenceHistory("@ES", months[0].broker, 180, first.closesAt, "verified-source",
            listOf(OfficialReferenceBar(early, first.tradingDate, first.opensAt, first.closesAt)))
        val hybrid = data.copy(official = official, coverage = CandleHistorySpan(start, end))
        assertNull(hybrid.origin(early))
        assertTrue(hybrid.project(Timeframe.D1, NativeFuturesMode.BACK_ADJUSTED, first.closesAt - 1).candles.isEmpty())
        for (mode in listOf(NativeFuturesMode.UNADJUSTED, NativeFuturesMode.BACK_ADJUSTED)) {
            val daily = hybrid.project(Timeframe.D1, mode, now).candles
            val adjusted = mode == NativeFuturesMode.BACK_ADJUSTED
            assertEquals(early.shiftPrices(if (adjusted) 180 + 65 - 90 else 0), daily.first())
            assertEquals(data.sourceBars.last().candle, daily.last())
            assertEquals(5, daily.map { it.timeMs }.distinct().size)
            assertEquals(66L, daily.sumOf { requireNotNull(it.volume) })
            val aggregate = Candle(start, daily.first().open, daily.maxOf { it.high }, daily.minOf { it.low },
                daily.last().close, daily.sumOf { requireNotNull(it.volume) })
            for (frame in listOf(Timeframe.ofSeconds(7 * Timeframe.DAY), Timeframe.ofSeconds(30 * Timeframe.DAY)))
                assertEquals(aggregate, hybrid.project(frame, mode, now).candles.single())
            assertEquals(daily, hybrid.copy(records = rolls + rolls).project(Timeframe.D1, mode, now).candles)
        }
    }

    @Test fun unchangedBlocksSurviveSingleAndMultipleRollsAndMatchFullRebuildInBothModes() = runTest {
        for (deltas in listOf(20L to -5L, 0L to 9L, -40L to 0L)) {
            val disk = Disk()
            val cache = NativeContinuousCache(disk, 2500)
            val a = roll(0, 2, deltas.first, 1)
            val b = roll(1, 4, deltas.second, 2)
            val old = history(emptyList(), 0..1)
            cache.commit(cycle(cache, old), old, NativeFuturesMode.BACK_ADJUSTED, sessions[1].closesAt,
                old.project(Timeframe.D1, NativeFuturesMode.BACK_ADJUSTED, now).candles) { true }
            val first = assertNotNull(cache.index(series))
            val previousBlocks = first.blocks.map { series.chunkKey(it.digest) }
            val firstRoll = history(listOf(a), 2..3)
            cache.commit(cycle(cache, firstRoll), firstRoll, NativeFuturesMode.BACK_ADJUSTED, sessions[3].closesAt) { true }
            assertEquals(deltas.first, cache.index(series)?.blocks?.first()?.adjustment)
            val last = history(listOf(a, b), 4..4)
            val full = history(listOf(a, b), 0..4)
            cache.commit(cycle(cache, last), last, NativeFuturesMode.BACK_ADJUSTED, now,
                full.project(series.frame, NativeFuturesMode.BACK_ADJUSTED, now).candles) { true }
            val restarted = NativeContinuousCache(disk, 2500)
            val index = assertNotNull(restarted.index(series))
            assertEquals(months.last().broker, index.active.broker)
            assertEquals(listOf(deltas.first + deltas.second, deltas.first + deltas.second, deltas.second, deltas.second, 0L),
                index.blocks.map { it.adjustment })
            assertTrue(previousBlocks.all { key -> disk.writes.count { it == key } == 1 })
            val readCycle = cycle(restarted, full, withWrites = false)
            val rebuilt = full.sourceBars.map { row ->
                val owned = months.single { it.broker == row.contract }
                val rows = restarted.read(readCycle, owned, CandleHistorySpan(start, end), nativeCacheDigest(row.sourceRevision), calendar).rows
                row.copy(candle = rows.single { it.timeMs == row.candle.timeMs })
            }
            for (mode in listOf(NativeFuturesMode.UNADJUSTED, NativeFuturesMode.BACK_ADJUSTED)) {
                for (frame in listOf(Timeframe.D1, Timeframe.ofSeconds(7 * Timeframe.DAY), Timeframe.ofSeconds(30 * Timeframe.DAY))) {
                    val fullProjection = full.project(frame, mode, now)
                    assertTrue(fullProjection.candles.isNotEmpty())
                    assertEquals(fullProjection, full.copy(sourceBars = rebuilt).project(frame, mode, now))
                    assertEquals(60L, fullProjection.candles.sumOf { it.volume ?: 0 })
                }
            }
            val hashes = disk.files.toMap()
            val requests = disk.writes.size
            restarted.commit(cycle(restarted, last, withWrites = false), last, NativeFuturesMode.BACK_ADJUSTED, now) { true }
            assertEquals(hashes, disk.files)
            assertEquals(requests, disk.writes.size)
            assertEquals(0L, full.project(Timeframe.D1, NativeFuturesMode.BACK_ADJUSTED, sessions.first().closesAt).historyRevision)
            assertEquals(full.sourceBars.first().candle, full.project(Timeframe.D1, NativeFuturesMode.BACK_ADJUSTED,
                sessions.first().closesAt).candles.single())
            println("NATIVE_CACHE_DIFFERENTIAL deltas=$deltas sourceBars=${rebuilt.size} unchangedFiles=${previousBlocks.size} weekly+monthly=PASS")
        }
    }

    @Test fun offlineRollCarriesEarlierVerifiedOffsetsEvenWhenTheNewWindowStartsLater() = runTest {
        val disk = Disk()
        val cache = NativeContinuousCache(disk, 2500)
        val a = roll(0, 2, 20, 1)
        val b = roll(1, 4, -8, 2)
        val before = history(listOf(a), 0..3)
        cache.commit(cycle(cache, before), before, NativeFuturesMode.BACK_ADJUSTED, sessions[3].closesAt) { true }
        val suffix = history(listOf(a, b), 4..4).copy(
            timeline = FuturesTimeline(months[1], listOf(b.evidence.boundary), sessions[3]), records = listOf(b))
        cache.commit(cycle(cache, suffix), suffix, NativeFuturesMode.BACK_ADJUSTED, now, authoritative = listOf(a, b)) { true }
        val updated = assertNotNull(cache.index(series))
        assertEquals(listOf(12L, 12L, -8L, -8L, 0L), updated.blocks.map { it.adjustment })
        assertEquals(2, updated.applied.size)
        assertEquals(5, disk.writes.count { "-block-" in it })
    }

    @Test fun revisionsInvalidateChangedOwnershipAndRawStampsButCloseCorrectionsKeepSourceFiles() = runTest {
        val disk = Disk()
        val cache = NativeContinuousCache(disk, 2500)
        val a = roll(0, 2, 20, 1)
        val original = history(listOf(a), 0..4)
        cache.commit(cycle(cache, original), original, NativeFuturesMode.BACK_ADJUSTED, now) { true }
        val before = assertNotNull(cache.index(series))
        val correction = roll(0, 2, 25, 2, now - 1000)
        val updated = history(listOf(a, correction), 0..4)
        cache.commit(cycle(cache, updated, withWrites = false), updated, NativeFuturesMode.BACK_ADJUSTED, now) { true }
        val after = assertNotNull(cache.index(series))
        assertNotEquals(before.ledger, after.ledger)
        assertEquals(before.blocks.map { it.digest }, after.blocks.map { it.digest })
        assertEquals(25L, after.blocks.first().adjustment)
        val changed = history(listOf(roll(0, 1, 20, 1)), 0..4)
        val moved = changed.sourceBars[1]
        val cycle = cycle(cache, changed, withWrites = false)
        val range = CandleHistorySpan(moved.candle.timeMs, moved.candle.timeMs + Timeframe.D1.millis)
        assertTrue(cache.read(cycle, months[1], range, nativeCacheDigest(moved.sourceRevision), calendar).rows.isEmpty())
        assertTrue(cache.read(cycle, months[0], CandleHistorySpan(start, end), "badd00d", calendar).rows.isEmpty())
        cache.commit(cycle, changed, NativeFuturesMode.BACK_ADJUSTED, now) { true }
        assertTrue(assertNotNull(cache.index(series)).blocks.none { it.span.start == moved.candle.timeMs })
    }

    @Test fun damagedBlocksAndInterruptedPublicationDoNotPoisonThePriorManifest() = runTest {
        val disk = Disk()
        val cache = NativeContinuousCache(disk, 2500)
        val prior = history(emptyList(), 0..1)
        cache.commit(cycle(cache, prior), prior, NativeFuturesMode.UNADJUSTED, now,
            prior.project(series.frame, NativeFuturesMode.UNADJUSTED, now).candles) { true }
        val index = assertNotNull(cache.index(series))
        assertNotNull(cache.preview(index, NativeFuturesMode.UNADJUSTED, now))
        assertNull(cache.preview(index, NativeFuturesMode.BACK_ADJUSTED, now))
        assertNull(cache.index(series.copy(market = "another-md")))
        assertNull(cache.index(series.copy(broker = "tradovate-live-42")))
        disk.stopBeforeIndex = true
        val update = history(emptyList(), 0..2)
        assertFailsWith<IllegalStateException> {
            cache.commit(cycle(cache, update), update, NativeFuturesMode.UNADJUSTED, now) { true }
        }
        assertEquals(index, cache.index(series))
        disk.stopBeforeIndex = false
        val broken = index.blocks.first()
        disk.files[series.chunkKey(broken.digest)] = "corrupt"
        val repair = cycle(cache, prior)
        assertTrue(cache.read(repair, broken.source, broken.span, broken.l1Stamp, calendar).rows.isEmpty())
        cache.commit(repair, prior, NativeFuturesMode.UNADJUSTED, now) { true }
        assertEquals(1, cache.read(cycle(cache, prior), broken.source, broken.span, broken.l1Stamp, calendar).rows.size)
        disk.files[series.manifestKey] = "invalid index"
        assertNull(cache.index(series))
    }

    @Test fun rawDiskCoverageStopsBeforeFormingBarAndExtendsWhenItCloses() = runTest {
        val disk = Disk()
        val first = sessions.first().opensAt
        val hour = Timeframe.H1.millis
        var clock = first + 2 * hour + hour / 2
        val requests = mutableListOf<CandleHistorySpan>()
        val month = months.first()
        val cache = NativeRawCandleCache(disk, broker, { clock }, { source }, null) { _, _, from, until ->
            requests += CandleHistorySpan(from, until)
            HistoricalRangeResult((0..3).map { Candle(first + it * hour, 1000, 1010, 990, 1000, 12) }
                .filter { it.timeMs in from until until }, cacheable = true)
        }
        val initial = cache.read(month, Timeframe.H1, calendar, CandleHistorySpan(first, clock), trackDiskIdentity = true)
        assertNotNull(initial.diskStamp)
        assertEquals(listOf(first, first + hour), initial.result.candles.map { it.timeMs })
        assertEquals(listOf(CandleHistorySpan(first, first + 2 * hour)), initial.diskCoverage)

        clock += hour
        val after = cache.read(month, Timeframe.H1, calendar, CandleHistorySpan(first, clock), trackDiskIdentity = true)
        assertEquals(first + 2 * hour, requests.last().start)
        assertEquals(listOf(first, first + hour, first + 2 * hour), after.result.candles.map { it.timeMs })
        assertEquals(listOf(CandleHistorySpan(first, first + 3 * hour)), after.diskCoverage)
    }

    @Test fun productHistoryAndPrefetchWindowsAreIndependentlyConfigured() {
        for (root in listOf("ES", "MES", "NQ", "MNQ", "GC", "CL")) {
            val spec = assertNotNull(nativeFuturesRule(root))
            val days = when (root) { "GC" -> 150; "CL" -> 45; else -> 120 }
            assertEquals(days, spec.historyLookbackDays)
            assertEquals(days, spec.recentPrefetchDays)
            assertEquals(15, spec.rollLookbackTradingDays)
            assertEquals(root == "CL", spec.allowsNonPositiveHistory)
            assertEquals(root == "GC", spec.requiresFirstNotice)
        }
        val es = assertNotNull(nativeFuturesRule("ES")).copy(recentPrefetchDays = 7)
        assertEquals(120, es.historyLookbackDays)
        assertEquals(7, es.recentPrefetchDays)
    }
}
