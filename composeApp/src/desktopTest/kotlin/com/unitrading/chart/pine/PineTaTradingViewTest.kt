package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import org.junit.Assume.assumeTrue
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private const val CAPTURE_PRICE_DECIMALS = 9
private const val CAPTURE_PRICE_SCALE = 1_000_000_000.0
private val captureInstrument = taTestInstrument.copy(priceDecimals = CAPTURE_PRICE_DECIMALS)
private val outputWidth = pineTaProbes.sumOf { it.values.size }

internal fun pineTaReferenceManifest() = buildJsonArray {
    var offset = 0
    for (probe in pineTaProbes) {
        add(buildJsonObject {
            put("api", probe.api)
            put("output_offset", offset)
            put("setup", probe.setup)
            put("outputs", JsonArray(probe.values.map(::JsonPrimitive)))
            put("variants", buildJsonObject {
                for ((key, columns) in probe.declarationColumns()) put(key, JsonArray(columns.map(::JsonPrimitive)))
            })
        })
        offset += probe.values.size
    }
    check(offset == outputWidth)
}

private data class TaCapture(
    val kind: String,
    val confirmed: Boolean,
    val index: Int,
    val candle: Candle,
    val closeMs: Long,
    val outputs: DoubleArray,
)

private fun readTaCapture(lines: Sequence<String>): List<TaCapture> {
    val rows = lines.mapNotNull { line ->
        val marker = line.indexOf("$TV_TA_LOG_PREFIX|")
        if (marker < 0) return@mapNotNull null
        val cells = line.substring(marker).trim().trimEnd('"').split('|')
        require(cells.size == 11 + outputWidth) { "Invalid TA export column count at candle ${cells.getOrNull(3)}" }
        require(cells[1].removeSuffix("-clean") in listOf("daily", "weekly")) { "Unknown TA export timeframe" }
        require(cells[2] == "C" || cells[2] == "U") { "Unknown TA update status" }
        fun price(column: Int) = (cells[column].toDouble() * CAPTURE_PRICE_SCALE).roundToLong()
        val volume = cells[10].toDouble()
        require(volume.isNaN() || volume.isFinite() && volume >= 0 &&
            abs(volume - volume.roundToLong()) <= 5 * Math.ulp(volume)) {
            "Compare a symbol with integer volume because UniTrading stores whole units in Candle"
        }
        val candle = Candle(cells[4].toLong(), price(6), price(7), price(8), price(9),
            if (volume.isNaN()) null else volume.roundToLong())
        TaCapture(cells[1], cells[2] == "C", cells[3].toInt(), candle, cells[5].toLong(),
            DoubleArray(outputWidth) { cells[11 + it].toDouble() })
    }.toList()
    require(rows.isNotEmpty()) { "No $TV_TA_LOG_PREFIX records found in the Pine logs CSV" }
    var nextIndex = 0
    var previous: TaCapture? = null
    for (row in rows) {
        require(row.kind == rows.first().kind) { "Use one capture file per exporter" }
        require(row.index == nextIndex) { "Expected candle $nextIndex, received ${row.index}. Export the full log range." }
        require(row.closeMs > row.candle.timeMs) { "Invalid candle interval at $nextIndex" }
        previous?.let {
            require(if (it.confirmed) row.candle.timeMs > it.candle.timeMs else row.candle.timeMs == it.candle.timeMs) {
                "The export is out of order at candle $nextIndex"
            }
        }
        if (row.confirmed) nextIndex++
        previous = row
    }
    return rows
}

private class CaptureComparison(private val probe: PineTaProbe, private val offset: Int, private val frame: Timeframe) {
    var observations = 0
        private set
    var mismatches = 0
        private set
    var realtimeMismatches = 0
        private set
    var rollbackComparisons = 0
        private set
    private val differences = List(probe.values.size) { mutableListOf<String>() }
    private val mismatchCounts = IntArray(probe.values.size)
    private val finiteReferences = IntArray(probe.values.size)

    fun compare(rows: List<TaCapture>): List<String> {
        val script = compilePine(probe.source(includeMissing = !rows.first().kind.endsWith("-clean")))
        val confirmedPrefix = rows.takeWhile(TaCapture::confirmed)
        val history = confirmedPrefix.mapTo(mutableListOf(), TaCapture::candle)
        if (history.isNotEmpty()) {
            val result = runPine(script, history, captureInstrument, frame)
            for ((index, row) in confirmedPrefix.withIndex()) compare(row, result, index)
        }
        if (confirmedPrefix.size < rows.size) {
            val realtime = PineRealtimeSession(script, captureInstrument, frame, 0, 0, emptyMap())
            for (row in rows.drop(confirmedPrefix.size)) {
                val sample = history + row.candle
                val result = checkNotNull(realtime.update(sample, realtime = true, lastConfirmed = row.confirmed))
                compare(row, result, result.plots.first().values.lastIndex)
                val rebuilt = runPine(script, sample, captureInstrument, frame, lastBarConfirmed = row.confirmed)
                for (column in probe.values.indices) {
                    check(taValueMatches(rebuilt.plots[column].values.last(), result.plots[column].values.last())) {
                        "${probe.api} ${probe.values[column]} did not reproduce candle ${row.index} after rollback"
                    }
                    rollbackComparisons++
                }
                if (row.confirmed) history += row.candle
            }
        }
        return probe.values.mapIndexedNotNull { column, expression ->
            when {
                mismatchCounts[column] != 0 -> "${probe.api} $expression ${mismatchCounts[column]} mismatches. ${differences[column].joinToString(" | ")}"
                finiteReferences[column] == 0 -> "${probe.api} $expression has no finite TradingView reference observation in this capture"
                else -> null
            }
        }
    }

    private fun compare(row: TaCapture, result: PineResult, index: Int) {
        for (column in probe.values.indices) {
            val expected = row.outputs[offset + column]
            val actual = result.plots[column].values[index]
            observations++
            if (expected.isFinite()) finiteReferences[column]++
            if (!taValueMatches(expected, actual, absoluteTolerance = absoluteTolerance(row, column))) {
                mismatchCounts[column]++
                mismatches++
                if (!row.confirmed) realtimeMismatches++
                if (differences[column].size < 4) differences[column] += "bar ${row.index} expected $expected, got $actual"
            }
        }
    }

    private fun absoluteTolerance(row: TaCapture, column: Int): Double {
        val price = row.candle.close / CAPTURE_PRICE_SCALE
        val range = (row.candle.high - row.candle.low) / CAPTURE_PRICE_SCALE
        val volume = row.candle.volume
        // The export converts fractional prices to integer ticks. A one-ULP input difference
        // can be amplified by volume/range or by cancellation in TradingView's variance.
        val rounding = when {
            probe.api == "ta.iii" && range > 0 && volume != null -> 8 * Math.ulp(price) * volume / range
            probe.api == "ta.vwap()" && column >= 3 -> {
                val center = row.outputs[offset + 2]
                if (center.isFinite()) 4 * sqrt(Math.ulp(center * center)) else 0.0
            }
            probe.api == "ta.bbw()" && price != 0.0 -> 600 * sqrt(Math.ulp(price * price)) / abs(price)
            probe.api == "ta.correlation()" -> 5e-9
            else -> 0.0
        }
        return maxOf(1e-10, rounding)
    }
}

internal data class PineTaPlatformCapture(
    val mode: String,
    val confirmed: Int,
    val intrabar: Int,
    val failures: Map<String, List<String>>,
)

internal object PineTaTradingViewAudit {
    fun export(destination: File) {
        destination.mkdirs()
        val exporters = buildJsonArray {
            for (clean in listOf(false, true)) for (weekly in listOf(false, true)) {
                val name = "ta69-${if (weekly) "request-weekly" else "chart"}${if (clean) "-clean" else ""}.pine"
                val content = pineTaTradingViewProbe(weekly, includeMissing = !clean)
                File(destination, name).writeText(content)
                add(buildJsonObject {
                    put("file", name)
                    put("sha256", pineAuditHash(content.encodeToByteArray()))
                    put("history", if (weekly) "1W via request.security" else "chart timeframe")
                    put("missing_source", !clean)
                    put("supports_intrabar_export", !weekly)
                })
            }
        }
        val manifest = buildJsonObject {
            put("log_prefix", TV_TA_LOG_PREFIX)
            put("reference_status", "awaiting_platform_csv")
            put("exporters", exporters)
            put("fixed_log_columns", JsonArray(listOf("mode", "state", "bar_index", "time", "time_close",
                "open", "high", "low", "close", "volume").map(::JsonPrimitive)))
            put("probes", pineTaReferenceManifest())
        }
        File(destination, "manifest.json").writeText("$manifest\n")
    }

    fun compare(file: File, frame: Timeframe): PineTaPlatformCapture {
        val rows = file.useLines { readTaCapture(it) }
        val confirmed = rows.count(TaCapture::confirmed)
        require(confirmed >= 60) { "Export at least 60 contiguous confirmed candles" }
        val actualFrame = if (rows.first().kind.startsWith("weekly")) Timeframe.ofMinutes(10_080) else frame
        var offset = 0
        var observations = 0
        var mismatches = 0
        var realtimeMismatches = 0
        var rollbackComparisons = 0
        val errors = linkedMapOf<String, List<String>>()
        for (probe in pineTaProbes) {
            val comparison = CaptureComparison(probe, offset, actualFrame)
            comparison.compare(rows).takeIf { it.isNotEmpty() }?.let { errors[probe.api] = it }
            offset += probe.values.size
            observations += comparison.observations
            mismatches += comparison.mismatches
            realtimeMismatches += comparison.realtimeMismatches
            rollbackComparisons += comparison.rollbackComparisons
        }
        println("${rows.first().kind} ${file.name}: ${pineTaProbes.size} APIs, $outputWidth series, " +
            "${rows.count(TaCapture::confirmed)} closes, ${rows.count { !it.confirmed }} intrabar updates, " +
            "$observations comparisons, $mismatches mismatches ($realtimeMismatches on open-bar updates), " +
            "$rollbackComparisons incremental versus rebuild comparisons")
        return PineTaPlatformCapture(rows.first().kind, confirmed, rows.size - confirmed, errors)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        when (args.firstOrNull()) {
            "export" -> export(File(args.singleAfterCommand()))
            "compare" -> {
                require(args.size >= 3) { "compare <chart minutes> <CSV>..." }
                val frame = Timeframe.ofMinutes(args[1].toInt())
                val errors = args.drop(2).flatMap { compare(File(it), frame).failures.values.flatten() }
                check(errors.isEmpty()) { errors.joinToString("\n") }
            }
            else -> error("Use export <directory> or compare <chart minutes> <CSV>...")
        }
    }

    private fun Array<String>.singleAfterCommand(): String {
        require(size == 2) { "export <directory>" }
        return this[1]
    }
}

class PineTaTradingViewTest {
    @Test
    fun exportedLogsPreserveIntrabarUpdatesAndRequireContinuousHistory() {
        fun row(index: Int, confirmed: Boolean) =
            "2026-01-01T00:00:00Z,$TV_TA_LOG_PREFIX|daily|${if (confirmed) "C" else "U"}|$index|" +
                "${index * 60_000}|${(index + 1) * 60_000}|100|110|90|105|50" + "|NaN".repeat(outputWidth)
        val parsed = readTaCapture(sequenceOf("Date,Message", row(0, true), row(1, false), row(1, true)))
        assertEquals(listOf(0, 1, 1), parsed.map(TaCapture::index))
        assertEquals(listOf(true, false, true), parsed.map(TaCapture::confirmed))
        assertFailsWith<IllegalArgumentException> { readTaCapture(sequenceOf(row(1, true))) }
    }

    @Test
    fun missingNumericalOutputsDoNotPassThePlatformComparison() {
        val row = TaCapture("daily", true, 0, Candle(0, 100, 100, 100, 100), 60_000, doubleArrayOf(Double.NaN))
        val reference = CaptureComparison(PineTaProbe("reference-fixture", "", listOf("na")), 0, Timeframe.M1)
        assertTrue(reference.compare(listOf(row)).single().contains("no finite TradingView reference observation"))
    }

    // Local consistency check only. Both sides run in UniTrading. Keep these rows in memory,
    // separate from captured platform logs, so they can never count as TradingView evidence.
    @Test
    fun localCombinedAndPerFunctionEvaluationsAgreeForChartAndWeeklyWithMissingInputs() {
        val days = List(1_120) { i ->
            val mid = 11_000L + i * 327L % 439
            val volume = if (i % 37 == 0) 0L else i + 333L
            Candle(1_704_067_200_000L + i * 86_400_000L, mid - 50, mid + 100, mid - 80, mid + i % 4 * 20L, volume)
        }
        val symbol = taTestInstrument.copy(priceDecimals = 2)
        for (weekly in listOf(false, true)) for (missing in listOf(false, true)) {
            val source = pineTaTradingViewProbe(weekly, includeMissing = missing)
            val combined = runPine(compilePine(source), if (weekly) days else days.take(160), symbol, Timeframe.D1,
                security = PineSecurityContext(mapOf(Timeframe.D1 to days)))
            val rows = readTaCapture(combined.logs.asSequence().map { it.message })
            assertEquals(160, rows.size)
            val frame = if (weekly) Timeframe.ofMinutes(10_080) else Timeframe.D1
            var offset = 0
            for (probe in pineTaProbes) {
                val errors = CaptureComparison(probe, offset, frame).compare(rows)
                assertTrue(errors.isEmpty(), "weekly=$weekly missing=$missing ${probe.api}: $errors")
                offset += probe.values.size
            }
            assertEquals(outputWidth, offset)
        }
    }

    @Test
    fun comparesTradingViewExportsWhenProvided() {
        System.getenv("UNITRADING_TA_EXPORT_DIR")?.takeIf(String::isNotBlank)?.let { PineTaTradingViewAudit.export(File(it)) }
        val export = System.getenv("UNITRADING_TA_TRADINGVIEW_LOG").orEmpty().trim()
        assumeTrue("An exported TradingView CSV is required for platform validation", export.isNotEmpty())
        val frame = Timeframe.ofMinutes(System.getenv("UNITRADING_TA_CHART_MINUTES")?.toInt() ?: 1_440)
        val failures = export.split(File.pathSeparator).flatMap {
            PineTaTradingViewAudit.compare(File(it), frame).failures.values.flatten()
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }
}
