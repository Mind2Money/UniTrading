package com.unitrading.chart.pine

import com.unitrading.app.KxzArchiveInput
import com.unitrading.app.jvmReplayArchive
import com.unitrading.broker.Candle
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateCmeElectronicBars
import com.unitrading.chart.replayChartBars
import java.io.File
import java.time.Instant
import java.util.zip.ZipFile
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Reuses the desktop replay decoder with the released IQFeed archive, never a broker simulation. */
class PineCmeArchiveTest {
    private val symbols = listOf("ES", "MES", "NQ", "MNQ")
    private fun instrument(symbol: String) = Instrument("@$symbol", symbol, "Futures", 2,
        tickSize = 25, tickValueMicrosPerLot = 1, isContinuous = true)
    private fun at(text: String) = Instant.parse("${text}Z").toEpochMilli()
    private fun compile(body: String) = compilePine("//@version=6\nindicator(\"CME archive conformance\")\n${body.trimIndent()}")

    private class Archive(packageFile: File) : AutoCloseable {
        private val zip = ZipFile(packageFile)
        private val inputs = mutableMapOf<String, ByteArray>()
        val reader = jvmReplayArchive { name ->
            val entry = zip.getEntry("UniTrading/replay-data/$name") ?: return@jvmReplayArchive null
            val bytes = inputs.getOrPut(name) {
                zip.getInputStream(entry).use { it.readBytes() }.also { data ->
                    println("CME archive member $name SHA-256 ${pineAuditHash(data)}")
                }
            }
            object : KxzArchiveInput {
                override val length = bytes.size.toLong()
                override fun read(offset: Long, size: Int) = bytes.copyOfRange(offset.toInt(), offset.toInt() + size)
                override fun close() = Unit
            }
        }
        override fun close() = zip.close()
    }

    private fun archive(): Archive {
        val path = System.getenv("UNITRADING_PINE_CME_ARCHIVE").orEmpty()
        assumeTrue("The distributed IQFeed replay archive is required", path.isNotBlank())
        return Archive(File(path))
    }

    private suspend fun Archive.minutes(symbol: String, from: String, to: String): List<Candle> {
        val sample = reader.read("@$symbol", Timeframe.M1, 2, CandleHistorySpan(at(from), at(to)))
        assertNull(sample.warning, symbol)
        assertTrue(sample.history.coverage.isNotEmpty(), symbol)
        return sample.history.candles
    }

    @Test fun equityContractsAlignAtDstAndThanksgivingInThePublishedArchive() = runTest {
        archive().use { archive ->
            for ((open, end) in listOf("2026-03-08T22:00:00" to "2026-03-08T22:06:00",
                "2026-11-01T23:00:00" to "2026-11-01T23:06:00")) {
                val series = symbols.map { archive.minutes(it, open, end) }
                for (sample in series) assertEquals(List(6) { at(open) + it * Timeframe.M1.millis }, sample.map(Candle::timeMs))
            }
            val halt = at("2026-11-26T18:00:00")
            val reopen = at("2026-11-26T23:00:00")
            val earlyClose = at("2026-11-27T18:15:00")
            val holiday = symbols.associateWith { archive.minutes(it, "2026-11-25T23:00:00", "2026-11-27T22:00:00") }
            for ((symbol, sample) in holiday) {
                assertEquals(2_295, sample.size, symbol)
                assertTrue(sample.none { it.timeMs in halt until reopen }, symbol)
                assertEquals(earlyClose - Timeframe.M1.millis, sample.last().timeMs)
                // The archive includes ETH prints on the skipped RTH date.
                val regular = replayChartBars(sample, sample.lastIndex, Timeframe.M1, Timeframe.M1, "@$symbol", true)
                val open = at("2026-11-27T14:30:00")
                assertEquals(sample.filter { it.timeMs in open until earlyClose }, regular, symbol)
                assertEquals(earlyClose - Timeframe.M1.millis, regular.last().timeMs)
                val dated = archive.reader.read("${symbol}Z6", Timeframe.M1, 2,
                    CandleHistorySpan(reopen, earlyClose))
                assertTrue(dated.history.candles.isEmpty(), "Continuous archives must not be routed to dated contracts")
            }
            for ((normal, micro) in listOf("ES" to "MES", "NQ" to "MNQ")) {
                val base = holiday.getValue(normal).takeLast(30)
                val other = holiday.getValue(micro).takeLast(30)
                assertEquals(base.map(Candle::timeMs), other.map(Candle::timeMs))
                val cross = PineSecurityContext(emptyMap(), electronic = true, instruments = listOf(instrument(micro)),
                    crossFeeds = mapOf(("@$micro" to Timeframe.M1) to other))
                val output = runPine(compile("plot(request.security(\"CME_MINI:${micro}1!\", \"1\", close))"),
                    base, instrument(normal), Timeframe.M1, security = cross)
                assertEquals(other.map { it.close / 100.0 }, output.plots.single().values.toList())
                assertEquals(setOf("@$micro" to Timeframe.M1), cross.crossRequested)
            }
            println("CME IQFeed: 4 symbols, 2 DST opens, 2 aligned pairs, Thanksgiving halt and early close")
        }
    }

    @Test fun replayPublishesTheShortFinalHourOnlyAtTheVerifiedCmeClose() = runTest {
        archive().use { archive ->
            val chart = archive.minutes("MES", "2026-11-27T17:00:00", "2026-11-27T18:15:00")
            val hourly = aggregateCmeElectronicBars(chart, Timeframe.H1, chart.first().timeMs)
            assertEquals(2, hourly.size)
            val close = at("2026-11-27T18:15:00")
            val source = compile("plot(request.security(\"\", \"60\", close, lookahead=barmerge.lookahead_off))")
            fun run(cutoff: Long): Double {
                val revealed = chart.filter { it.timeMs + Timeframe.M1.millis <= cutoff }
                val replay = PineSecurityContext(mapOf(Timeframe.H1 to hourly), electronic = true, replay = true, asOf = cutoff)
                return runPine(source, revealed, instrument("MES"), Timeframe.M1, security = replay).plots.single().values.last()
            }
            assertEquals(hourly.first().close / 100.0, run(close - 1))
            assertEquals(hourly.last().close / 100.0, run(close))

            val days = archive.reader.read("@MES", Timeframe.D1, 2,
                CandleHistorySpan(at("2026-11-23T00:00:00"), at("2026-12-01T00:00:00"))).history.candles
            assertEquals(listOf(23, 24, 25, 27, 30).map { at("2026-11-${it}T00:00:00") }, days.map(Candle::timeMs))
            val week = pineAggregateCalendar(days.dropLast(1), requireNotNull(pineParseResolution("1W")), "@MES", false, close, 1)
            assertEquals(close, week.single().window.end)
            val overnight = archive.minutes("MES", "2026-11-25T23:00:00", "2026-11-26T00:00:00")
            val clock = runPine(compile("plot(time_tradingday)\nplot(time_close(\"1W\"))"), overnight,
                instrument("MES"), Timeframe.M1, security = PineSecurityContext(emptyMap(), electronic = true))
            assertEquals(at("2026-11-27T00:00:00").toDouble(), clock.plots[0].values.last())
            assertEquals(close.toDouble(), clock.plots[1].values.last())

            val throughNovember = archive.reader.read("@MES", Timeframe.D1, 2,
                CandleHistorySpan(at("2026-11-01T00:00:00"), at("2026-12-01T00:00:00")))
            assertNull(throughNovember.warning)
            val monthClose = at("2026-11-30T22:00:00")
            val month = pineAggregateCalendar(throughNovember.history.candles, requireNotNull(pineParseResolution("1M")),
                "@MES", false, monthClose, 1).single()
            assertEquals(at("2026-11-01T23:00:00"), month.window.start)
            assertEquals(monthClose, month.window.end)
            assertEquals(days.last().close, month.candle.close)
        }
    }
}
