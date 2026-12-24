package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class PineHotPathTest {
    private val instrument = Instrument("TEST", "Chart", "Futures", 2, tickValueMicrosPerLot = 1)
    private val candles = List(270) { i ->
        val p = 1000L + i * 13L % 97L
        Candle(i * 60_000L, p, p + 100, p - 100, p, 10L)
    }

    private fun code(body: String) = compilePine("//@version=6\nindicator(\"Hot path\")\n" + body.trimIndent())

    @Test fun collidingNamesRespectDeclarationOrderAndBlockReentry() {
        // Aa and BB have the same string hash. A prior entry's locals must not shadow a parent.
        val script = code("""
            Aa = bar_index
            BB = 10
            total = 0
            for i = 0 to 2
                int Aa = Aa + i
                int BB = BB + i
                total += Aa + BB
            plot(total)
            plot(Aa + BB)
        """)
        val result = runPine(script, candles, instrument, Timeframe.M1)
        for (i in candles.indices) {
            assertEquals(3.0 * (i + 10) + 6.0, result.plots[0].values[i])
            assertEquals(i + 10.0, result.plots[1].values[i])
        }
    }

    @Test fun boundsStillChangeOnEachIteration() {
        val script = code("""
            stop = bar_index % 2 == 0 ? 7 : 1
            total = 0
            for i = 0 to math.min(stop, 9)
                stop := bar_index % 2 == 0 ? 2 : 5
                if i == 1
                    continue
                if i == 4
                    break
                total += i + 1
            plot(total)
        """)
        val result = runPine(script, candles, instrument, Timeframe.M1)
        for (i in candles.indices) assertEquals(if (i % 2 == 0) 4.0 else 8.0, result.plots.single().values[i])
    }

    @Test fun manyCallSitesKeepSeparateStateAcrossRealtimeRollback() {
        val body = (1..40).joinToString(" + ") { "ta.ema(x, $it)" }
        val script = code("f(x) => $body\nplot(f(close))\nplot(f(high))")
        val live = PineRealtimeSession(script, instrument, Timeframe.M1, 0, -1, emptyMap())
        for (step in 0..4) {
            val data = candles.dropLast(1) + candles.last().copy(close = 1050L + step)
            val out = assertNotNull(live.update(data, true, step == 4))
            val full = runPine(script, data, instrument, Timeframe.M1, lastBarConfirmed = step == 4)
            for (i in 0..1) assertContentEquals(full.plots[i].values, out.plots[i].values)
            assertEquals(40.0, out.plots[1].values[100] - out.plots[0].values[100], 1e-8)
        }
    }

    @Test fun sourceHistoryAndMissingValuesRespectInputsAndCloseAlerts() {
        val script = code("""
            n = input.int(1, "Length")
            x = input.source(close, "Source")
            y = fixnan(na(x[1]) ? float(na) : math.abs(x - x[1]))
            plot(nz(y, 0) * n)
            hit = barstate.isconfirmed and nz(y, 0) > 0
            alertcondition(hit, "Changed", "Changed")
            if hit
                alert("changed", alert.freq_once_per_bar_close)
        """)
        val overrides = mapOf(script.inputs.first { it.title == "Length" }.key to "3")
        val live = PineRealtimeSession(script, instrument, Timeframe.M1, 0, -1, overrides)
        for (confirmed in listOf(false, false, true)) {
            val out = assertNotNull(live.update(candles, true, confirmed))
            assertEquals(0.0, out.plots.single().values[0])
            for (i in 1..candles.lastIndex) {
                val delta = kotlin.math.abs(candles[i].close - candles[i - 1].close) / 100.0
                assertEquals(delta * 3, out.plots.single().values[i], 1e-8)
            }
            assertEquals(confirmed, out.alerts.single().values.last())
            assertEquals(if (confirmed) listOf("changed") else emptyList(), out.alertCalls.map { it.message })
        }
    }
}
