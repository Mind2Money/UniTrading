package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import java.io.File
import java.nio.file.StandardOpenOption.CREATE_NEW
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Execute the same source against a TradingView export or the deterministic CI smoke fixture. */
class PineLibraryComparisonTest {
    private val header = "time_ms,open,high,low,close"
    private val titles = listOf("UT_index", "UT_dema2", "UT_trima", "UT_atr2", "UT_er", "UT_cumulative", "UT_lookback")

    @Test fun replayLibraryProbe() {
        val input = System.getenv("UNITRADING_PINE_LIBRARY_INPUT")
        val output = System.getenv("UNITRADING_PINE_LIBRARY_OUTPUT")
        require((input == null) == (output == null)) { "Set both Pine library comparison paths" }
        val lines = if (input == null) List(32) { i ->
            "${i * 60_000L},${i + 1},${i + 2},$i,${i + 1}"
        } else File(input).readLines().also { require(it.first() == header) }.drop(1)
        require(lines.size in 1..MAX_PINE_BARS)
        val rows = lines.map { it.split(',').also { row -> require(row.size == 5) } }
        val decimals = rows.maxOf { row -> row.drop(1).maxOf { it.substringAfter('.', "").length } }
        require(decimals <= 9)
        val instrument = Instrument("TEST", "Probe", "Stock", decimals, tickValueMicrosPerLot = 1)
        val candles = rows.map { row ->
            fun price(index: Int) = row[index].toBigDecimal().movePointRight(decimals).longValueExact()
            Candle(row.first().toLong(), price(1), price(2), price(3), price(4), 0)
        }
        require(candles.zipWithNext().all { (a, b) -> b.timeMs > a.timeMs })
        val probe = listOf(File("../scripts"), File("scripts")).map { it.resolve("pine-library-probe.pine") }.first { it.isFile }
        val plots = runPine(compilePine(probe.readText()), candles, instrument, Timeframe.M1).plots
        assertEquals(titles, plots.map { it.title })
        assertTrue(plots.all { it.values.size == rows.size })
        if (output == null) {
            for (i in rows.indices) {
                assertEquals(i.toDouble(), plots.first().values[i])
                assertEquals((i - i % 7 + 1..i + 1).sum().toDouble(), plots[5].values[i])
                if (i >= 2) assertEquals((i - 1).toDouble(), plots[6].values[i])
            }
            assertTrue(plots.all { it.values.last().isFinite() })
            return
        }
        File(output).toPath().let { path ->
            java.nio.file.Files.newBufferedWriter(path, CREATE_NEW).use { writer ->
                writer.appendLine(header + "," + titles.joinToString(","))
                for ((i, line) in lines.withIndex()) writer.appendLine(line + "," + plots.joinToString(",") {
                    val value = it.values[i]
                    if (value.isNaN()) "" else value.toString()
                })
            }
        }
    }
}
