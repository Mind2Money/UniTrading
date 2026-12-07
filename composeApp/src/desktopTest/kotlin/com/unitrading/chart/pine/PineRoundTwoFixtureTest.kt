package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

class PineRoundTwoFixtureTest {
    private val mes = Instrument("@MES", "MES", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 1, isContinuous = true)
    private val mnq = Instrument("@MNQ", "MNQ", "Futures", 3, tickSize = 250, tickValueMicrosPerLot = 1, isContinuous = true)
    private fun time(iso: String) = Instant.parse(iso).toEpochMilliseconds()
    private fun candle(time: Long, price: Long = 52_000, volume: Long = 1) =
        Candle(time, price, price + 25, price - 25, price, volume)

    private fun fixture(name: String) = compilePine(
        checkNotNull(javaClass.getResourceAsStream("/pine-v6/$name.pine")).bufferedReader().use { it.readText() }
    )

    private fun script(source: String) = compilePine("//@version=6\nindicator(\"Test\")\n" + source.trimIndent())

    @Test fun dailyOpenUsesExchangeSessionThroughChicagoDstChange() {
        val bars = listOf(
            candle(time("2026-10-29T21:59:00Z"), 52_000),
            candle(time("2026-10-29T22:00:00Z"), 52_100),
            candle(time("2026-10-30T20:59:00Z"), 52_200),
            candle(time("2026-11-01T23:00:00Z"), 52_300),
            candle(time("2026-11-01T23:01:00Z"), 52_400),
        )
        val result = runPine(fixture("daily-open"), bars, mes, Timeframe.M1)
        assertTrue(result.plots[0].values[1].isNaN())
        assertEquals(521.0, result.plots[0].values[2])
        assertTrue(result.plots[0].values[3].isNaN())
        assertEquals(523.0, result.plots[0].values[4])
        assertEquals(522.25, result.plots[1].values[4])
    }

    @Test fun calendarVariablesTimezoneAndResolutionRoundTrip() {
        assertEquals("1S", pineFrameFromSeconds(0))
        assertEquals("7D", pineFrameFromSeconds(604_799))
        assertEquals("1W", pineFrameFromSeconds(604_800))
        val bars = listOf(candle(time("2026-11-01T23:00:00Z")))
        val result = runPine(script("""
            plot(dayofweek)
            plot(dayofweek.monday)
            plot(dayofmonth(time, "Asia/Tokyo"))
            plot(hour(time, "UTC+5:30"))
            plot(hour)
            plot(timeframe.in_seconds(timeframe.from_seconds(61)))
            plot(weekofyear(time))
            plot(timestamp("America/Chicago", 2026, 11, 1, 17, 0) == time ? 1 : 0)
        """), bars, mes, Timeframe.M1)
        assertEquals(listOf(1.0, 2.0, 2.0, 4.0, 17.0, 120.0, 44.0, 1.0),
            result.plots.map { it.values.single() })
    }

    @Test fun tupleArraysPreserveOrderingMissingMinutesAndReplayCutoff() {
        val source = listOf(candle(60_000, 52_100, 5), candle(0, 52_000, 2), candle(180_000, 52_200, 7),
            candle(240_000, 52_500, 19), candle(600_000, 53_000, 23))
        val bars = listOf(candle(0), candle(300_000), candle(600_000))
        val compiled = script("""
            [closes, amounts, green] = request.security_lower_tf(syminfo.tickerid, "1", [close, volume, close >= open])
            plot(array.size(closes))
            plot(array.size(closes) > 0 ? array.get(closes, 0) : na)
            plot(array.sum(amounts))
            plot(array.size(green) > 0 and array.get(green, 0) ? 1 : 0)
        """)
        val feeds = mapOf(Timeframe.M1 to source)
        val history = runPine(compiled, bars, mes, Timeframe.M5, security = PineSecurityContext(feeds))
        assertEquals(listOf(4.0, 0.0, 1.0), history.plots[0].values.toList())
        assertEquals(520.0, history.plots[1].values[0])
        assertEquals(33.0, history.plots[2].values[0])
        assertEquals(1.0, history.plots[3].values[0])
        val replay = runPine(compiled, bars.take(1), mes, Timeframe.M5, security =
            PineSecurityContext(feeds, replay = true, asOf = 180_000, replayPartialFrames = setOf(Timeframe.M1)))
        assertEquals(2.0, replay.plots[0].values.single())
        assertEquals(7.0, replay.plots[2].values.single())
        val open = runPine(compiled, bars.take(1), mes, Timeframe.M5, security =
            PineSecurityContext(feeds, replay = true, asOf = 30_000))
        assertEquals(0.0, open.plots[0].values.single())
    }

    @Test fun volumeProfileRunsBothModesWithOriginalSource() {
        val minutes = List(1_500) { index -> candle(index * 60_000L, 52_000L + (index % 31) * 25L, index % 20 + 1L) }
        val bars = minutes.chunked(5).map { chunk ->
            Candle(chunk.first().timeMs, chunk.first().open, chunk.maxOf { it.high }, chunk.minOf { it.low },
                chunk.last().close, chunk.sumOf { it.volume ?: 0 })
        }
        val compiled = fixture("volume-profile")
        val precise = compiled.inputs.single { it.title == "Accurate mode (intrabar data)" }
        val profiles = listOf(false, true).map { enabled ->
            val result = runPine(compiled, bars, mes, Timeframe.M5,
                security = PineSecurityContext(mapOf(Timeframe.M1 to minutes)),
                inputOverrides = mapOf(precise.key to enabled.toString()))
            assertTrue(result.drawings.count { it is PineDrawing.Box } > 10)
            assertEquals(3, result.drawings.count { it is PineDrawing.Line })
            result.drawings.filterIsInstance<PineDrawing.Box>()
        }
        assertNotEquals(profiles[0], profiles[1])
    }

    @Test fun futuresAliasResolvesOtherInstrumentWithItsOwnPriceScaleAndReplayCutoff() {
        val compiled = script("""
            other = input.symbol("CME_MINI:MNQ1!", "Futures reference")
            plot(request.security(other, timeframe.period, close))
        """)
        val bars = listOf(candle(0), candle(60_000))
        val key = mnq.symbol to Timeframe.M1
        val source = listOf(candle(0, 2_123_500), candle(60_000, 9_999_000))
        val context = PineSecurityContext(emptyMap(), instruments = listOf(mes, mnq), crossFeeds = mapOf(key to source),
            replay = true, asOf = 90_000)
        val result = runPine(compiled, bars, mes, Timeframe.M1, security = context)
        assertEquals(setOf(key), context.crossRequested)
        assertTrue(context.requested.isEmpty())
        assertEquals(listOf(2123.5, 2123.5), result.plots[0].values.toList())
        val pending = assertFailsWith<PineSecurityPending> {
            runPine(compiled, bars, mes, Timeframe.M1, security = PineSecurityContext(emptyMap(), instruments = listOf(mnq)))
        }
        assertEquals("@MNQ", pending.symbol)
    }
}
