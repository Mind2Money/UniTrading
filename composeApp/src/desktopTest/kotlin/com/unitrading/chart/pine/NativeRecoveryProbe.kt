package com.unitrading.chart.pine

import com.unitrading.DesktopSnapshotStore
import com.unitrading.broker.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlin.time.Instant

/** A subprocess fixture. The parent can kill it before or after the real snapshot store replaces a file. */
internal object NativeRecoveryProbe {
    private val frame = Timeframe.M1
    private val product = FuturesProductId("CME", "MES", "America/Chicago")
    private fun ms(value: String) = Instant.parse(value).toEpochMilliseconds()
    private fun month(id: Long, name: String, expiry: String) = LocalDate.parse(expiry).let { date ->
        DatedFuturesContract(product, BrokerFuturesId("recovery-fixture", 1, 10 + id, id, name), date.year,
            date.month.ordinal + 1, date, cmeIndexLastTradeAt(date), 2, 25L, 5.0, "USD", true)
    }
    private val old = month(13, "MESZ6", "2026-12-18")
    private val next = month(14, "MESH7", "2027-03-19")
    private val day = LocalDate.parse("2026-12-14")
    private val referenceDay = LocalDate.parse("2026-12-11")
    private val cut = ms("2026-12-13T23:00:00Z")
    private val now = cut + 10 * frame.millis
    private val roll = FuturesRollBoundary(old, next, cut, day, referenceDay, "CME_CALENDAR", "process-fixture")
    private val timeline = FuturesTimeline(old, listOf(roll))
    private val oldBar = Candle(cut - frame.millis, 550_000, 550_025, 549_975, 550_000, 10)
    private val nextBar = Candle(cut, 550_500, 550_525, 550_475, 550_500, 14)
    private val confirmedTail = nextBar.copy(timeMs = cut + frame.millis, open = 550_500, high = 550_575, close = 550_550)
    private val repair = nextBar.copy(close = 550_525, volume = 17)

    private fun quote(who: DatedFuturesContract, price: Long) = FuturesReferenceQuote(who.broker, referenceDay,
        FuturesReferencePriceType.DAILY_CLOSE, price, "ETH", "process-fixture", cut - 1)
    private val rollEvidence = FuturesRollEvidence(roll, quote(old, oldBar.close), quote(next, nextBar.close))

    fun projectAfterRoll(input: List<Candle>): NativeFuturesProjection {
        val middle = input.size / 2
        val offset = cut - input[middle].timeMs
        val dated = input.mapIndexed { index, original ->
            val bar = original.copy(timeMs = original.timeMs + offset)
            if (index < middle) {
                DatedFuturesBar(old.broker, bar, referenceDay, bar.timeMs + frame.millis,
                    cut - middle * frame.millis, "verified-pre-roll-fixture")
            } else {
                DatedFuturesBar(next.broker, bar, day, bar.timeMs + frame.millis, cut, "verified-post-roll-fixture")
            }
        }
        val after = dated.last().availableAt
        val accepted = NativeFuturesHistory(timeline, dated, frame, emptyList(),
            listOf(FuturesRollRecord(1L, rollEvidence, cut))).project(frame, NativeFuturesMode.BACK_ADJUSTED, after)
        check(accepted.adjustmentComplete && accepted.active == next && accepted.candles.size == input.size)
        check(accepted.candles.first().close == input.first().close + rollEvidence.difference)
        check(accepted.candles.last().close == input.last().close)
        return accepted
    }

    private class Disk(directory: Path, private val pause: String?) : CandleCacheStore {
        private val snapshot = DesktopSnapshotStore(directory)
        private val marker = directory.resolve("writer-at-cut")
        override suspend fun read(key: String) = snapshot.read(key)
        override suspend fun write(key: String, value: String) {
            val target = if (key == "rolls") "ledger" else "raw"
            if (pause == "$target-before") stopAt("$target-before")
            snapshot.write(key, value)
            if (pause == "$target-after") stopAt("$target-after")
        }
        private fun stopAt(markerValue: String) {
            Files.writeString(marker, markerValue)
            CountDownLatch(1).await()
        }
    }

    private fun cache(disk: Disk) = CandleCache(disk, "process-fixture", provenance = "verified", requireExplicitCoverage = true)

    private suspend fun write(cache: CandleCache, owner: DatedFuturesContract, row: Candle) =
        cache.saveRange(owner.broker.symbol to frame, listOf(row), CandleHistorySpan(row.timeMs, row.timeMs + frame.millis), now)

    suspend fun exercise(directory: Path, iteration: Long): Int {
        val disk = Disk(directory, null)
        val after = now + iteration
        val raw = cache(disk)
        write(raw, old, oldBar)
        write(raw, next, nextBar.copy(volume = nextBar.volume!! + iteration))
        val ledger = FuturesRollLedger(disk, "rolls")
        val correction = rollEvidence.copy(next = rollEvidence.next.copy(price = nextBar.close + iteration * 25,
            sourceRevision = "soak-$iteration", availableAt = after))
        val written = ledger.record(correction, after)
        check(written == ledger.record(correction, after))
        val restored = FuturesRollLedger(disk, "rolls").snapshot()
        check(timeline.priceBasis(restored, NativeFuturesMode.BACK_ADJUSTED, after).offset(old.broker) == 500 + iteration * 25)
        return restored.size
    }

    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        require(args.size == 2)
        val (mode, path) = args
        val disk = Disk(Path.of(path), mode.takeIf { it.endsWith("-before") || it.endsWith("-after") })
        val raw = cache(disk)
        val ledger = FuturesRollLedger(disk, "rolls")
        when (mode) {
            "seed" -> { write(raw, old, oldBar); write(raw, next, nextBar); write(raw, next, confirmedTail); Unit }
            "ledger-before", "ledger-after" -> { ledger.record(rollEvidence, now); error("Writer passed the crash rendezvous") }
            "raw-before", "raw-after" -> { write(raw, next, repair); error("Writer passed the crash rendezvous") }
            "inspect" -> {
                val oldSaved = raw.history(old.broker.symbol to frame, now).candles.single()
                val nextRows = raw.history(next.broker.symbol to frame, now).candles
                val nextSaved = nextRows.first()
                check(oldSaved == oldBar && nextSaved in listOf(nextBar, repair) && nextRows.last() == confirmedTail)
                val ledgerRows = ledger.snapshot()
                check(ledgerRows.isEmpty() || ledgerRows.single().evidence == rollEvidence)
                val data = NativeFuturesHistory(timeline, listOf(
                    DatedFuturesBar(old.broker, oldSaved, referenceDay, cut, cut - 2 * frame.millis, "raw-fixture"),
                    DatedFuturesBar(next.broker, nextSaved, day, cut + frame.millis, cut, "raw-fixture"),
                    DatedFuturesBar(next.broker, confirmedTail, day, cut + 2 * frame.millis, cut, "raw-fixture")),
                    frame, emptyList(), ledgerRows)
                val bars = data.project(frame, NativeFuturesMode.BACK_ADJUSTED, now).candles
                val indicator = compilePine("//@version=6\nindicator(\"Fresh process\")\nplot(ta.sma(close, 2))")
                val instrument = Instrument("MES1!", "Recovery fixture", "Futures", 2, 25L, 1L)
                val result = runPine(indicator, bars, instrument, frame)
                val expected = if (ledgerRows.isEmpty()) nextRows.map(Candle::close) else listOf(oldBar.close + 500) + nextRows.map(Candle::close)
                check(bars.map { it.close } == expected)
                val average = result.plots.single().values.last()
                check(kotlin.math.abs(average - (nextSaved.close + confirmedTail.close) / 200.0) < 1e-9)
                println("ledger=${ledgerRows.size},rawClose=${nextSaved.close},rawVolume=${nextSaved.volume},projection=${bars.size},sma=$average")
            }
            else -> error("Unknown recovery mode")
        }
    }
}
