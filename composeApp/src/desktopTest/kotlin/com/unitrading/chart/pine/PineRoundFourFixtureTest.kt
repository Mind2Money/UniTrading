package com.unitrading.chart.pine

import com.unitrading.app.IndicatorController
import com.unitrading.app.IndicatorSettings
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.MarketTrade
import com.unitrading.broker.OrderFlowSnapshot
import com.unitrading.broker.Side
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateCmeElectronicBars
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.pineChartWarmupSample
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.log2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

class PineRoundFourFixtureTest {
    private val mes = Instrument("@MES", "MES", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 1, isContinuous = true)
    private val start = epoch("2026-11-02T07:40:00Z")
    private val m1 = Timeframe.M1
    private val m5 = Timeframe.M5

    private fun epoch(text: String) = Instant.parse(text).toEpochMilliseconds()
    private fun script(body: String) = compilePine("//@version=6\nindicator(\"Round four\", overlay=true)\n" + body.trimIndent())
    private fun fixture(name: String): PineScript =
        checkNotNull(javaClass.getResourceAsStream("/pine-v6/$name.pine")).bufferedReader().use { compilePine(it.readText()) }
    private fun candle(index: Int, price: Long = 10_000) =
        Candle(start + index * m1.millis, price, price + 25, price - 25, price, 1)

    @Test fun originalMacdUsesTheRequestedLinePattern() {
        val bars = List(400) { candle(it, 10_000L + (it % 32) * 25) }
        val result = runPine(fixture("macd"), bars, mes, m1)
        assertTrue(result.plots.any { it.pattern != PineStroke.SOLID && it.values.last().isFinite() })
    }

    @Test fun longMultilineInputAndTimeframeChoicesSurviveSettingsReload() = runTest {
        val hint = "说明 ".repeat(250)
        val source = """
            //@version=6
            indicator("Settings")
            note = input.text_area("First\nSecond", "Notes", tooltip="$hint")
            period = input.timeframe("5", "Period", options=["5", "15", "60"])
            plot(str.length(str.trim(note)))
            plot(timeframe.in_seconds(period))
        """.trimIndent()
        val program = compilePine(source)
        val (note, period) = program.inputs
        assertEquals(PineInputKind.TEXT_AREA, note.kind)
        assertEquals(hint, note.tooltip)
        assertEquals("First\nSecond", note.defaultValue)
        assertEquals(listOf("5", "15", "60"), period.stringOptions)
        assertNull(period.parse("30"))
        val replacement = "  \n" + "第3单\n".repeat(190) + "  "
        val overrides = mapOf(note.key to replacement, period.key to "15")
        val store = MemorySnapshotStore()
        val config = IndicatorConfig("long-text", IndicatorKind.PINE, pineSource = source, pineInputs = overrides)
        assertTrue(IndicatorController(store).apply(IndicatorSettings(listOf(config))))
        val restored = IndicatorController(store).settings.value.indicators.single()
        assertEquals(overrides, restored.pineInputs)
        val result = runPine(program, listOf(candle(0)), mes, m1, inputOverrides = restored.pineInputs)
        assertEquals(listOf(replacement.trim().length.toDouble(), 900.0), result.plots.map { it.values.last() })
    }

    @Test fun tradingDayIsUtcMidnightOfTheCmeSessionDateAcrossDst() {
        val dates = listOf("2026-03-08T23:00:00Z", "2026-03-09T18:00:00Z", "2026-11-01T23:00:00Z", "2026-11-02T18:00:00Z")
        val expected = listOf("2026-03-09T00:00:00Z", "2026-03-09T00:00:00Z", "2026-11-02T00:00:00Z", "2026-11-02T00:00:00Z")
        val bars = dates.map { candle(0).copy(timeMs = epoch(it)) }
        val result = runPine(script("plot(time_tradingday)"), bars, mes, m1)
        assertEquals(expected.map { epoch(it).toDouble() }, result.plots.single().values.toList())
    }

    @Test fun deepHistoryKeepsFiveThousandPriorBarsAfterTheRingWraps() {
        val compiled = script("""
            var m = matrix.new<float>(1, 1, 0)
            matrix.set(m, 0, 0, close)
            v = array.first(matrix.row(m, 0))
            max_bars_back(v, 5000)
            offset = bar_index < 5000 ? bar_index : 5000
            plot(v[offset])
        """)
        val history = List(7_060) { candle(it, 10_000L + it * 25) }
        val chart = history.takeLast(500)
        val sample = pineChartWarmupSample(chart, history, compiled.historyLimit(m1))
        assertEquals(history, sample)
        val result = runPine(compiled, sample, mes, m1)
        assertEquals(100.0, result.plots.single().values[5_000])
        assertEquals(history[2_059].close / 100.0, result.plots.single().values.last())
        val error = assertFailsWith<PineException> {
            runPine(script("max_bars_back(close, 5001)\nplot(close)"), chart, mes, m1)
        }
        assertTrue(error.message.orEmpty().contains("5000"))
    }

    @Test fun slicesWriteThroughBothWaysAndRollbackPreservesTheirAliases() {
        val compiled = script("""
            var parent = array.from(1., 2., 3., 4., 5.)
            var view = parent.slice(1, 4)
            if barstate.isrealtime
                parent.set(2, close)
                view.push(9.)
                view.set(0, 7.)
            plot(parent.get(1))
            plot(view.get(1))
            plot(parent.get(4))
            plot(view.size())
        """)
        val session = PineRealtimeSession(compiled, mes, m1, 0, -1, emptyMap())
        val bars = listOf(candle(0), candle(1, 10_500))
        val before = assertNotNull(session.update(bars, realtime = true, lastConfirmed = false))
        val after = assertNotNull(session.update(bars.take(1) + candle(1, 11_000), realtime = true, lastConfirmed = false))
        assertEquals(listOf(7.0, 105.0, 9.0, 4.0), before.plots.map { it.values.last() })
        assertEquals(listOf(7.0, 110.0, 9.0, 4.0), after.plots.map { it.values.last() })
        val regrow = script("""
            a = array.from(1, 2, 3, 4)
            b = a.slice(1, 4)
            a.pop()
            n = b.size()
            a.push(9)
            b.remove(0)
            plot(n)
            plot(b.last())
            plot(a.get(1))
        """)
        assertEquals(listOf(2.0, 9.0, 3.0), runPine(regrow, bars.take(1), mes, m1).plots.map { it.values.last() })
    }

    @Test fun matrixRowIsAShallowArrayCopyAndObjectListsExposeOldestFirst() {
        val compiled = script("""
            label.new(bar_index, high, "old", tooltip="Old label")
            label.new(bar_index, low, "new", tooltip="New label")
            box.new(bar_index, high, bar_index + 1, low)
            box.new(bar_index + 1, high, bar_index + 2, low)
            label.all.first().delete()
            box.all.first().delete()
            var m = matrix.new<float>(2, 2, 3.)
            r = m.row(1)
            r.set(1, 7.)
            m.set(1, 0, 9.)
            plot(label.all.size())
            plot(box.all.size())
            plot(r.sum())
            plot(m.get(1, 1))
        """)
        val result = runPine(compiled, listOf(candle(0)), mes, m1)
        assertEquals(listOf(1.0, 1.0, 10.0, 3.0), result.plots.map { it.values.last() })
        assertEquals("New label", result.drawings.filterIsInstance<PineDrawing.Label>().single().tooltip)
        assertEquals(1.0, result.drawings.filterIsInstance<PineDrawing.Box>().single().left)
        assertFailsWith<PineException> {
            runPine(script("label.all.clear()"), listOf(candle(0)), mes, m1)
        }
    }

    private fun minuteTape(): List<Candle> {
        val opens = listOf(10_000L, 10_000L, 10_025L, 10_000L, 10_000L)
        val closes = listOf(10_000L, 10_025L, 10_000L, 10_000L, 10_050L)
        val volumes = listOf(5L, 4L, 3L, 2L, 10L)
        return opens.indices.map { i ->
            Candle(start + i * m1.millis, opens[i], maxOf(opens[i], closes[i]), minOf(opens[i], closes[i]), closes[i], volumes[i])
        }
    }

    @Test fun originalFootprintHistogramAndRowsUseOnlyClosedIntrabarVolume() {
        val minutes = minuteTape()
        val bar = aggregateCmeElectronicBars(minutes, m5, start)
        val feed = mapOf(m1 to minutes)
        val context = PineSecurityContext(feed, replay = true, asOf = start + m5.millis)
        val histogram = runPine(fixture("volume-delta-histogram"), bar, mes, m5, security = context)
        assertEquals(9.0, histogram.plots.single { it.title == "Delta" }.values.single())
        assertEquals(setOf(m1), context.requested)
        val compiled = script("""
            fp = request.footprint(1)
            plot(fp.buy_volume())
            plot(fp.sell_volume())
            plot(fp.total_volume())
            plot(fp.poc().down_price())
            plot(fp.vah().up_price())
            plot(fp.val().down_price())
            plot(fp.get_row_by_price(100.30).total_volume())
            plot(not na(fp) and fp.rows().last().has_buy_imbalance() ? 1 : 0)
        """)
        val result = runPine(compiled, bar, mes, m5, security = context)
        assertEquals(listOf(14.0, 5.0, 24.0, 100.0, 100.50, 100.0, 4.0, 1.0), result.plots.map { it.values.single() })
        assertEquals(setOf(PineFootprintSource.OHLCV_ESTIMATE), result.footprintSources)
        assertTrue(result.logs.last().message.contains("OHLCV 估算"))
        val partial = runPine(compiled, bar, mes, m5, lastBarConfirmed = false,
            security = PineSecurityContext(feed, replay = true, asOf = start + 150_000))
        assertEquals(9.0, partial.plots[2].values.single())
        val missing = runPine(compiled, bar, mes, m5,
            security = PineSecurityContext(mapOf(m1 to minutes.dropLast(1)), replay = true, asOf = start + m5.millis))
        assertTrue(missing.plots[2].values.single().isNaN())
        assertEquals(setOf(PineFootprintSource.UNAVAILABLE), missing.footprintSources)
    }

    @Test fun realtimeFootprintUpdatesFromTradesWithoutAChangedCandle() {
        val compiled = script("f = request.footprint(1)\nplot(f.delta())\nplot(f.total_volume())")
        val session = PineRealtimeSession(compiled, mes, m1, 0, -1, emptyMap())
        val bar = listOf(candle(0))
        val buy = MarketTrade(start + 1000, 10_000, 7, Side.BUY)
        val sell = MarketTrade(start + 5000, 10_025, 3, Side.SELL)
        val unknown = MarketTrade(start + 6000, 10_025, 2)
        fun context(trades: List<MarketTrade>, replay: Boolean = false) = PineSecurityContext(emptyMap(), replay = replay,
            asOf = start + 10_000, footprintTape = OrderFlowSnapshot(mes.symbol, trades, connected = true, startedAtMs = start))
        val first = assertNotNull(session.update(bar, realtime = true, lastConfirmed = false, security = context(listOf(buy))))
        val second = assertNotNull(session.update(bar, realtime = true, lastConfirmed = false, security = context(listOf(buy, sell, unknown))))
        assertEquals(listOf(7.0, 7.0), first.plots.map { it.values.single() })
        assertEquals(listOf(4.0, 12.0), second.plots.map { it.values.single() })
        assertEquals(setOf(PineFootprintSource.CLASSIFIED_TAPE), first.footprintSources)
        assertEquals(setOf(PineFootprintSource.PARTIALLY_CLASSIFIED_TAPE), second.footprintSources)
        val replay = runPine(compiled, bar, mes, m1, lastBarConfirmed = false,
            security = context(listOf(buy), replay = true))
        assertTrue(replay.plots[0].values.single().isNaN())
        assertEquals(setOf(PineFootprintSource.UNAVAILABLE), replay.footprintSources)
    }

    @Test fun classifiedTapeConservesUnknownVolumeAndReportsPriceRowsAndValueArea() {
        val code = script("""
            f = request.footprint(1, 75, 200)
            plot(f.total_volume())
            plot(f.buy_volume())
            plot(f.sell_volume())
            plot(f.total_volume() - f.buy_volume() - f.sell_volume())
            plot(f.delta())
            plot(f.poc().down_price())
            plot(f.vah().up_price())
            plot(f.val().down_price())
            plot(f.get_row_by_price(100.25).total_volume())
            plot(f.get_row_by_price(100.25).has_buy_imbalance() ? 1 : 0)
            plot(f.get_row_by_price(100.25).has_sell_imbalance() ? 1 : 0)
        """)
        // Direction is test input. In particular, the first row's three unknown contracts
        // contribute to its total and the value area, but never to delta or classified volume.
        val trades = listOf(MarketTrade(start, 10_000, 1, Side.BUY),
            MarketTrade(start + 1_000, 10_000, 2, Side.SELL), MarketTrade(start + 2_000, 10_000, 3),
            MarketTrade(start + 3_000, 10_025, 6, Side.BUY), MarketTrade(start + 4_000, 10_025, 1, Side.SELL),
            MarketTrade(start + 5_000, 10_050, 2, Side.BUY), MarketTrade(start + 6_000, 10_050, 3, Side.SELL))
        val table = PineSecurityContext(emptyMap(), asOf = start + m1.millis,
            footprintTape = OrderFlowSnapshot(mes.symbol, trades, connected = true, startedAtMs = start))
        val bar = candle(0).copy(high = 10_050, low = 10_000, volume = 18)
        val result = runPine(code, listOf(bar), mes, m1, security = table)
        assertEquals(listOf(18.0, 9.0, 6.0, 3.0, 3.0, 100.25, 100.50, 100.0, 7.0, 1.0, 0.0),
            result.plots.map { it.values.single() })
        assertEquals(setOf(PineFootprintSource.PARTIALLY_CLASSIFIED_TAPE), result.footprintSources)
    }

    @Test fun originalSessionPulseUsesTwentyCompletedSessionsForItsBaseline() {
        val compiled = fixture("session-pulse")
        val weekdays = generateSequence(LocalDate.of(2026, 9, 28)) { it.plusDays(1) }
            .filter { it.dayOfWeek <= DayOfWeek.FRIDAY }.take(23).toList()
        val zone = ZoneId.of("America/Chicago")
        val minutes = weekdays.flatMapIndexed { session, date ->
            val open = date.atTime(8, 30).atZone(zone).toInstant().toEpochMilli()
            List(360) { slot ->
                val price = 10_000L + (slot % 50) * 25
                Candle(open + slot * m1.millis, price, price + 25, price, price + 25, 100L + session * 13 + slot % 17)
            }
        }
        val finalMinutes = minutes.takeLast(15)
        val expected = log2(finalMinutes.sumOf { requireNotNull(it.volume) } /
            finalMinutes.sumOf { requireNotNull(it.volume) - (22 - (2 + 21) / 2.0) * 13 })
        for (frame in listOf(m1, m5)) {
            val bars = if (frame == m1) minutes else aggregateCmeElectronicBars(minutes, frame, minutes.first().timeMs)
            val context = PineSecurityContext(mapOf(m1 to minutes), electronic = true, replay = true, asOf = minutes.last().timeMs + m1.millis)
            val result = runPine(compiled, bars, mes, frame, security = context)
            assertEquals(bars.size, result.plots[0].values.size)
            assertEquals(expected, result.plots.single { it.title == "Pulse core" }.values.last(), 1e-10)
            val text = result.paneTables.single().cells.values.map { it.text }
            assertEquals(frame == m1, "no footprint data" in text)
        }
    }
}
