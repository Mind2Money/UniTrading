package com.unitrading.chart.pine

import com.unitrading.app.IndicatorController
import com.unitrading.app.IndicatorSettings
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.broker.BrokerFuturesId
import com.unitrading.broker.NativeContinuousStatus
import com.unitrading.broker.NativeRollPhase
import com.unitrading.broker.NativeHistoryVersion
import com.unitrading.broker.NativeFuturesMode
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class PinePhaseTwoMarketTest {
    private val frame = Timeframe.M1
    private val anchor = Instant.parse("2026-12-01T15:00:00Z").toEpochMilliseconds()
    private val mes = Instrument("MESZ6", "Micro E-mini S&P 500", "Futures", 2, 25, 1)
    private val mnq = mes.copy(symbol = "MNQZ6")
    private fun candle(time: Long, close: Long) = Candle(time, close, close + 50, close - 50, close, 10)
    private fun compile(code: String) = compilePine("//@version=6\nindicator(\"Phase 2 market\", overlay=true)\n" + code.trimIndent())
    private val chart = List(7) { candle(anchor + it * frame.millis, 550_000L + it * 25) }

    @Test fun onlyTheRequestedMarketRevisionResetsAnMtfCheckpointEvenAtIdenticalPrices() {
        assertOnlyRequestedTargetResets { symbol, revision, ready ->
            NativeHistoryVersion(symbol, 2027, revision, NativeFuturesMode.BACK_ADJUSTED, ready)
        }
    }

    @Test fun onlyTheRequestedRawFingerprintResetsAnMtfCheckpointEvenAtIdenticalPrices() {
        assertOnlyRequestedTargetResets { symbol, raw, ready ->
            NativeHistoryVersion(symbol, 2027, 1, NativeFuturesMode.BACK_ADJUSTED, ready,
                sourceRevisionFingerprint = raw, marketSource = "fixture")
        }
    }

    private fun assertOnlyRequestedTargetResets(stamp: (String, Long, Boolean) -> NativeHistoryVersion) {
        val script = compile("""
            count() =>
                varip int n = 0
                if barstate.isnew
                    n := 0
                n += 1
                n
            plot(request.security("MNQZ6", "5", count()))
        """)
        val period = Timeframe.M5
        val key = mnq.symbol to period
        val unused = "ES1!" to period
        val rows = listOf(candle(anchor, 2_460_000), candle(anchor + period.millis, 2_460_100))
        val cache = PineTargetCache()
        val runtime = PineRealtimeSession(script, mes, frame, 0, 0, emptyMap())
        fun context(wanted: Long, other: Long, step: Long, ready: Boolean = true, targets: PineTargetCache = cache) = PineSecurityContext(emptyMap(),
            asOf = chart.last().timeMs + step, instruments = listOf(mes, mnq), crossFeeds = mapOf(key to rows), targetCache = targets,
            versions = PineHistoryVersions(cross = mapOf(key to stamp(mnq.symbol, wanted, ready), unused to stamp(unused.first, other, true))))
        val before = assertNotNull(runtime.update(chart, true, false, context(1, 1, 1_000)))
        val same = assertNotNull(runtime.update(chart, true, false, context(1, 2, 2_000)))
        assertTrue(before === same)
        val oldMisses = cache.misses
        assertFailsWith<PineSecurityPending> { runtime.update(chart, true, false, context(2, 2, 3_000, false)) }
        val rebuilt = assertNotNull(runtime.update(chart, true, false, context(2, 2, 4_000)))
        val restarted = assertNotNull(PineRealtimeSession(script, mes, frame, 0, 0, emptyMap())
            .update(chart, true, false, context(2, 2, 4_000, targets = PineTargetCache())))
        assertTrue(cache.misses > oldMisses)
        assertEquals(restarted.plots.single().values.toList(), rebuilt.plots.single().values.toList())
    }

    @Test fun copiesOfPeriodsFromDifferentMarketSourcesCannotBeMixed() {
        val period = Timeframe.M5
        val base = NativeHistoryVersion(mes.symbol, 2027, 1, NativeFuturesMode.UNADJUSTED, true,
            sourceRevisionFingerprint = 3L, marketSource = "demo")
        val series = chart.filterIndexed { index, _ -> index % 5 == 0 }
        val script = compile("""plot(request.security(syminfo.tickerid, "5", close))""")
        fun run(version: NativeHistoryVersion) = runPine(script, chart, mes, frame,
            security = PineSecurityContext(mapOf(period to series), versions = PineHistoryVersions(base, mapOf(period to version))))
        assertFailsWith<PineSecurityPending> { run(base.copy(marketSource = "other")) }
        assertTrue(run(base.copy(sourceRevisionFingerprint = 4L)).plots.single().values.any { it.isFinite() })
    }

    @Test fun anInteriorCrossSymbolCorrectionMatchesColdRecalculationAtAnIdenticalTail() {
        val period = Timeframe.M5
        val key = mnq.symbol to period
        val main = List(42) { candle(anchor + it * frame.millis, 550_000L + it * 25) }
        val original = List(9) { candle(anchor + it * period.millis, 2_460_000L + it * 25) }
        val corrected = original.mapIndexed { i, row -> if (i == 3) row.copy(close = row.close + 25) else row }
        val script = compile("""
            string target = input.string("MNQZ6")
            other = request.security(target, "5", ta.ema(close, 3))
            plot(close - other)
        """)
        fun market(rows: List<Candle>, fingerprint: Long, cache: PineTargetCache) = PineSecurityContext(emptyMap(),
            asOf = main.last().timeMs + frame.millis, instruments = listOf(mes, mnq), crossFeeds = mapOf(key to rows),
            targetCache = cache, versions = PineHistoryVersions(cross = mapOf(key to NativeHistoryVersion(mnq.symbol,
                2027, 1, NativeFuturesMode.BACK_ADJUSTED, true, sourceRevisionFingerprint = fingerprint))))
        fun session() = PineRealtimeSession(script, mes, frame, 0, 0, emptyMap())
        val runtime = session()
        val cache = PineTargetCache()
        val old = assertNotNull(runtime.update(main, false, true, market(original, 31, cache)))
        val updated = assertNotNull(runtime.update(main, false, true, market(corrected, 32, cache)))
        val cold = assertNotNull(session().update(main, false, true, market(corrected, 32, PineTargetCache())))
        assertEquals(original.last(), corrected.last())
        assertFalse(old.plots.single().values.toList() == updated.plots.single().values.toList())
        assertEquals(cold.plots.single().values.toList(), updated.plots.single().values.toList())
    }

    @Test fun anOpenSameTimeframePeerOnlyReevaluatesTheOpenChartBar() {
        val key = mnq.symbol to frame
        val main = List(24) { candle(anchor + it * frame.millis, 550_000L + it * 25) }
        val original = List(24) { candle(anchor + it * frame.millis, 2_460_000L + it * 25) }
        val changed = original.dropLast(1) + original.last().let { it.copy(close = it.close + 25, high = it.high + 25) }
        val repaired = changed.mapIndexed { index, bar -> if (index == 12) bar.copy(close = bar.close - 25) else bar }
        val stamp = NativeHistoryVersion(mnq.symbol, 2027, 1L, NativeFuturesMode.UNADJUSTED, true)
        val script = compile("""
            [peerHigh, peerClose] = request.security("MNQZ6", timeframe.period, [high, close])
            plot(ta.ema(peerHigh + peerClose + close, 3))
        """)
        fun session() = PineRealtimeSession(script, mes, frame, 0, 0, emptyMap())
        fun market(rows: List<Candle>, version: NativeHistoryVersion = stamp, at: Long = main.last().timeMs + 500,
            cache: PineTargetCache = PineTargetCache(), meter: PineExecutionMetrics = PineExecutionMetrics()) =
            PineSecurityContext(emptyMap(), asOf = at, instruments = listOf(mes, mnq), crossFeeds = mapOf(key to rows),
                targetCache = cache, versions = PineHistoryVersions(cross = mapOf(key to version))).also { it.executionMetrics = meter }
        val running = session()
        val meter = PineExecutionMetrics()
        val cache = PineTargetCache()
        val warm = assertNotNull(running.update(main, true, false, market(original, cache = cache, meter = meter)))
        val firstCount = meter.chartBars
        val openUpdate = assertNotNull(running.update(main, true, false, market(changed, cache = cache, meter = meter)))
        val newCold = assertNotNull(session().update(main, true, false, market(changed)))
        assertEquals(firstCount + 1, meter.chartBars)
        assertEquals(newCold.plots.single().values.toList(), openUpdate.plots.single().values.toList())
        assertTrue(warm.plots.single().values.last() != openUpdate.plots.single().values.last())
        assertEquals(warm.plots.single().values.dropLast(1), openUpdate.plots.single().values.dropLast(1))

        val closedRevision = stamp.copy(historyRevision = 2L)
        val afterRepair = assertNotNull(running.update(main, true, false, market(repaired, closedRevision, cache = cache, meter = meter)))
        val repairedCold = assertNotNull(session().update(main, true, false, market(repaired, closedRevision)))
        assertEquals(firstCount + 1 + main.size, meter.chartBars)
        assertEquals(repairedCold.plots.single().values.toList(), afterRepair.plots.single().values.toList())
    }

    @Test fun timeAndPriceInputsPairAndReloadAcrossAnAnchorEdit() = runTest {
        val script = compile("""
            enabled = input.bool(true, "Enable")
            int from = input.time(defval=timestamp("1 Dec 2026 09:00 -0600"), title="From", group="Anchor", inline="1", confirm=true, active=enabled)
            float level = input.price(5500.25, "Level", group="Anchor", inline="1", confirm=true, active=enabled)
            plot(time >= from ? level : na)
        """)
        val first = pineInputAnchors(script.inputs).single()
        val time = assertNotNull(first.time)
        val price = assertNotNull(first.price)
        assertTrue(first.confirm)
        assertEquals(anchor.toDouble(), time.parse(time.defaultValue))
        assertEquals(5500.25, price.parse(price.defaultValue))
        assertEquals(anchor.toDouble(), time.parse(anchor.toString()))
        assertEquals(null, time.parse("31 Feb 2026 12:00 UTC"))
        assertEquals(null, price.parse("Infinity"))
        assertFalse(price.enabled(mapOf(script.inputs.first().key to "false")))
        val distinct = pineInputAnchors(listOf(time, price.copy(group = "Other")))
        assertEquals(2, distinct.size)
        val picked = first.values(anchor + frame.millis, 5501.50)
        val store = MemorySnapshotStore()
        val config = IndicatorConfig("anchors", IndicatorKind.PINE, pineSource = """
            //@version=6
            indicator("Phase 2 market", overlay=true)
            enabled = input.bool(true, "Enable")
            int from = input.time(defval=timestamp("1 Dec 2026 09:00 -0600"), title="From", group="Anchor", inline="1", confirm=true, active=enabled)
            float level = input.price(5500.25, "Level", group="Anchor", inline="1", confirm=true, active=enabled)
            plot(time >= from ? level : na)
        """.trimIndent(), pineInputs = picked)
        assertTrue(IndicatorController(store).apply(IndicatorSettings(listOf(config))))
        val restored = IndicatorController(store).settings.value.indicators.single()
        assertEquals(picked, restored.pineInputs)
        val historical = runPine(script, chart, mes, frame, inputOverrides = restored.pineInputs)
        assertTrue(historical.plots.single().values.first().isNaN())
        assertTrue(historical.plots.single().values.drop(1).all { it == 5501.50 })
        val live = PineRealtimeSession(script, mes, frame, 0, 0, restored.pineInputs)
        for (last in listOf(550_125L, 550_775L)) {
            val sample = chart.dropLast(1) + candle(chart.last().timeMs, last)
            val current = assertNotNull(live.update(sample, true, false))
            assertEquals(historical.plots.single().values.toList(), current.plots.single().values.toList())
        }
        assertFailsWith<PineException> { compile("plot(input.time(1.25))") }
        assertFailsWith<PineException> { compile("plot(input.price(close))") }
        assertFailsWith<PineException> { compile("plot(input.price(1, confirm=barstate.islast))") }
        assertFailsWith<PineException> { compile("plot(input.time(1, options=[1, 2]))") }
        assertFailsWith<PineException> { compile("plot(input.time(timestamp(\"unknown date\")))") }
    }

    @Test fun tickerRoutesMatchTheSessionAndKeepReplayCutoffs() {
        val script = compile("""
            simple string eth = ticker.new(prefix="CME_MINI", ticker="MESZ6", session=session.regular)
            simple string regular = ticker.modify(tickerid=eth, session="us_regular")
            simple string other = ticker.inherit(from_tickerid=regular, symbol="CME_MINI:MNQZ6")
            simple string native = ticker.standard(symbol=regular)
            plot(request.security(eth, "5", close))
            plot(request.security(regular, "5", syminfo.session == "us_regular" ? close : -close))
            plot(request.security(other, "5", close))
            plot(request.security(native, "5", close))
        """)
        val target = Timeframe.M5
        fun feed(prior: Long, current: Long, forming: Long) = listOf(candle(anchor - target.millis, prior),
            candle(anchor, current), candle(anchor + target.millis, forming))
        val rthKey = pineSessionFeedKey(mes.symbol, true) to target
        val mnqKey = pineSessionFeedKey(mnq.symbol, true) to target
        val cache = PineTargetCache()
        fun security(clock: Long, forming: Long = 550_150L, replay: Boolean = false) =
            PineSecurityContext(mapOf(target to feed(549_900, 550_025, 550_050)), asOf = clock, replay = replay,
                instruments = listOf(mes, mnq), crossFeeds = mapOf(rthKey to feed(549_975, 550_100, forming),
                    mnqKey to feed(2_450_000, 2_460_050, 2_460_150)), targetCache = cache)
        val context = security(anchor + 7 * frame.millis)
        val history = runPine(script, chart, mes, frame, security = context)
        assertEquals(listOf(5500.25, 5501.0, 24600.50, 5500.25), history.plots.map { it.values.last() })
        assertEquals(setOf(rthKey, mnqKey), context.crossRequested)
        assertEquals(setOf(target), context.requested)
        val early = runPine(script, chart.take(3), mes, frame, security = security(anchor + 3 * frame.millis, replay = true))
        assertEquals(listOf(5499.0, 5499.75, 24500.0, 5499.0), early.plots.map { it.values.last() })

        val realtime = PineRealtimeSession(script, mes, frame, 0, 0, emptyMap())
        val before = assertNotNull(realtime.update(chart, true, false, security(anchor + 6 * frame.millis + 10_000)))
        val after = assertNotNull(realtime.update(chart, true, false, security(anchor + 6 * frame.millis + 20_000, 550_275)))
        assertEquals(5501.50, before.plots[1].values.last())
        assertEquals(5502.75, after.plots[1].values.last())
        assertEquals(before.plots[1].values.dropLast(1), after.plots[1].values.dropLast(1))
        assertEquals(before.plots[0].values.toList(), after.plots[0].values.toList())

        val sameFrame = compile("""plot(request.security(ticker.modify("MESZ6", "us_regular"), "1", close))""")
        val oneMinuteKey = pineSessionFeedKey(mes.symbol, true) to frame
        val sameContext = PineSecurityContext(emptyMap(), crossFeeds = mapOf(oneMinuteKey to chart.map { candle(it.timeMs, 550_500) }))
        assertEquals(5505.0, runPine(sameFrame, chart, mes, frame, security = sameContext).plots.single().values.last())
        val standard = compile("""plot(request.security(ticker.standard(), "1", close))""")
        val standardKey = pineSessionFeedKey(mes.symbol, false) to frame
        val onRegular = PineSecurityContext(emptyMap(), regular = true,
            crossFeeds = mapOf(standardKey to chart.map { candle(it.timeMs, 550_325) }))
        assertEquals(5503.25, runPine(standard, chart, mes, frame, security = onRegular).plots.single().values.last())
        assertFailsWith<PineException> { compile("ticker.standard(1)") }
        assertFailsWith<PineException> { compile("ticker.inherit(\"CME_MINI:MESZ6\")") }
        assertFailsWith<PineException> { compile("ticker.new(\"CME_MINI\", 1)") }
        assertFailsWith<PineException> { compile("ticker.modify(tickerid=\"MESZ6\", session=1)") }
    }

    @Test fun liveRequestRetainsTheTargetSessionOnTheElectronicChart() {
        val script = compile("""
            measure() =>
                varip int updates = 0
                if barstate.isnew
                    updates := 0
                updates += 1
                syminfo.session == "us_regular" ? updates : -updates
            plot(request.security(ticker.modify("MESZ6", "us_regular"), "5", measure()))
        """)
        val cache = PineTargetCache()
        val key = pineSessionFeedKey(mes.symbol, true) to Timeframe.M5
        val session = PineRealtimeSession(script, mes, frame, 0, 0, emptyMap())
        fun update(price: Long, offset: Long): List<Double> {
            val security = PineSecurityContext(emptyMap(), electronic = true, asOf = chart.last().timeMs + offset,
                crossFeeds = mapOf(key to listOf(candle(anchor, 550_000), candle(anchor + Timeframe.M5.millis, price))),
                targetCache = cache)
            return assertNotNull(session.update(chart, realtime = true, lastConfirmed = false, security)).plots.single().values.toList()
        }
        val first = update(550_125, 10_000)
        val second = update(550_300, 25_000)
        assertEquals(1.0, first.last())
        assertEquals(2.0, second.last())
        assertEquals(first.dropLast(1), second.dropLast(1))
    }

    @Test fun unavailablePriceModifiersDoNotReadUnmodifiedDailyBars() {
        val target = Timeframe.D1
        val data = PineSecurityContext(mapOf(target to listOf(candle(anchor, 549_900))))
        val settlement = compile("""plot(request.security(ticker.modify("MESZ6", settlement_as_close=settlement_as_close.on), "D", close))""")
        assertTrue(assertFailsWith<PineException> { runPine(settlement, chart, mes, frame, security = data) }
            .message.orEmpty().contains("结算价"))
        val adjusted = compile("""plot(request.security(ticker.new("CME_MINI", "MESZ6", adjustment=adjustment.dividends), "1", close))""")
        assertTrue(assertFailsWith<PineException> { runPine(adjusted, chart, mes, frame, security = data) }
            .message.orEmpty().contains("分红"))
        val stripped = compile("""plot(request.security(ticker.standard(ticker.modify("MESZ6", settlement_as_close=settlement_as_close.off)), "1", close))""")
        assertEquals(5501.50, runPine(stripped, chart, mes, frame).plots.single().values.last())
        val unsupported = compile("""plot(request.security(ticker.modify("MESZ6", "unknown_session"), "1", close))""")
        assertFailsWith<PineException> { runPine(unsupported, chart, mes, frame) }
    }

    @Test fun nativePriceOverridesUseTheSharedRawAndAdjustedFeeds() {
        val id = BrokerFuturesId("fixture", 400, 300, 200, "MESZ6")
        val native = mes.copy(symbol = "MES1!", isContinuous = true, tradeSymbol = id.symbol,
            nativeContinuous = NativeContinuousStatus(1, NativeRollPhase.ACTIVE, id, backAdjusted = true))
        val otherMode = chart.map { it.copy(close = it.close - 500L) }
        val rawKey = pineSessionFeedKey(native.symbol, false, false) to frame
        val security = PineSecurityContext(emptyMap(), crossFeeds = mapOf(rawKey to otherMode), instruments = listOf(native))
        val script = compile("""
            rawId = ticker.modify(syminfo.tickerid, backadjustment=backadjustment.off)
            inherited = ticker.inherit(syminfo.tickerid, "CME_MINI:MES1!")
            plot(request.security(rawId, "1", close))
            plot(request.security(inherited, "1", close))
            plot(request.security(ticker.standard(syminfo.tickerid), "1", close))
            plot(syminfo.ticker == "MES1!" and str.contains(syminfo.current_contract, "MESZ6") ? 1 : 0)
        """)
        assertEquals(listOf(5496.50, 5501.50, 5496.50, 1.0),
            runPine(script, chart, native, frame, security = security).plots.map { it.values.last() })
    }

}
