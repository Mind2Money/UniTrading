package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Fixtures never enter UNITRADING_TA_TRADINGVIEW_LOG or serve as platform evidence. */
class PineTaReportTest {
    private val days = List(1120) { i ->
        val mid = 11_000L + i * 327L % 439
        Candle(1_704_067_200_000L + i * 86_400_000L, mid - 50, mid + 100, mid - 80, mid + i % 4 * 20L,
            if (i % 37 == 0) 0L else i + 333L)
    }

    private fun temporary(block: (File) -> Unit) {
        val dir = createTempDirectory("local-only-ta").toFile()
        try { block(dir) } finally { dir.deleteRecursively() }
    }

    private fun simulation(mode: String, batch: PineTaBatch?): List<String> {
        val weekly = mode.startsWith("weekly")
        val source = pineTaTradingViewProbe(weekly, !mode.endsWith("-clean"), batch)
        val script = compilePine(source)
        return runPine(script, if (weekly) days else days.take(160), taTestInstrument, Timeframe.D1,
            security = PineSecurityContext(mapOf(Timeframe.D1 to days))).logs.map { it.message }
    }

    private fun save(dir: File, name: String, rows: List<String>) = File(dir, "$name.csv").apply {
        writeText("\uFEFFDate,Message\r\n" + rows.joinToString("\r\n") { "2026-01-01,\"$it\"" })
    }

    @Test fun batchExportsAgreeWithCombinedLocalProbesAndReportIsReproducible() = temporary { dir ->
        assertEquals(113, outputWidth)
        assertTrue(pineTaBatches.all { it.width in 1..32 })
        assertEquals(pineTaProbes, pineTaBatches.flatMap { it.probes })
        exportTaBatches(dir)
        val exporters = Json.parseToJsonElement(File(dir, "batch-manifest.json").readText()).jsonObject["exporters"]!!.jsonArray
        assertEquals(taModes.size * pineTaBatches.size, exporters.size)
        for (script in exporters) {
            val name = script.jsonObject["file"]!!.jsonPrimitive.content
            assertEquals(script.jsonObject["sha256"]!!.jsonPrimitive.content, pineAuditHash(File(dir, name).readBytes()))
        }
        val files = taModes.flatMap { mode ->
            val combined = parseTaLog(simulation(mode, null).asSequence()).rows
            pineTaBatches.map { batch ->
                val data = simulation(mode, batch)
                val partial = parseTaLog(data.asSequence()).rows
                assertEquals(160, partial.size)
                for ((i, row) in partial.withIndex()) {
                    assertTrue(row.outputs.contentEquals(combined[i].outputs.copyOfRange(batch.offset, batch.offset + batch.width)))
                }
                save(dir, "$mode-${batch.id}", data)
            }
        }
        val report = File(dir, "report")
        assertEquals("matched", writeTaReport(Timeframe.D1, report, files))
        val summary = File(report, "summary.json").readText()
        assertTrue(summary.contains("supplied_logs_unverified_origin"))
        assertEquals(1 + 4 * 113, File(report, "columns.csv").readLines().size)
        assertEquals(1, File(report, "differences.csv").readLines().size)
        assertEquals("matched", writeTaReport(Timeframe.D1, report, files.reversed()))
        assertEquals(summary, File(report, "summary.json").readText())
    }

    @Test fun structuralErrorsAndMissingEvidenceCannotPass() = temporary { dir ->
        val report = File(dir, "report")
        assertEquals("no_reference", writeTaReport(Timeframe.D1, report, emptyList()))
        assertFalse(File(report, "summary.json").readText().contains("\"all_modes_matched\":true"))
        val batch = pineTaBatches.first()
        val data = simulation("daily", batch)
        val file = save(dir, "a", data)
        assertEquals("missing_batch", writeTaReport(Timeframe.D1, report, listOf(file)))
        assertEquals("invalid", writeTaReport(Timeframe.D1, report, listOf(file, file)))
        assertEquals("invalid", writeTaReport(Timeframe.M1, report, listOf(file)))
        val second = simulation("daily", pineTaBatches[1]).toMutableList()
        val changed = second[1].split('|').toMutableList().apply { this[13] = "10000" }
        second[1] = changed.joinToString("|")
        assertEquals("invalid", writeTaReport(Timeframe.D1, report, listOf(file, save(dir, "b", second))))
        assertTrue(File(report, "summary.json").readText().contains("different time or OHLCV at bar 1"))
        val malformed = save(dir, "bad", listOf(data.first().substringBeforeLast('|')))
        assertEquals("invalid", writeTaReport(Timeframe.D1, report, listOf(malformed)))
        assertTrue(File(report, "summary.json").readText().contains("line 2"))
    }

    @Test fun legacyCsvReportsEachMismatchWithItsCorrectColumnLineAndBar() = temporary { dir ->
        val rows = simulation("daily-clean", null).toMutableList()
        val report = File(dir, "report")
        fun change(bar: Int, output: Int, to: String) {
            val cells = rows[bar].split('|').toMutableList()
            cells[11 + output] = to
            rows[bar] = cells.joinToString("|")
        }
        change(0, 0, "1")
        change(21, 2, "na")
        change(23, 2, "100000")
        assertEquals("mismatch", writeTaReport(Timeframe.D1, report, listOf(save(dir, "local", rows))))
        val diffs = File(report, "differences.csv").readLines()
        assertEquals(4, diffs.size)
        assertTrue(diffs.any { it.contains("local.csv,2,0,1,C,") && it.contains(",1,ta.alma()") && it.contains(",unexpected_na,") })
        assertTrue(diffs.any { it.contains("local.csv,23,21,1,C,") && it.contains(",3,ta.atr()") && it.contains(",expected_na,") })
        assertTrue(diffs.any { it.contains("local.csv,25,23,1,C,") && it.contains(",tolerance,") })
    }

    @Test fun intrabarDifferenceIdentifiesTheSecondUpdateAndKeepsRollbackSeparate() = temporary { dir ->
        val rows = simulation("daily-clean", null)
        val firstUpdate = rows[158].replace("|C|", "|U|")
        val tinyNoise = firstUpdate.split('|').toMutableList()
        tinyNoise[13] = (tinyNoise[13].toDouble() + 1e-12).toString()
        val changed = tinyNoise.toMutableList().also { it[13] = "50000" }
        val live = rows.take(158) + tinyNoise.joinToString("|") + changed.joinToString("|") + rows.takeLast(2)
        val report = File(dir, "report")
        assertEquals("mismatch", writeTaReport(Timeframe.D1, report, listOf(save(dir, "live", live))))
        val mismatch = File(report, "differences.csv").readLines().drop(1).single()
        assertTrue(mismatch.contains("live.csv,161,158,2,U,"))
        assertTrue(mismatch.contains("reference_vs_engine,tolerance"))
        val summary = Json.parseToJsonElement(File(report, "summary.json").readText()).jsonObject
        val mode = summary["modes"]!!.jsonArray.single { it.jsonObject["mode"]!!.jsonPrimitive.content == "daily-clean" }.jsonObject
        assertEquals("true", mode["live_sequence"]!!.jsonPrimitive.content)
        assertEquals("452", mode["rollback_checks"]!!.jsonPrimitive.content)
        assertEquals("0", mode["rollback_differences"]!!.jsonPrimitive.content)
    }

    @Test fun parserDistinguishesNaFromTruncationAndPreservesOpenBarOrder() {
        fun line(state: String, index: Int) =
            "UTTA1|daily|$state|$index|${index * 60_000}|${(index + 1) * 60_000}|1|3|0|2|NaN" + "|na".repeat(outputWidth)
        val row = line("U", 0)
        val parsed = parseTaLog(sequenceOf(row, row, line("C", 0), line("C", 1)))
        assertEquals(listOf(1, 2, 3, 1), parsed.rows.map { it.update })
        assertTrue(parsed.rows.first().outputs.all { it.isNaN() })
        for (bad in listOf(row.dropLast(2), row.dropLast(2) + "Infinity", row.replace("|NaN|", "|2.3|"),
            row.replace("|1|3|", "|5|3|"), row.replace("UTTA1", "UTTA3"))) {
            assertFailsWith<IllegalArgumentException> { parseTaLog(sequenceOf(bad)) }
        }
    }
}
