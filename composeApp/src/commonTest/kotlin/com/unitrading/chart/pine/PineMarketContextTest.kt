package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.FuturesContractSpec
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.broker.cmeElectronicSessionAt
import com.unitrading.broker.usesCmeElectronicSession
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class PineMarketContextTest {
    private val es = Instrument("@ES", "ES", "Futures", 2, tickSize = 25,
        tickValueMicrosPerLot = 12_500_000, minLotsHundredths = 100, quantityDecimals = 0, isContinuous = true,
        futures = FuturesContractSpec("ES", "CME", 50.0))
    private val nq = es.copy(symbol = "NQ", name = "NQ", tickValueMicrosPerLot = 5_000_000,
        futures = FuturesContractSpec("NQ", "CME", 20.0))
    private val generic = Instrument("TEST", "Test", "Futures", 2, tickValueMicrosPerLot = 1)

    private fun script(body: String) =
        compilePine("//@version=6\nindicator(\"Market context\")\n${body.trimIndent()}")
    private fun candle(time: Long) = Candle(time, 100, 100, 100, 100, 1)
    private fun time(text: String) = Instant.parse(text).toEpochMilliseconds()
    private fun values(result: PineResult, index: Int = 0) = result.plots[index].values.toList()

    @Test fun bidAndAskAreMissingOnTimeBasedCharts() {
        val code = script("""
            series float offer = ask
            series float demand = bid
            plot(offer)
            plot(demand)
            plot(ask[1] - bid[1])
            spread = not na(bid) and not na(ask) and ask >= bid ? ask - bid : na
            plot(nz(spread, 1.25))
        """)
        for (frame in listOf(Timeframe.ofSeconds(1), Timeframe.M1, Timeframe.M5, Timeframe.M15)) {
            val bars = listOf(candle(0), candle(frame.millis))
            val result = runPine(code, bars, es, frame, lastBarConfirmed = false)
            for (index in 0..2) assertTrue(values(result, index).all { it.isNaN() })
            assertEquals(listOf(1.25, 1.25), values(result, 3))
        }
    }

    @Test fun userVariablesAndParametersCanShadowQuoteNames() {
        val code = script("""
            spread(float ask) =>
                float bid = 99.0
                ask - bid
            float ask = 101.0
            plot(ask)
            plot(spread(ask))
            plot(bid)
        """)
        val result = runPine(code, listOf(candle(0)), es, Timeframe.M1)
        assertEquals(101.0, values(result).single())
        assertEquals(2.0, values(result, 1).single())
        assertTrue(values(result, 2).single().isNaN())
    }

    @Test fun futuresMetadataAndQualifiers() {
        val code = script("""
            simple string id = syminfo.tickerid
            simple string root = syminfo.root
            simple float pv = syminfo.pointvalue
            simple float mc = syminfo.mincontract
            simple int move = syminfo.minmove
            simple int scale = syminfo.pricescale
            plot(id == "@ES" and root == "ES" and syminfo.prefix == "CME_MINI" ? 1 : 0)
            plot(syminfo.ticker == "@ES" and syminfo.type == "futures" ? 1 : 0)
            plot(pv)
            plot(mc)
            plot(move == 25 and scale == 100 and move / float(scale) == syminfo.mintick ? 1 : 0)
            plot(timeframe.main_period == "1" and not timeframe.isticks ? 1 : 0)
            plot(session.regular == "regular" and session.extended == "extended" ? 1 : 0)
        """)
        val result = runPine(code, listOf(candle(0)), es, Timeframe.M1)
        assertEquals(listOf(1.0, 1.0, 50.0, 1.0, 1.0, 1.0, 1.0),
            result.plots.map { it.values.last() })
        val unknown = runPine(script("plot(syminfo.pointvalue)"), listOf(candle(0)), generic, Timeframe.M1)
        assertTrue(unknown.plots.single().values.last().isNaN())
    }

    @Test fun metadataComesFromTheBrokerAndLegacyContractsKeepTheirSpecifications() {
        val code = script("""
            plot(syminfo.pointvalue)
            plot(syminfo.mincontract)
            plot(syminfo.root == "FGBL" and syminfo.prefix == "EUREX" and syminfo.type == "futures" ? 1 : 0)
        """)
        val other = es.copy(symbol = "FGBLZ6", name = "FGBL", tickSize = 1, tickValueMicrosPerLot = 11_250_000,
            isContinuous = false, minLotsHundredths = 200, futures = FuturesContractSpec("FGBL", "EUREX", 1125.125))
        val result = runPine(code, listOf(candle(0)), other, Timeframe.M1)
        assertEquals(listOf(1125.125, 2.0, 1.0), result.plots.map { it.values.single() })

        val legacy = runPine(code, listOf(candle(0)), es.copy(futures = null), Timeframe.M1)
        assertEquals(listOf(50.0, 1.0, 0.0), legacy.plots.map { it.values.single() })
    }

    @Test fun expirationAndResolvedUnderlyingComeFromTheBrokerContext() {
        val continuous = es.copy(tradeSymbol = "ESM6", quoteSymbol = "ESH6")
        val dated = es.copy(symbol = "ESM6", isContinuous = false,
            futures = FuturesContractSpec("ES", "CME", 50.0, LocalDate(2026, 6, 18)))
        val check = script("""
            simple string country = syminfo.country
            simple int expiry = syminfo.expiration_date
            plot(syminfo.description == "ES" and country == "US" and syminfo.basecurrency == "" ? 1 : 0)
            plot(syminfo.volumetype == "n/a" ? 1 : 0)
            plot(syminfo.current_contract == "CME_MINI:ESM6" ? 1 : 0)
            plot(expiry)
        """)
        val bars = listOf(candle(0))
        fun run(symbol: Instrument) = runPine(check, bars, symbol, Timeframe.M1).plots.map { it.values.single() }
        assertEquals(listOf(1.0, 1.0, 1.0, Double.NaN), run(continuous))
        val start = time("2026-06-18T05:00:00Z").toDouble()
        assertEquals(listOf(1.0, 1.0, 0.0, start), run(dated))
        assertEquals(listOf(1.0, 1.0, 0.0, Double.NaN), run(continuous.copy(tradeSymbol = null)))
        val request = script("""plot(request.security("CME_MINI:ESM6", "1", syminfo.expiration_date))""")
        assertEquals(start, values(runPine(request, bars, continuous, Timeframe.M1, security = PineSecurityContext(
            emptyMap(), instruments = listOf(dated), crossFeeds = mapOf((dated.symbol to Timeframe.M1) to bars)))).single())
        assertTrue(values(runPine(script("plot(syminfo.expiration_date)"), bars, generic, Timeframe.M1)).single().isNaN())
    }

    @Test fun currencyConstantsStringTableAndSymbolOverloadsRetainTheirType() {
        val code = script("""
            const string usd = string(currency.USD)
            simple string exchange = syminfo.prefix(symbol = ticker.modify("CME_MINI:ESM6", session.regular))
            simple string ticker = syminfo.ticker("CME_MINI:ESM6")
            string dynamic = barstate.isfirst ? "CME_MINI:ESM6" : "COMEX:GCQ6"
            table original = table.new(position.top_right, 1, 1)
            table alias = table(x = original)
            alias.cell(0, 0, string(exchange + ":" + ticker))
            table missing = table(na)
            plot(usd == "USD" and currency.NONE == "NONE" and na(string(x = na)) ? 1 : 0)
            plot(syminfo.prefix(dynamic) == "COMEX" and syminfo.ticker(symbol = dynamic) == "GCQ6" ? 1 : 0)
        """)
        val result = runPine(code, listOf(candle(0), candle(60_000)), es, Timeframe.M1)
        assertEquals(listOf(1.0, 1.0), values(result))
        assertEquals(listOf(0.0, 1.0), values(result, 1))
        assertEquals("CME_MINI:ESM6", result.paneTables.single().cells.values.single().text)
        for (invalid in listOf("s = string(7)", "t = table(label(na))", "x = syminfo.prefix(false)",
            """simple string s = syminfo.ticker(close > open ? "CME:X" : "CME:Y")""")) {
            assertFailsWith<PineException>(invalid) { script("$invalid\nplot(0)") }
        }
    }

    @Test fun identicalStockAndFuturesRootsKeepSeparateMetadataAndRequests() {
        val stock = Instrument("NYSE:ES", "Equity", "股票", 2, tickValueMicrosPerLot = 10_000)
        val code = script("""
            plot(syminfo.pointvalue)
            plot(syminfo.type == "stock" and syminfo.root == "ES" and syminfo.prefix == "NYSE" ? 1 : 0)
        """)
        val result = runPine(code, listOf(candle(0)), stock, Timeframe.M1)
        assertTrue(values(result).single().isNaN())
        assertEquals(1.0, values(result, 1).single())
        assertEquals(stock, pineResolveSymbol("NYSE:ES", es, listOf(stock)))
        assertEquals(es, pineResolveSymbol("CME_MINI_DL:ES1!", stock, listOf(es)))
        assertEquals(es, pineResolveSymbol("ES", es, emptyList()))
        assertNull(pineResolveSymbol("CME_MINI:ES2!", es, listOf(stock)))
        assertNull(pineResolveSymbol("CME_MINI:ESZ6", es, listOf(stock)))
        assertNull(pineResolveSymbol("COMEX:ES1!", es, listOf(stock)))
        assertTrue(!usesCmeElectronicSession(stock.copy(symbol = "ES")))
    }

    @Test fun mainContextRemainsStableInCrossSymbolRequests() {
        val minute = List(10) { candle(it * 60_000L) }
        val five = listOf(candle(0), candle(300_000))
        val code = script("""
            result = request.security("CME_MINI:NQ1!", "5",
                 syminfo.root == "NQ" and
                 syminfo.main_tickerid == "TEST" and
                 timeframe.period == "5" and timeframe.main_period == "1")
            plot(result ? 1 : 0)
        """)
        val context = PineSecurityContext(emptyMap(), instruments = listOf(nq),
            crossFeeds = mapOf((nq.symbol to Timeframe.M5) to five))
        val result = runPine(code, minute, generic, Timeframe.M1, security = context)
        assertEquals(1.0, result.plots.single().values.last())
    }

    @Test fun targetCacheSeparatesMainTimeframes() {
        val target = listOf(candle(0), candle(300_000))
        val cache = PineTargetCache()
        val code = script("""
            plot(request.security("", "5", timeframe.main_period == "1" ? 1 : 2))
        """)
        fun context() = PineSecurityContext(mapOf(Timeframe.M5 to target), targetCache = cache)
        val one = runPine(code, List(10) { candle(it * 60_000L) }, generic, Timeframe.M1, security = context())
        val two = runPine(code, List(5) { candle(it * 120_000L) }, generic,
            Timeframe.ofSeconds(120), security = context())
        assertEquals(1.0, one.plots.single().values.last())
        assertEquals(2.0, two.plots.single().values.last())
    }

    @Test fun declaredMainPeriodSurvivesNestedRequests() {
        val minute = List(15) { candle(it * Timeframe.M1.millis) }
        val five = List(3) { candle(it * Timeframe.M5.millis) }
        val fifteen = Timeframe.ofMinutes(15)
        val code = compilePine("""
            //@version=6
            indicator("Declared market context", timeframe="5")
            nested() => request.security("", "1", timeframe.period == "1" and timeframe.main_period == "5" and syminfo.main_tickerid == "@ES")
            plot(request.security("", "15", nested()) ? 1 : 0)
        """.trimIndent())
        val result = runPine(code, minute, es, Timeframe.M1, security =
            PineSecurityContext(mapOf(Timeframe.M1 to minute, Timeframe.M5 to five, fifteen to listOf(candle(0)))))
        assertEquals(1.0, values(result).last())
    }

    @Test fun electronicSessionAcrossMidnightAndDst() {
        assertTrue(usesCmeElectronicSession(es.symbol))
        val open = time("2026-03-08T22:00:00Z")
        val session = assertNotNull(cmeElectronicSessionAt(open))
        assertEquals(open, session.openMs)
        val close = session.closeMs
        val bars = listOf(candle(open), candle(open + 60_000), candle(close - 60_000))
        val code = script("""
            plot(session.isfirstbar ? 1 : 0)
            plot(session.islastbar ? 1 : 0)
            plot(session.isfirstbar_regular ? 1 : 0)
            plot(session.islastbar_regular ? 1 : 0)
            plot(session.ismarket and not session.ispremarket and not session.ispostmarket ? 1 : 0)
            plot(syminfo.session == session.regular ? 1 : 0)
        """)
        val result = runPine(code, bars, es, Timeframe.M1,
            security = PineSecurityContext(emptyMap(), electronic = true))
        assertEquals(listOf(1.0, 0.0, 0.0), values(result, 0))
        assertEquals(listOf(0.0, 0.0, 1.0), values(result, 1))
        assertEquals(values(result, 0), values(result, 2))
        assertEquals(values(result, 1), values(result, 3))
        assertEquals(listOf(1.0, 1.0, 1.0), values(result, 4))
        assertEquals(listOf(1.0, 1.0, 1.0), values(result, 5))
        val partial = runPine(code, bars.dropLast(1), es, Timeframe.M1,
            security = PineSecurityContext(emptyMap(), electronic = true))
        assertEquals(listOf(0.0, 0.0), values(partial, 1))
        val truncated = runPine(code, bars.drop(1), es, Timeframe.M1,
            security = PineSecurityContext(emptyMap(), electronic = true))
        assertEquals(listOf(0.0, 0.0), values(truncated, 0))
    }

    @Test fun prefixedRthContractKeepsTheSubsessionAndItsShortFinalHour() {
        val open = time("2026-03-09T13:30:00Z")
        val close = time("2026-03-09T20:15:00Z")
        val bars = List(7) { candle(open + it * Timeframe.H1.millis) }
        val prefixed = es.copy(symbol = "CME_MINI:ES1!")
        val result = runPine(script("""
            plot(syminfo.session == "us_regular" ? 1 : 0)
            plot(session.isfirstbar ? 1 : 0)
            plot(session.isfirstbar_regular ? 1 : 0)
            plot(session.islastbar_regular ? 1 : 0)
            plot(session.islastbar ? 1 : 0)
            plot(time_close)
        """), bars, prefixed, Timeframe.H1,
            security = PineSecurityContext(emptyMap(), regular = true))
        assertEquals(List(7) { 1.0 }, values(result, 0))
        assertEquals(listOf(1.0) + List(6) { 0.0 }, values(result, 1))
        assertEquals(List(7) { 0.0 }, values(result, 2))
        assertEquals(List(7) { 0.0 }, values(result, 3))
        assertEquals(List(6) { 0.0 } + 1.0, values(result, 4))
        assertEquals(close.toDouble(), values(result, 5).last())
    }

    @Test fun replayRegularClockSkipsTheHolidayAndMarksTheShortFinalHour() {
        val bars = listOf("2026-11-25T20:30:00Z", "2026-11-27T14:30:00Z", "2026-11-27T17:30:00Z")
            .map { candle(time(it)) }
        val result = runPine(script("""
            plot(session.islastbar ? 1 : 0)
            plot(time_close)
            plot(time("1D", 0, -1))
        """), bars, es, Timeframe.H1, security = PineSecurityContext(emptyMap(), regular = true, replay = true))
        assertEquals(listOf(1.0, 0.0, 1.0), values(result))
        assertEquals(time("2026-11-27T18:15:00Z").toDouble(), values(result, 1).last())
        assertEquals(bars[1].timeMs.toDouble(), values(result, 2).first())
    }

    @Test fun replayRightEdgeIsNotSessionClose() {
        val open = time("2026-03-08T22:00:00Z")
        val code = script("""
            plot(session.islastbar ? 1 : 0)
            plot(session.ismarket[1] ? 1 : 0)
            plot(session.ismarket[1] == false ? 1 : 0)
        """)
        val result = runPine(code, listOf(candle(open), candle(open + 60_000)), es, Timeframe.M1,
            security = PineSecurityContext(emptyMap(), electronic = true, replay = true,
                asOf = open + 120_000))
        assertEquals(listOf(0.0, 0.0), values(result, 0))
        assertEquals(listOf(0.0, 1.0), values(result, 1))
        assertEquals(listOf(1.0, 0.0), values(result, 2))
    }
}
