package com.unitrading.chart.pine

import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.tradovate.IntradaySwitchTest
import kotlin.test.*

class IntradayPineTest {
    @Test fun validatedMinuteFeedPreservesPlotsAndAlertCalls() {
        val source = """//@version=6
            indicator("Shared intraday test", overlay=true)
            plot(ta.ema(close, 12))
            plot(ta.rsi(close, 6))
            plot(ta.sma(volume, 5))
            if close > 5505
                alert("above")
        """.trimIndent().replace("\n            ","\n")
        val spec = Instrument("MESZ6", "MES", "期货", 6, tickSize=250000, tickValueMicrosPerLot=1250000)
        fun worker() = PineRealtimeSession(compilePine(source), spec, Timeframe.M5, 0xff000000.toInt(),
            0xffffffff.toInt(), emptyMap())
        val a = worker()
        val b = worker()
        var triggered = 0
        var total = 0
        IntradaySwitchTest().compareSignals { native, local ->
            val expected = assertNotNull(a.update(native,true,false))
            val result = assertNotNull(b.update(local,true,false))
            assertEquals(3,expected.plots.size)
            assertEquals(expected.plots.map { it.values.last() }, result.plots.map { it.values.last() })
            assertEquals(expected.alertCalls,result.alertCalls)
            total++
            if (result.alertCalls.isNotEmpty()) triggered++
        }
        assertEquals(80,total)
        assertTrue(triggered in 1 until total)
        println("Pine comparisons=$total calls=$triggered")
    }
}
