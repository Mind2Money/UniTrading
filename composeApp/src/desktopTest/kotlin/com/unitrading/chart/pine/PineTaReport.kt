package com.unitrading.chart.pine

import com.unitrading.broker.Timeframe
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.Writer
import kotlin.math.abs

private data class Input(val file: File, val log: TaLog)
private class Column {
    var observations = 0
    var finite = 0
    var differences = 0
    var rollbacks = 0
    var rollbackDifferences = 0
    var maxError = 0.0
    val status get() = when {
        observations == 0 -> "no_reference"
        differences > 0 || rollbackDifferences > 0 -> "mismatch"
        finite == 0 -> "no_finite_reference"
        else -> "matched"
    }
}

private fun Writer.csv(vararg values: Any?) {
    write(values.joinToString(",") { value ->
        val text = value?.toString().orEmpty()
        if (text.any { it in ",\"\r\n" }) "\"" + text.replace("\"", "\"\"") + "\"" else text
    } + "\n")
}

private fun chartMinutes(period: String): Int {
    val factor = when (period.last()) {
        'D' -> 1440
        'W' -> 10080
        else -> return period.toInt()
    }
    return Math.multiplyExact(period.dropLast(1).ifEmpty { "1" }.toInt(), factor)
}

private fun validateCaptureSet(group: List<Input>, frame: Timeframe) {
    val first = group.first().log
    if (first.mode.startsWith("weekly")) require(frame == Timeframe.D1) { "Weekly probes require a daily chart" }
    require(group.all { (it.log.batch == null) == (first.batch == null) }) { "Mixed UTTA1 and UTTA2 for one mode" }
    require(group.distinctBy { it.log.batch?.id }.size == group.size) { "Duplicate exporter for the same mode" }
    val closes = first.rows.count { it.confirmed }
    require(closes >= 60 && first.rows.last().index < MAX_PINE_BARS) {
        "Require >=60 confirmed candles within a history of $MAX_PINE_BARS bars"
    }
    for ((file, log) in group) {
        require(log.ticker == first.ticker && log.period == first.period) { "${file.name}: different ticker or chart period" }
        log.period?.let { require(chartMinutes(it) == frame.seconds / 60) { "${file.name}: expected chart period ${frame.id}, got $it" } }
        require(log.rows.size == first.rows.size) { "${file.name}: different number of bars" }
        if (log === first) continue
        for ((i, row) in log.rows.withIndex()) {
            val reference = first.rows[i]
            require(row.candle == reference.candle && row.closeMs == reference.closeMs) {
                "${file.name} line ${row.line}: different time or OHLCV at bar ${row.index}"
            }
        }
    }
}

/**
 * This standalone report does not change any compatibility matrix. A match means only
 * that the supplied CSV agreed with the engine for the stated modes and bars.
 */
internal fun writeTaReport(frame: Timeframe, destination: File, files: List<File>): String {
    destination.mkdirs()
    val details = File(destination, "differences.csv")
    val columns = File(destination, "columns.csv")
    val summary = File(destination, "summary.json")
    val outputs = listOf(details, columns, summary).map { it.canonicalFile }
    require(files.none { it.canonicalFile in outputs }) { "Report files must not overwrite reference logs" }
    val errors = mutableListOf<String>()
    val hashes = linkedMapOf<File, String>()
    val inputs = files.sortedBy { it.name }.mapNotNull { file ->
        try {
            val bytes = file.readBytes()
            val hash = pineAuditHash(bytes)
            hashes[file] = hash
            Input(file, parseTaLog(bytes.decodeToString().lineSequence()))
        } catch (e: Exception) {
            errors.add("${file.name}: ${e.message}")
            null
        }
    }
    val groups = inputs.groupBy { it.log.mode }
    val states = linkedMapOf<String, String>()
    val modes = buildJsonArray {
        details.bufferedWriter().use { diff ->
            columns.bufferedWriter().use { totals ->
                diff.csv("mode", "input_file", "line", "bar_index", "update", "state", "time_ms", "time_close_ms",
                    "output_1based", "api", "overload", "expression", "comparison", "reason", "expected", "actual",
                    "absolute_error", "absolute_floor", "relative_factor", "effective_tolerance")
                totals.csv("mode", "output_1based", "api", "overload", "expression", "status", "observations",
                    "finite_references", "na_references", "differences", "max_absolute_error", "rollback_checks", "rollback_differences")
                for (mode in taModes) {
                    val group = groups[mode].orEmpty().sortedBy { it.log.batch?.offset }
                    val stats = List(outputWidth) { Column() }
                    val rows = group.firstOrNull()?.log?.rows.orEmpty()
                    val missing = if (group.firstOrNull()?.log?.batch == null) emptyList()
                        else pineTaBatches.filter { batch -> group.none { it.log.batch == batch } }.map { it.id }
                    val actualFrame = if (mode.startsWith("weekly")) Timeframe.ofMinutes(10_080) else frame
                    val reason = try {
                        if (group.isNotEmpty()) validateCaptureSet(group, frame)
                        for (input in group) compareInput(input, actualFrame, stats, diff)
                        null
                    } catch (error: Exception) {
                        errors.add("$mode: ${error.message}")
                        "invalid"
                    }
                    val state = reason ?: when {
                        group.isEmpty() -> "no_reference"
                        stats.any { it.status == "mismatch" } -> "mismatch"
                        missing.isNotEmpty() -> "missing_batch"
                        stats.any { it.finite == 0 } -> "no_finite_reference"
                        else -> "matched"
                    }
                    states[mode] = state
                    var column = 0
                    for (probe in pineTaProbes) for ((local, expression) in probe.values.withIndex()) {
                        val s = stats[column++]
                        totals.csv(mode, column, probe.api, probe.variant(local), expression, reason ?: s.status,
                            s.observations, s.finite, s.observations - s.finite, s.differences, s.maxError,
                            s.rollbacks, s.rollbackDifferences)
                    }
                    add(buildJsonObject {
                        put("mode", mode)
                        put("status", state)
                        put("missing_batches", JsonArray(missing.map(::JsonPrimitive)))
                        put("confirmed", rows.count { it.confirmed })
                        put("intrabar", rows.count { !it.confirmed })
                        put("live_sequence", rows.windowed(4).any { (a, b, c, d) ->
                            !a.confirmed && !b.confirmed && c.confirmed && d.index == c.index + 1 })
                        put("observations", stats.sumOf { it.observations })
                        put("differences", stats.sumOf { it.differences })
                        put("rollback_checks", stats.sumOf { it.rollbacks })
                        put("rollback_differences", stats.sumOf { it.rollbackDifferences })
                        put("matched_columns", if (reason == null) stats.count { it.status == "matched" } else 0)
                        put("without_finite_reference", stats.count { it.observations > 0 && it.finite == 0 })
                    })
                }
            }
        }
    }
    val status = when {
        files.isEmpty() -> "no_reference"
        errors.isNotEmpty() -> "invalid"
        else -> listOf("mismatch", "missing_batch", "no_finite_reference").firstOrNull { it in states.values } ?: "matched"
    }
    val output = buildJsonObject {
        put("schema", 1)
        put("status", status)
        put("provenance", if (files.isEmpty()) "no_reference" else "supplied_logs_unverified_origin")
        put("chart_minutes", frame.seconds / 60)
        put("apis", pineTaProbes.size)
        put("declarations", pineTaProbes.sumOf { it.declarationColumns().size })
        put("columns_per_mode", outputWidth)
        put("all_modes_matched", status == "matched" && states.values.all { it == "matched" })
        put("modes", modes)
        put("inputs", buildJsonArray {
            for ((file, hash) in hashes) add(buildJsonObject {
                put("file", file.name)
                put("sha256", hash)
                inputs.find { it.file == file }?.log?.let { log ->
                    put("mode", log.mode)
                    put("batch", log.batch?.id ?: "full")
                    log.ticker?.let { put("ticker", it) }
                    log.period?.let { put("chart_period", it) }
                    val script = pineTaTradingViewProbe(log.mode.startsWith("weekly"), !log.mode.endsWith("-clean"), log.batch)
                    put("expected_exporter_sha256", pineAuditHash(script.encodeToByteArray()))
                }
            })
        })
        put("diagnostics", JsonArray(errors.map(::JsonPrimitive)))
    }
    summary.writeText("$output\n")
    return status
}

private fun PineTaProbe.variant(column: Int) = declarationColumns().entries.single { column in it.value }.key

private fun compareInput(input: Input, frame: Timeframe, stats: List<Column>, diff: Writer) {
    val batch = input.log.batch
    var offset = 0
    for (probe in batch?.probes ?: pineTaProbes) {
        val start = offset + (batch?.offset ?: 0)
        val comparison = CaptureComparison(probe, offset, frame) { row, col, expected, actual, floor, rollback, matches ->
            val s = stats[start + col]
            val finite = expected.isFinite() && actual.isFinite()
            val delta = if (finite) abs(expected - actual) else null
            if (rollback) {
                s.rollbacks++
                if (!matches) s.rollbackDifferences++
            } else {
                s.observations++
                if (expected.isFinite()) s.finite++
                if (delta != null) s.maxError = maxOf(s.maxError, delta)
                if (!matches) s.differences++
            }
            if (!matches) {
                val reason = when {
                    expected.isNaN() -> "expected_na"
                    actual.isNaN() -> "unexpected_na"
                    !finite -> "non_finite"
                    else -> "tolerance"
                }
                diff.csv(row.kind, input.file.name, row.line, row.index, row.update, if (row.confirmed) "C" else "U",
                    row.candle.timeMs, row.closeMs, start + col + 1, probe.api, probe.variant(col), probe.values[col],
                    if (rollback) "rollback_vs_rebuild" else "reference_vs_engine", reason, expected, actual,
                    delta, floor, TA_RELATIVE_TOLERANCE, if (finite) maxOf(floor, abs(expected) * TA_RELATIVE_TOLERANCE) else null)
            }
        }
        comparison.compare(input.log.rows)
        offset += probe.values.size
    }
}
