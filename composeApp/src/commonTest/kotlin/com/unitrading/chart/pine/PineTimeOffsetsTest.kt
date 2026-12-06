package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

class PineTimeOffsetsTest {
    private val cme = Instrument("@MES", "Test CME", "Futures", 2, tickValueMicrosPerLot = 1)

    private fun timestamp(text: String) = Instant.parse(text).toEpochMilliseconds()
    private fun expected(vararg times: String) =
        times.map { if (it.isEmpty()) Double.NaN else timestamp(it).toDouble() }.toDoubleArray()

    private fun run(
        times: List<String>, body: String, instrument: Instrument = cme, frame: Timeframe = Timeframe.H1,
        context: PineSecurityContext? = null,
    ): List<DoubleArray> {
        val script = compilePine("//@version=6\nindicator(\"Trading clock\")\n${body.trimIndent()}")
        val candles = times.map { Candle(timestamp(it), 100, 100, 100, 100) }
        return runPine(script, candles, instrument, frame, security = context).plots.map { it.values }
    }

    @Test fun cmeWeeklyAndMonthlyBoundariesUseTradingDatesAndDaylightSaving() {
        val (open, close) = run(listOf(
            "2026-03-06T21:00:00Z", "2026-03-08T22:00:00Z",
            "2026-05-29T20:00:00Z", "2026-05-31T22:00:00Z",
        ), """
            plot(time("1W"))
            plot(time_close("1M"))
        """)
        assertContentEquals(expected(
            "2026-03-01T23:00:00Z", "2026-03-08T22:00:00Z",
            "2026-05-24T22:00:00Z", "2026-05-31T22:00:00Z",
        ), open)
        assertContentEquals(expected(
            "2026-03-31T21:00:00Z", "2026-03-31T21:00:00Z",
            "2026-05-29T21:00:00Z", "2026-06-30T21:00:00Z",
        ), close)
    }

    @Test fun chartOffsetUsesObservedBarsThenAppliesTheRequestedTimeframeOffset() {
        val (previous, both, third, future, month) = run(listOf(
            "2026-03-06T21:00:00Z", "2026-03-08T22:00:00Z", "2026-03-09T20:00:00Z",
        ), """
            plot(time("1W", 1))
            plot(time("1W", bars_back=1, timeframe_bars_back=1))
            plot(time("1W", "", 1, -1))
            plot(time_close("", -1))
            plot(time("1M", 0, -1))
        """)
        assertContentEquals(expected("", "2026-03-01T23:00:00Z", "2026-03-08T22:00:00Z"), previous)
        assertContentEquals(expected("", "2026-02-22T23:00:00Z", "2026-03-01T23:00:00Z"), both)
        assertContentEquals(expected("", "2026-03-08T22:00:00Z", "2026-03-15T22:00:00Z"), third)
        assertContentEquals(expected("2026-03-08T23:00:00Z", "2026-03-09T00:00:00Z", "2026-03-09T23:00:00Z"), future)
        assertContentEquals(expected(*Array(3) { "2026-03-31T22:00:00Z" }), month)
    }

    @Test fun cmeUtcDailyLabelsMapToTheirOvernightOpenAndRegularChartsRetainTheirSession() {
        val (open, close) = run(listOf("2026-10-30T00:00:00Z", "2026-11-02T00:00:00Z"), """
            plot(time("1M"))
            plot(time_close("1W"))
        """, frame = Timeframe.D1)
        assertContentEquals(expected("2026-09-30T22:00:00Z", "2026-11-01T23:00:00Z"), open)
        assertContentEquals(expected("2026-10-30T21:00:00Z", "2026-11-06T22:00:00Z"), close)
        val (regularOpen, regularClose) = run(listOf("2026-10-30T13:30:00Z", "2026-11-02T14:30:00Z"), """
            plot(time("1W"))
            plot(time_close("1W"))
        """, context = PineSecurityContext(emptyMap(), regular = true))
        assertContentEquals(expected("2026-10-26T13:30:00Z", "2026-11-02T14:30:00Z"), regularOpen)
        assertContentEquals(expected("2026-10-30T20:15:00Z", "2026-11-06T21:15:00Z"), regularClose)
    }

    @Test fun customSessionsSupportOffsetsAcrossShortBarsAndWeekends() {
        val (next, previous, chartPrevious) = run(listOf(
            "2026-03-06T15:31:00Z", "2026-03-09T09:30:00Z", "2026-03-10T09:30:00Z",
        ), """
            plot(time_close("60", "0930-1600:23456", "UTC", 0, -1))
            plot(time("60", "0930-1600:23456", 0, 1))
            plot(time("60", "0930-1600:23456", "UTC", bars_back=1))
        """, instrument = cme.copy(symbol = "TEST"))
        assertContentEquals(expected(
            "2026-03-09T10:30:00Z", "2026-03-09T11:30:00Z", "2026-03-10T11:30:00Z",
        ), next)
        assertContentEquals(expected(
            "2026-03-06T14:30:00Z", "2026-03-06T15:30:00Z", "2026-03-09T15:30:00Z",
        ), previous)
        assertContentEquals(expected("", "2026-03-06T15:30:00Z", "2026-03-09T09:30:00Z"), chartPrevious)
    }

    @Test fun offsetsValidateTypeAndLimits() {
        val time = listOf("2026-03-06T21:00:00Z")
        val typeError = assertFailsWith<PineException> { run(time, """plot(time("1W", bars_back=1.5))""") }
        assertTrue(typeError.message.orEmpty().contains("bars_back"))
        val rangeError = assertFailsWith<PineException> { run(time, """plot(time("1W", timeframe_bars_back=-501))""") }
        assertTrue(rangeError.message.orEmpty().contains("timeframe_bars_back"))
    }
}
