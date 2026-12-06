package com.unitrading.chart.pine

import com.unitrading.app.IndicatorController
import com.unitrading.app.IndicatorSettings
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class PineRoundThreeFixtureTest {
    private val mes = Instrument("@MES", "MES", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 1, isContinuous = true)
    private val start = Instant.parse("2026-11-02T07:40:00Z").toEpochMilliseconds()
    private fun candle(index: Int, price: Long) = Candle(start + index * 60_000L, price, price + 25, price - 25, price, 1)
    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/pine-v6/$name.pine")).bufferedReader().use { it.readText() }
    private fun script(body: String) = compilePine("//@version=6\nindicator(\"Methods\", overlay = true)\n" + body.trimIndent())
    private fun run(compiled: PineScript, bars: List<Candle>) = runPine(compiled, bars, mes, Timeframe.M1)

    @Test fun upstreamMethodsProducePivotAgeAndPriceDistance() {
        val prices = listOf(1000L, 1200, 1200, 1300, 1150, 1200, 1250, 1350, 1400)
        val result = run(compilePine(fixture("functions-and-methods")), prices.mapIndexed(::candle))
        assertEquals(PinePlotStyle.STEPLINE, result.plots[3].style)
        assertEquals(11.25, result.plots[3].values.last())
        assertEquals(24.4, result.plots[5].values.last(), 1e-9)
        assertEquals(4.0, result.plots[6].values.last())
    }

    @Test fun longUpstreamLiqSweepProducesSessionBoxesAndPriceLevels() = runTest {
        val source = fixture("liq-sweep-ifvg")
        assertTrue(source.length > 32_768)
        val store = MemorySnapshotStore()
        val config = IndicatorConfig("liq-sweep", IndicatorKind.PINE, pineSource = source)
        assertTrue(IndicatorController(store).apply(IndicatorSettings(listOf(config))))
        val restored = assertNotNull(IndicatorController(store).settings.value.indicators.single().pineSource)
        assertEquals(source, restored)
        val bars = List(1_800) { index -> candle(index, 523_000L + (index % 61) * 25L) }
        val result = run(compilePine(restored), bars)
        assertTrue(result.drawings.any { it is PineDrawing.Box && it.byTime })
        assertTrue(result.drawings.any { it is PineDrawing.Line && it.byTime })
        assertEquals(2, result.fills.size)
        assertTrue(result.plots.all { it.values.last().isFinite() })
    }

    @Test fun chainsResolveBuiltInsAndOverloadedMethodsByReceiverAndArgumentType() {
        val compiled = script("""
            type Counter
                float total = 0
            method add(Counter self, float amount = 1) =>
                self.total += amount
                self
            method value(Counter self) => self.total
            method value(float self) => self * 2
            method read(array<float> self, int index) => self.get(index)
            method read(array<float> self, float extra) => self.sum() + extra
            through(x) => x.copy().read(0)
            var Counter state = Counter.new()
            a = array.from(close, high)
            plot(state.add(amount = 3).add().total)
            plot(state.value().value())
            plot(through(a))
            plot(a.copy().read(0.5))
            plot(line.new(0, close, 1, high).copy().get_y2())
        """)
        val bars = listOf(candle(0, 1000), candle(1, 1100))
        val result = run(compiled, bars)
        assertEquals(listOf(4.0, 8.0), result.plots[0].values.toList())
        assertEquals(listOf(8.0, 16.0), result.plots[1].values.toList())
        assertEquals(listOf(10.0, 11.0), result.plots[2].values.toList())
        assertEquals(listOf(20.75, 22.75), result.plots[3].values.toList())
        assertEquals(listOf(10.25, 11.25), result.plots[4].values.toList())
    }

    @Test fun rejectsAnUntypedReceiverAndRecursiveMethod() {
        val noReceiver = assertFailsWith<PineException> { script("method amount(x) => x") }
        assertTrue(noReceiver.message.orEmpty().contains("接收参数"))
        val recursion = assertFailsWith<PineException> {
            script("""
                method amount(float x) => x.other()
                method other(float x) => x.amount()
                plot(close.amount())
            """)
        }
        assertTrue(recursion.message.orEmpty().contains("递归"))
    }

    @Test fun methodDrawingsAndArrayAliasesRollBackAcrossRealtimeUpdates() {
        val compiled = script("""
            method record(array<float> self, float price) =>
                self.push(price)
                label.new(bar_index, price, "update")
                self
            var array<float> prices = array.new<float>()
            var array<float> alias = prices
            recorded = prices.record(close)
            plot(recorded.sum())
            plot(alias.size())
        """)
        val session = PineRealtimeSession(compiled, mes, Timeframe.M1, 0xFF363A45.toInt(), -1, emptyMap())
        val history = listOf(candle(0, 1000), candle(1, 1200))
        val first = assertNotNull(session.update(history, realtime = true, lastConfirmed = false))
        val changed = assertNotNull(session.update(history.dropLast(1) + candle(1, 1300), realtime = true, lastConfirmed = false))
        assertEquals(22.0, first.plots[0].values.last())
        assertEquals(23.0, changed.plots[0].values.last())
        assertEquals(2.0, changed.plots[1].values.last())
        assertEquals(listOf(10.0, 13.0), changed.drawings.filterIsInstance<PineDrawing.Label>().map { it.y })
    }

    @Test fun extremeOffsetsPreferTheCurrentBarOnATieAndSupportNamedLength() {
        val compiled = script("""
            hi = ta.highestbars(length = 3), lo = ta.lowestbars(close, 3)
            plot(hi)
            plot(lo)
        """)
        val result = run(compiled, listOf(1000L, 1300, 1100, 1300, 800).mapIndexed(::candle))
        assertEquals(listOf(Double.NaN, Double.NaN, -1.0, 0.0, -1.0), result.plots[0].values.toList())
        assertEquals(listOf(Double.NaN, Double.NaN, -2.0, -1.0, 0.0), result.plots[1].values.toList())
    }
}
