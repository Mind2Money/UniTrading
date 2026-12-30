package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PineSecurityTest {
    private val instrument = Instrument("TEST", "Test", "期货", 2, tickValueMicrosPerLot = 1)
    private val minutes = (0..9).map { i -> Candle(i * 60_000L, (i + 1) * 100L, (i + 1) * 100L, (i + 1) * 100L, (i + 1) * 100L, 1) }
    private val five = listOf(Candle(0, 100, 500, 100, 500, 5), Candle(300_000, 600, 1000, 600, 1000, 5))
    private fun script(body: String) = compilePine("//@version=6\nindicator(\"test\")\n${body.trimIndent()}")
    private fun run(body: String, bars: List<Candle> = minutes, feeds: Map<Timeframe, List<Candle>> = mapOf(Timeframe.M5 to five),
        context: PineSecurityContext = PineSecurityContext(feeds)) = runPine(script(body), bars, instrument, Timeframe.M1, security = context)

    @Test fun unusedMarketTuplesDoNotSubscribeButEveryReadAndWriteIsRetained() {
        val prefix = """
            symbol = input.symbol("TEST", "Symbol")
            [h, l, ts] = request.security(symbol, "15", [high, low, time], lookahead=barmerge.lookahead_off)
        """.trimIndent()
        val ctx = PineSecurityContext(emptyMap())
        val unused = script(prefix + "\nplot(close)")
        assertEquals(1, unused.inputs.size)
        assertEquals(10.0, runPine(unused, minutes, instrument, Timeframe.M1, security = ctx).plots.single().values.last())
        assertTrue(ctx.requested.isEmpty() && ctx.crossRequested.isEmpty())
        for (consumer in listOf("plot(h[1])", "f() => l\nplot(f())", "if close > 0\n    h := low\nplot(close)",
            "plot(request.security(syminfo.tickerid, \"5\", ts))")) {
            assertEquals(Timeframe.ofMinutes(15), assertFailsWith<PineSecurityPending> {
                run(prefix + "\n" + consumer)
            }.frame)
        }
        // Preserve nested computations, even when no output uses either column.
        assertFailsWith<PineSecurityPending> {
            run("""[a, b] = request.security("", "15", [high, ta.sma(low, 3)])""" + "\nplot(close)")
        }
        assertFailsWith<PineException> { script(prefix.replace("high, low", "missing, low") + "\nplot(close)") }
    }

    @Test fun higherFeedsShareSixteenSlotsButSameAndLowerStillShareEight() {
        val intervals = listOf(2, 3, 4, 5, 6, 10, 12, 15, 20, 30, 45, 60, 90, 120, 180, 240, 360)
        val feeds = intervals.associate { Timeframe.ofMinutes(it) to five }
        fun reads(n: Int) = intervals.take(n).mapIndexed { index, frame ->
            """[h$index, l$index] = request.security("", "$frame", [high,low])
plot(h$index)"""
        }.joinToString("\n")
        val ctx = PineSecurityContext(feeds)
        run(reads(16), context = ctx)
        assertEquals(16, ctx.requested.size)
        val over = PineSecurityContext(feeds)
        assertTrue(assertFailsWith<PineException> { run(reads(17), context = over) }.detail.contains("16"))
        assertEquals(16, over.requested.size)
        for (higherFirst in listOf(false, true)) {
            val mixed = PineSecurityContext(emptyMap())
            fun higher() = repeat(8) { mixed.trackFeed(Timeframe.H1, "SYM$it", Timeframe.M5, 1) }
            if (higherFirst) higher()
            repeat(7) { mixed.trackFeed(Timeframe.M5, "SYM$it", Timeframe.M5, 2) }
            mixed.trackFeed(Timeframe.M1, null, Timeframe.M5, 3)
            mixed.trackFeed(Timeframe.M1, null, Timeframe.M5, 4)
            if (!higherFirst) higher()
            val error = assertFailsWith<PineException> { mixed.trackFeed(Timeframe.M1, "NEW", Timeframe.M5, 5) }
            assertEquals(5, error.line)
            assertTrue(error.detail.contains("8"))
            assertEquals(16, mixed.requested.size + mixed.crossRequested.size)
        }
    }

    @Test fun liveTaReusesOnlyConfirmedPrefixAndMatchesUncachedSeries() {
        val compiled = script("""
            length = input.int(3, "Length")
            [e,r,a] = request.security("", "5", [ta.ema(close, length), ta.rsi(close, 3), ta.atr(3)])
            plot(e)
            plot(r)
            plot(a)
        """)
        val cache = PineTargetCache()
        val base = List(170) { i ->
            val price = 1000L + i * 7L % 37L
            Candle(300_000L * i, price, price + 50, price - 50, price, 1)
        }
        fun check(feed: List<Candle>, time: Long, expectedBars: Int, length: Int = 3, replay: Boolean = false) {
            val meters = PineExecutionMetrics()
            val chart = List(100) { i -> minutes[i % 10].copy(timeMs = feed.last().timeMs - (99 - i) * 60_000L) }
            fun evaluate(store: PineTargetCache?): PineResult {
                val context = PineSecurityContext(mapOf(Timeframe.M5 to feed), asOf = time, replay = replay, targetCache = store)
                if (store != null) context.executionMetrics = meters
                return runPine(compiled, chart, instrument, Timeframe.M1, lastBarConfirmed = false,
                    inputOverrides = mapOf(compiled.inputs.single().key to length.toString()), security = context)
            }
            val actual = evaluate(cache)
            val reference = evaluate(null)
            for (i in reference.plots.indices) assertContentEquals(reference.plots[i].values, actual.plots[i].values)
            assertEquals(expectedBars.toLong(), meters.targetBars)
        }
        val start = base.last().timeMs
        fun feed(close: Long) = base.dropLast(1) + base.last().copy(close = close)
        check(base, start + 1, base.size)
        check(feed(1040), start + 2, 1)
        check(feed(990), start + 3, 1)
        check(feed(1020), start + 2, base.size) // late quote must not displace the latest state
        check(feed(990), start + 4, 0)
        check(feed(990), start + 300_000, 1)
        val next = feed(990) + base.last().copy(timeMs = start + 300_000)
        check(next, start + 300_001, 1)
        val repaired = next.toMutableList().also { it[139] = it[139].copy(close = 976) }
        check(repaired, start + 300_002, repaired.size)
        check(repaired, start + 300_003, repaired.size, length = 4)
        check(repaired.drop(1), start + 300_004, repaired.size - 1, length = 4)
        check(base, start, base.size - 1, replay = true)
    }

    @Test fun barStateAndRightEdgeRequestsRebuildAndTinyBudgetsDoNotReportLostTicks() {
        for (expression in listOf("ta.ema(close, 2) + (barstate.islast ? 1 : 0)",
            "ta.ema(close, 2) + last_bar_index", "ta.ema(close, 2)")) {
            val code = script("plot(request.security(\"\", \"5\", $expression))")
            val cache = if (expression == "ta.ema(close, 2)") PineTargetCache(1) else PineTargetCache()
            repeat(2) { i ->
                val feed = five.take(1) + five.last().copy(close = 800L + i)
                val meter = PineExecutionMetrics()
                val context = PineSecurityContext(mapOf(Timeframe.M5 to feed), asOf = 335_000L + i, targetCache = cache)
                context.executionMetrics = meter
                val result = runPine(code, minutes.take(6), instrument, Timeframe.M1, lastBarConfirmed = false, security = context)
                assertEquals(2L, meter.targetBars)
                assertEquals(0L, cache.checkpointBytes)
                assertTrue(result.logs.none { it.message.contains("varip") })
            }
        }
    }

    @Test fun intervalStringsFollowPineV6UnitsAndBounds() {
        assertEquals(Timeframe.H1, pineParseResolution("60")?.nominalFrame)
        assertEquals(Timeframe.D1, pineParseResolution("1D")?.nominalFrame)
        assertEquals(Timeframe.ofSeconds(45), pineParseResolution("45S")?.nominalFrame)
        assertEquals("1W", pineParseResolution("W")?.period)
        assertEquals("3M", pineParseResolution("3M")?.period)
        assertNull(pineParseResolution("1H")); assertNull(pineParseResolution("2S")); assertNull(pineParseResolution("1500"))
        assertNull(pineParseResolution("13M")); assertNull(pineParseResolution("53W")); assertNull(pineParseResolution("1m"))
    }

    @Test fun confirmedHistoryAndGapsAlignAtHigherBarClose() {
        val result = run("""
            plot(request.security(syminfo.tickerid, "5", close))
            plot(request.security(syminfo.tickerid, "5", close, gaps=barmerge.gaps_on))
        """)
        val a = result.plots[0].values
        assertTrue(a.take(4).all { it.isNaN() })
        assertEquals(listOf(5.0, 5.0, 5.0, 5.0, 5.0, 10.0), a.drop(4))
        val b = result.plots[1].values
        assertTrue(b.take(4).all { it.isNaN() }); assertEquals(5.0, b[4]); assertTrue(b[5].isNaN()); assertEquals(10.0, b[9])
    }

    @Test fun requestedCollectionFieldsShareAliasesWithinOneSnapshotOnly() {
        val code = script("""
            type Level
                float price
                varip int visits = 0
            type Book
                array<Level> levels
                map<string, Level> byName
                matrix<Level> cells
            measure() =>
                var Level level = Level.new()
                var Book book = Book.new(array.from(level), map.new<string, Level>(), matrix.new<Level>(1, 1, level))
                level.price := close
                level.visits += 1
                book.byName.put("value", level)
                book
            left = request.security("", "5", measure(), gaps=barmerge.gaps_on)
            right = request.security("", "5", measure(), gaps=barmerge.gaps_on)
            if not na(left)
                Level alias = left.levels.first()
                alias.price += 100
            plot(na(left) ? na : left.byName.get("value").price)
            plot(na(left) ? na : left.cells.get(0, 0).price)
            plot(na(right) ? na : right.cells.get(0, 0).price)
            plot(na(right) ? na : right.levels.first().visits)
        """)
        val cache = PineTargetCache()
        fun evaluate(feed: List<Candle>) = runPine(code, minutes, instrument, Timeframe.M1,
            security = PineSecurityContext(mapOf(Timeframe.M5 to feed), targetCache = cache)).plots
        val first = evaluate(five)
        assertEquals(listOf(105.0, 105.0, 5.0, 1.0), first.map { it.values[4] })
        assertEquals(listOf(110.0, 110.0, 10.0, 2.0), first.map { it.values.last() })
        // A cache hit still materializes a new graph in the next chart runtime.
        assertEquals(first.map { it.values.toList() }, evaluate(five).map { it.values.toList() })
        val repaired = evaluate(listOf(five.first().copy(high = 700, close = 700), five.last()))
        assertEquals(listOf(107.0, 107.0, 7.0, 1.0), repaired.map { it.values[4] })
        assertEquals(listOf(110.0, 110.0, 10.0, 2.0), repaired.map { it.values.last() })
    }

    @Test fun lowerRequestCanReturnRecordsWithCollectionsAtTheReplayCutoff() {
        val code = script("""
            type Book
                map<string, float> prices
                matrix<float> cells
            sample() =>
                values = map.new<string, float>()
                values.put("close", close)
                Book.new(values, matrix.new<float>(1, 1, close))
            books = request.security_lower_tf("", "1", sample())
            plot(books.size())
            plot(books.size() == 0 ? na : books.last().prices.get("close"))
            plot(books.size() == 0 ? na : books.last().cells.get(0, 0))
        """)
        fun replay(end: Long) = runPine(code, five.take(1), instrument, Timeframe.M5,
            security = PineSecurityContext(mapOf(Timeframe.M1 to minutes), replay = true, asOf = end))
            .plots.map { it.values.single() }
        assertEquals(listOf(2.0, 2.0, 2.0), replay(120_000L))
        assertEquals(listOf(3.0, 3.0, 3.0), replay(239_999L))
        assertEquals(listOf(4.0, 4.0, 4.0), replay(240_000L))
    }

    @Test fun liveRequestedContextsKeepTheirOwnTickStateAndRollbackOrdinaryFields() {
        val code = script("""
            type QuoteState
                float price
                int candles = 0
                varip int updates = 0
            measure() =>
                var QuoteState seen = QuoteState.new()
                if barstate.isnew
                    seen.updates := 0
                seen.price := close
                seen.candles += 1
                seen.updates += 1
                seen
            a = request.security("", "5", measure())
            b = request.security("AUX", "5", measure())
            plot(na(a) ? na : a.price)
            plot(na(a) ? na : a.candles)
            plot(na(a) ? na : a.updates)
            plot(na(b) ? na : b.updates)
        """)
        val other = instrument.copy(symbol = "AUX")
        val cache = PineTargetCache()
        val auxiliary = five.map { it.copy(open = it.open + 10_000, high = it.high + 10_000,
            low = it.low + 10_000, close = it.close + 10_000) }
        fun feed(price: Long) = five.take(1) + five.last().copy(close = price, high = maxOf(five.last().open, price))
        fun evaluate(updated: List<Candle>, time: Long, chart: List<Candle>): List<List<Double>> {
            val security = PineSecurityContext(mapOf(Timeframe.M5 to updated), asOf = time,
                instruments = listOf(other), crossFeeds = mapOf((other.symbol to Timeframe.M5) to auxiliary), targetCache = cache)
            return runPine(code, chart, instrument, Timeframe.M1, lastBarConfirmed = false,
                security = security).plots.map { it.values.toList() }
        }
        val openChart = minutes.take(6)
        assertEquals(listOf(6.0, 2.0, 1.0, 1.0), evaluate(feed(600), 320_000L, openChart).map { it.last() })
        assertEquals(listOf(7.0, 2.0, 2.0, 1.0), evaluate(feed(700), 340_000L, openChart).map { it.last() })
        assertEquals(listOf(6.5, 2.0, 1.0, 1.0), evaluate(feed(650), 325_000L, openChart).map { it.last() })
        val closed = feed(800)
        assertEquals(listOf(8.0, 2.0, 3.0, 2.0), evaluate(closed, 600_000L, minutes).map { it.last() })
        val next = Candle(600_000L, 900, 900, 900, 900, 1)
        val appended = evaluate(closed + next, 635_000L, minutes + next)
        assertEquals(listOf(8.0, 2.0, 3.0, 2.0), appended.map { it[9] })
        assertEquals(listOf(9.0, 3.0, 1.0, 2.0), appended.map { it.last() })
    }

    @Test fun duplicateFeedAdvancesTheCacheClockEvenWhenTheCheckpointExceedsItsBudget() {
        val code = script("""
            state() =>
                varip int updates = 0
                updates += 1
                close
            plot(request.security("", "5", state()))
        """)
        val cache = PineTargetCache(checkpointBudgetBytes = 1)
        fun update(price: Long, clock: Long): PineResult {
            val feed = five.dropLast(1) + five.last().copy(close = price)
            return runPine(code, minutes.take(6), instrument, Timeframe.M1, lastBarConfirmed = false,
                security = PineSecurityContext(mapOf(Timeframe.M5 to feed), asOf = clock, targetCache = cache))
        }
        val first = update(800, 320_000)
        assertEquals(8.0, first.plots.single().values.last())
        assertTrue(first.logs.any { it.message.contains("缓存预算") })
        assertEquals(0L, cache.checkpointBytes)
        assertEquals(8.0, update(800, 345_000).plots.single().values.last())
        assertEquals(1L, cache.hits)
        assertEquals(7.0, update(700, 330_000).plots.single().values.last())
        assertEquals(8.0, update(800, 350_000).plots.single().values.last())
        assertEquals(2L, cache.hits)
    }

    @Test fun checkpointBudgetEvictsIndependentSitesAndCanBeReleased() {
        val code = script("plot(close)")
        val cache = PineTargetCache(checkpointBudgetBytes = 900)
        val resolution = PineResolution.fromChart(Timeframe.M5)
        val signature = PineTargetSignature(code, instrument, false, false, false, 0, 0, emptyMap(), false,
            instrument.symbol, "1")
        val bars = five.take(1)
        val windows = listOf(PineSecurityWindow(0, 300_000))
        var dropped = 0
        fun evaluate(call: Int) = cache.series(PineTargetSite("root", call, resolution, false, instrument.symbol),
            signature, bars, 220_000, checkpointLost = { dropped++ }) { previous ->
            assertNull(previous)
            val runtime = PineRuntime(code, bars, instrument, Timeframe.M5, 0, 0, false, emptyMap(), {}, requestDepth = 1)
            PineTargetEvaluation(windows to listOf(call), PineTargetCheckpoint(runtime, 0, PineIntrabarState.Empty, 512))
        }
        assertEquals(listOf(11), evaluate(11).second)
        assertEquals(listOf(12), evaluate(12).second)
        assertEquals(listOf(12), evaluate(12).second)
        assertEquals(1L, cache.hits)
        assertEquals(1L, cache.evictions)
        assertEquals(1, dropped)
        assertEquals(512L, cache.checkpointBytes)
        cache.clear()
        assertEquals(0L, cache.checkpointBytes)
        assertEquals(listOf(12), evaluate(12).second)
        assertEquals(1L, cache.hits)
    }

    @Test fun lookaheadAndHistoryReferenceAreEvaluatedOnRequestedBars() {
        val result = run("""
            plot(request.security(syminfo.tickerid, "5", close, lookahead=barmerge.lookahead_on))
            plot(request.security(syminfo.tickerid, "5", close[1], lookahead=barmerge.lookahead_on))
            plot(request.security(syminfo.tickerid, "5", ta.ema(close, 2)))
        """)
        assertEquals(List(5) { 5.0 } + List(5) { 10.0 }, result.plots[0].values.toList())
        assertTrue(result.plots[1].values.take(5).all { it.isNaN() })
        assertEquals(List(5) { 5.0 }, result.plots[1].values.drop(5))
        assertEquals(7.5, result.plots[2].values.last(), 1e-9)
    }

    @Test fun samePeriodAndTuplesNeedNoAdditionalFeed() {
        val result = run("""
            [h, l] = request.security(syminfo.tickerid, timeframe.period, [high, low])
            plot(h)
            plot(l)
        """, feeds = emptyMap())
        assertEquals(10.0, result.plots[0].values.last())
        assertEquals(10.0, result.plots[1].values.last())
    }

    @Test fun staticRequestsAcceptInputsAndGlobalWrappersButRejectSeriesArgumentsAndLocalCalls() {
        val code = compilePine("""
            //@version=6
            indicator("Static", dynamic_requests=false)
            tf = input.timeframe("5")
            transform(int x) => x + 1
            transform(float x) => x * 2.0
            prices(simple string period) => request.security("", period, transform(close))
            plot(prices(tf))
        """.trimIndent())
        val result = runPine(code, minutes, instrument, Timeframe.M1, security = PineSecurityContext(mapOf(Timeframe.M5 to five)))
        assertEquals(20.0, result.plots.single().values.last())
        fun staticSource(body: String) = "//@version=6\nindicator(\"Static\", dynamic_requests=false)\n${body.trimIndent()}"
        assertFailsWith<PineException> {
            compilePine(staticSource("plot(request.security(\"\", bar_index > 2 ? \"5\" : \"1\", close))"))
        }
        assertFailsWith<PineException> {
            compilePine(staticSource("""
                prices() => request.security("", "5", close)
                if bar_index > 2
                    last = prices()
                plot(close)
            """))
        }
    }

    @Test fun staticNestedDependencyKeepsTheOriginalChartSymbolAndPeriod() {
        val code = compilePine("""
            //@version=6
            indicator("Static nested", dynamic_requests=false)
            child() => request.security("", "", syminfo.tickerid + "_" + timeframe.period)
            origin = child()
            outer = request.security("CME:NQ1!", "5", origin)
            plot(outer == "TEST_1" ? 1 : 0)
        """.trimIndent())
        val nq = Instrument("NQ", "NQ", "期货", 2, tickValueMicrosPerLot = 1, isContinuous = true)
        val context = PineSecurityContext(emptyMap(), instruments = listOf(nq), crossFeeds = mapOf((nq.symbol to Timeframe.M5) to five))
        val result = runPine(code, minutes, instrument, Timeframe.M1, security = context)
        assertEquals(1.0, result.plots.single().values.last())
        assertEquals(setOf(nq.symbol to Timeframe.M5), context.crossRequested)
        assertTrue(context.requested.isEmpty())
    }

    @Test fun appendingAnUnseenHigherBarPreservesTheLiveChartCheckpoint() {
        val code = script("""
            varip int ticks = 0
            ticks += 1
            plot(ticks)
            plot(request.security("", "5", close))
        """)
        val chart = minutes.take(6)
        val session = PineRealtimeSession(code, instrument, Timeframe.M1, 0, 0, emptyMap())
        fun feed(input: List<Candle>) = PineSecurityContext(mapOf(Timeframe.M5 to input), asOf = 310_000L)
        val first = assertNotNull(session.update(chart, true, false, feed(five.take(1))))
        assertEquals(6.0, first.plots[0].values.last())
        assertEquals(5.0, first.plots[1].values.last())
        val tick = assertNotNull(session.update(chart, true, false, feed(five)))
        assertEquals(7.0, tick.plots[0].values.last())
        assertEquals(10.0, tick.plots[1].values.last())
        assertEquals(first.plots[1].values.dropLast(1), tick.plots[1].values.dropLast(1))
    }

    @Test fun sameFrameIntrabarsUseTheAppendedChartSourceAfterImplicitClose() {
        val code = script("""
            a = request.security_lower_tf(syminfo.tickerid, timeframe.period, close)
            plot(array.size(a) > 0 ? array.get(a, 0) : na)
        """)
        val session = PineRealtimeSession(code, instrument, Timeframe.M1, 0, 0, emptyMap())
        val initial = assertNotNull(session.update(minutes.take(2), true, false, PineSecurityContext(emptyMap())))
        assertEquals(2.0, initial.plots.single().values.last())
        val next = assertNotNull(session.update(minutes.take(3), true, false, PineSecurityContext(emptyMap())))
        assertEquals(listOf(1.0, 2.0, 3.0), next.plots.single().values.toList())
    }

    @Test fun higherPeriodCanEvaluateUserFunctionsInputsAndTuples() {
        val result = run("""
            int length = input.int(2, "Length")
            string tf = input.timeframe("5", "Period")
            f(x) => ta.sma(x, length)
            [h, l] = request.security(syminfo.tickerid, tf, [high, low])
            plot(request.security(syminfo.tickerid, tf, f(close)))
            plot(h)
            plot(l)
        """)
        assertEquals(7.5, result.plots[0].values.last())
        assertEquals(10.0, result.plots[1].values.last())
        assertEquals(6.0, result.plots[2].values.last())
    }

    @Test fun requestedMethodsUseTargetLocalStateAndTheCallersTypeBindings() {
        val result = run("""
            adjustment = input.float(1.0, "Adjustment")
            method smooth(float source) =>
                array<float> values = array.from(source, source[1])
                values.avg() + adjustment
            f() => request.security("", "5", close.smooth())
            plot(f())
        """)
        assertEquals(8.5, result.plots.single().values.last())
    }

    @Test fun nestedRequestsInheritSymbolAndPeriodFromTheirParent() {
        val code = compilePine("""
            //@version=6
            indicator("nested", dynamic_requests=true)
            child = request.security("", "", syminfo.tickerid + "_" + timeframe.period)
            result = request.security("CME:NQ1!", "5", child)
            plot(str.contains(result, "NQ") and str.endswith(result, "_5") ? 1 : 0)
        """.trimIndent())
        val nq = Instrument("NQ", "NQ", "期货", 2, tickValueMicrosPerLot = 1, isContinuous = true)
        val key = nq.symbol to Timeframe.M5
        val context = PineSecurityContext(emptyMap(), instruments = listOf(nq), crossFeeds = mapOf(key to five))
        val result = runPine(code, minutes, instrument, Timeframe.M1, security = context)
        assertEquals(1.0, result.plots.single().values.last())
        assertEquals(setOf(key), context.crossRequested)
        assertTrue(context.requested.isEmpty())
    }

    @Test fun nestedIntrabarsCanReadTheOriginalChartWithoutAnotherFeed() {
        val result = run("""
            f() => request.security_lower_tf("", "1", close).sum()
            plot(request.security("", "5", f()))
        """)
        assertEquals(15.0, result.plots.single().values[4])
        assertEquals(40.0, result.plots.single().values.last())
    }

    @Test fun nestedFeedCorrectionsInvalidateTheOuterTargetAndReplayExcludesFutureCandles() {
        val twoMinute = Timeframe.ofSeconds(120)
        val two = List(5) { index ->
            val price = (index + 1) * 200L
            Candle(index * 120_000L, price, price, price, price, 2)
        }
        val code = script("""plot(request.security("", "5", request.security("", "2", close)))""")
        val cache = PineTargetCache()
        val session = PineRealtimeSession(code, instrument, Timeframe.M1, 0, 0, emptyMap())
        fun context(feed: List<Candle>) = PineSecurityContext(mapOf(Timeframe.M5 to five, twoMinute to feed),
            targetCache = cache)
        val before = context(two)
        assertEquals(10.0, assertNotNull(session.update(minutes, false, true, before)).plots.single().values.last())
        assertEquals(setOf(Timeframe.M5, twoMinute), before.requested)
        val corrected = context(two.dropLast(1) + two.last().copy(close = 1_200, high = 1_200))
        assertEquals(12.0, assertNotNull(session.update(minutes, false, true, corrected)).plots.single().values.last())
        assertEquals(setOf(Timeframe.M5, twoMinute), corrected.requested)

        val replay = PineSecurityContext(mapOf(Timeframe.M5 to five, twoMinute to two), replay = true, asOf = 420_000L,
            replayPartialFrames = setOf(Timeframe.M5), targetCache = cache)
        val replayed = runPine(code, minutes.take(7), instrument, Timeframe.M1, security = replay)
        assertEquals(6.0, replayed.plots.single().values.last())
    }

    @Test fun missingFeedIsRequestedAndUnsupportedTargetsAreRejected() {
        val context = PineSecurityContext(emptyMap())
        assertFailsWith<PineSecurityPending> { run("plot(request.security(syminfo.tickerid, \"5\", close))", context = context) }
        assertEquals(setOf(Timeframe.M5), context.requested)
        assertFailsWith<PineException> { run("plot(request.security(\"OTHER\", \"5\", close))") }
        val lower = PineSecurityContext(emptyMap())
        assertFailsWith<PineSecurityPending> { run("plot(request.security(syminfo.tickerid, \"30S\", close))", context = lower) }
        assertEquals(setOf(Timeframe.ofSeconds(30)), lower.requested)
        val unavailableCurrency = assertFailsWith<PineException> {
            run("plot(request.security(syminfo.tickerid, \"5\", close, currency=\"JPY\"))", context = context)
        }
        assertTrue(unavailableCurrency.detail.contains("没有汇率数据"))
        assertEquals(setOf(Timeframe.M5), context.requested)
    }

    @Test fun developingFeedUpdatesWithoutUsingAClosedBarFromTheFuture() {
        val code = script("plot(request.security(syminfo.tickerid, \"5\", close))")
        val session = PineRealtimeSession(code, instrument, Timeframe.M1, 0, 0, emptyMap())
        val chart = minutes.take(6)
        val developing = five.take(1) + five[1].copy(close = 600, high = 600)
        val first = assertNotNull(session.update(chart, true, false, PineSecurityContext(mapOf(Timeframe.M5 to developing), asOf = 330_000)))
        assertEquals(6.0, first.plots.single().values.last())
        val revised = developing.dropLast(1) + developing.last().copy(close = 650, high = 650)
        val second = assertNotNull(session.update(chart, true, false, PineSecurityContext(mapOf(Timeframe.M5 to revised), asOf = 340_000)))
        assertEquals(6.5, second.plots.single().values.last())
        val replay = PineSecurityContext(mapOf(Timeframe.M5 to five), replay = true, asOf = 360_000)
        val safe = runPine(code, chart, instrument, Timeframe.M1, security = replay)
        assertEquals(5.0, safe.plots.single().values.last())
        val partial = PineSecurityContext(mapOf(Timeframe.M5 to developing), replay = true, asOf = 360_000,
            replayPartialFrames = setOf(Timeframe.M5))
        assertEquals(6.0, runPine(code, chart, instrument, Timeframe.M1, security = partial).plots.single().values.last())
    }

    @Test fun developingHigherBarReusesConfirmedChartStateAndHandlesClosedCorrection() {
        val code = script("""
            htf = request.security(syminfo.tickerid, "5", close)
            plot(ta.ema(htf, 2))
        """)
        val chart = minutes.take(7)
        val developing = five.take(1) + five[1].copy(close = 650)
        val revised = five.take(1) + five[1].copy(close = 750)
        fun context(feed: List<Candle>, clock: Long) = PineSecurityContext(mapOf(Timeframe.M5 to feed), asOf = clock)
        var checks = 0
        val live = PineRealtimeSession(code, instrument, Timeframe.M1, 0, 0, emptyMap(), { checks++ })
        live.update(chart, true, false, context(developing, 370_000L))
        val initialChecks = checks
        checks = 0
        val updated = assertNotNull(live.update(chart, true, false, context(revised, 380_000L)))
        assertTrue(checks < initialChecks)
        val cold = runPine(code, chart, instrument, Timeframe.M1, lastBarConfirmed = false,
            security = context(revised, 380_000L))
        assertContentEquals(cold.plots.single().values, updated.plots.single().values)

        val corrected = listOf(five.first().copy(close = 450), revised.last())
        val correctedLive = assertNotNull(live.update(chart, true, false, context(corrected, 390_000L)))
        val correctedCold = runPine(code, chart, instrument, Timeframe.M1, lastBarConfirmed = false,
            security = context(corrected, 390_000L))
        assertContentEquals(correctedCold.plots.single().values, correctedLive.plots.single().values)
    }

    @Test fun lookaheadStillRebuildsHistoryThatReadTheRevisedHigherBar() {
        val code = script("""plot(request.security("", "5", close, lookahead=barmerge.lookahead_on))""")
        val chart = minutes.take(7)
        val live = PineRealtimeSession(code, instrument, Timeframe.M1, 0, 0, emptyMap())
        fun context(price: Long, clock: Long) = PineSecurityContext(
            mapOf(Timeframe.M5 to listOf(five.first(), five.last().copy(close = price))), asOf = clock)
        val before = assertNotNull(live.update(chart, true, false, context(650, 370_000L)))
        val after = assertNotNull(live.update(chart, true, false, context(750, 380_000L)))
        assertEquals(6.5, before.plots.single().values[5])
        assertEquals(7.5, after.plots.single().values[5])
    }

    @Test fun crossSymbolHigherBarUpdatesOnlyTheOpenChartBarAndStillRepairsHistory() {
        val code = script("""
            higher = request.security("AUX", "5", close)
            plot(ta.ema(higher, 2))
        """)
        val chart = minutes.take(7)
        val peer = instrument.copy(symbol = "AUX")
        val cache = PineTargetCache()
        val live = PineRealtimeSession(code, instrument, Timeframe.M1, 0, 0, emptyMap())
        fun context(feed: List<Candle>, time: Long) = PineSecurityContext(emptyMap(), asOf = time,
            instruments = listOf(peer), crossFeeds = mapOf((peer.symbol to Timeframe.M5) to feed), targetCache = cache)
        fun evaluate(feed: List<Candle>, time: Long) = assertNotNull(live.update(chart, true, false, context(feed, time)))
        val first = evaluate(five, 370_000L)
        val revised = listOf(five.first(), five.last().copy(close = 740))
        val meter = PineExecutionMetrics()
        val increment = assertNotNull(live.update(chart, true, false, context(revised, 380_000L).apply {
            executionMetrics = meter
        }))
        assertContentEquals(first.plots.single().values.dropLast(1).toDoubleArray(),
            increment.plots.single().values.dropLast(1).toDoubleArray())
        val cold = runPine(code, chart, instrument, Timeframe.M1, lastBarConfirmed = false, security = context(revised, 380_000L))
        assertContentEquals(cold.plots.single().values, increment.plots.single().values)
        assertEquals(1L, meter.chartBars)

        val repaired = listOf(five.first().copy(close = 460), revised.last())
        val corrected = context(repaired, 390_000L).apply { executionMetrics = meter }
        val repairedResult = assertNotNull(live.update(chart, true, false, corrected))
        assertEquals(1L + chart.size, meter.chartBars)
        assertTrue(repairedResult.plots.single().values[4].isNaN()) // EMA(2) still needs a second value.
        assertEquals(4.6, repairedResult.plots.single().values[5], 1e-12)

        val lookahead = script("plot(request.security(\"AUX\", \"5\", close, lookahead=barmerge.lookahead_on))")
        val repaints = PineRealtimeSession(lookahead, instrument, Timeframe.M1, 0, 0, emptyMap())
        assertEquals(10.0, assertNotNull(repaints.update(chart, true, false, context(five, 370_000L))).plots.single().values[5])
        assertEquals(7.4, assertNotNull(repaints.update(chart, true, false, context(revised, 380_000L))).plots.single().values[5], 1e-12)
    }

    @Test fun revisedHigherBarPreservesVaripOnTheOpenChartBar() {
        val code = script("""
            varip int count = 0
            count += 1
            plot(count)
            plot(barstate.isnew ? 1 : 0)
            plot(request.security(syminfo.tickerid, "5", close))
        """)
        val session = PineRealtimeSession(code, instrument, Timeframe.M1, 0, 0, emptyMap())
        val chart = minutes.take(6)
        val developing = five.take(1) + five[1].copy(close = 600, high = 600)
        val a = assertNotNull(session.update(chart, true, false, PineSecurityContext(mapOf(Timeframe.M5 to developing), asOf = 330_000)))
        assertEquals(6.0, a.plots[0].values.last()); assertEquals(1.0, a.plots[1].values.last())
        val revised = developing.dropLast(1) + developing.last().copy(close = 650, high = 650)
        val b = assertNotNull(session.update(chart, true, false, PineSecurityContext(mapOf(Timeframe.M5 to revised), asOf = 340_000)))
        assertEquals(7.0, b.plots[0].values.last()); assertEquals(0.0, b.plots[1].values.last())
    }

    @Test fun realtimeGapsOnWaitsForConfirmationRegardlessOfLookahead() {
        val code = script("""
            plot(request.security(syminfo.tickerid, "5", close, gaps=barmerge.gaps_on, lookahead=barmerge.lookahead_on))
            plot(request.security(syminfo.tickerid, "5", close, gaps=barmerge.gaps_on, lookahead=barmerge.lookahead_off))
        """)
        val chart = minutes.take(6)
        val developing = five.take(1) + five[1].copy(close = 600, high = 600)
        val session = PineRealtimeSession(code, instrument, Timeframe.M1, 0, 0, emptyMap())
        val result = assertNotNull(session.update(chart, true, false, PineSecurityContext(mapOf(Timeframe.M5 to developing), asOf = 330_000)))
        assertTrue(result.plots[0].values.last().isNaN())
        assertTrue(result.plots[1].values.last().isNaN())
    }


    @Test fun cachedTargetReusesIdenticalValuesButReevaluatesChangedCandlesAndParameters() {
        val code = script("""
            n = input.int(2, "Length")
            plot(request.security(syminfo.tickerid, "5", ta.sma(close, n)))
        """)
        val cache = PineTargetCache()
        val key = code.inputs.single().key
        fun evaluate(feed: List<Candle>, overrides: Map<String, String> = emptyMap()): Pair<PineResult, Int> {
            var checks = 0
            val result = runPine(code, minutes, instrument, Timeframe.M1, inputOverrides = overrides,
                security = PineSecurityContext(mapOf(Timeframe.M5 to feed), targetCache = cache), checkCancelled = { checks++ })
            return result to checks
        }
        val (first, work) = evaluate(five)
        val (same, reusedWork) = evaluate(five.toList())
        assertContentEquals(first.plots.single().values, same.plots.single().values)
        assertTrue(work >= reusedWork + five.size)
        assertEquals(7.5, same.plots.single().values.last())

        val updated = five.take(1) + five.last().copy(close = 1_200, high = 1_200)
        assertEquals(8.5, evaluate(updated).first.plots.single().values.last())
        assertEquals(12.0, evaluate(updated, mapOf(key to "1")).first.plots.single().values.last())
    }

    @Test fun cacheRespectsReplayCutoffAndHigherBarConfirmation() {
        val code = script("""plot(request.security(syminfo.tickerid, "5", barstate.isconfirmed ? close : -close))""")
        val cache = PineTargetCache()
        fun evaluate(clock: Long, replay: Boolean, allowPartial: Boolean): Double {
            val context = PineSecurityContext(mapOf(Timeframe.M5 to five), replay = replay, asOf = clock,
                replayPartialFrames = if (allowPartial) setOf(Timeframe.M5) else emptySet(), targetCache = cache)
            val bars = if (clock < 600_000) minutes.take(6) else minutes
            return runPine(code, bars, instrument, Timeframe.M1, lastBarConfirmed = clock >= 600_000,
                security = context).plots.single().values.last()
        }
        assertEquals(5.0, evaluate(360_000, replay = true, allowPartial = false))
        assertEquals(-10.0, evaluate(360_000, replay = true, allowPartial = true))
        assertEquals(10.0, evaluate(600_000, replay = true, allowPartial = true))
        assertEquals(5.0, evaluate(360_000, replay = true, allowPartial = false))
        assertEquals(-10.0, evaluate(360_000, replay = false, allowPartial = false))
    }

    @Test fun wallClockExpressionsBypassTheTargetCache() {
        val code = script("""plot(request.security(syminfo.tickerid, "5", timenow))""")
        val cache = PineTargetCache()
        fun evaluate(): Int {
            var checks = 0
            runPine(code, minutes, instrument, Timeframe.M1,
                security = PineSecurityContext(mapOf(Timeframe.M5 to five), targetCache = cache),
                checkCancelled = { checks++ })
            return checks
        }
        assertEquals(evaluate(), evaluate())
    }
    @Test fun requestedExpressionsRemainAlignedAcrossFiveThousandBars() {
        val manyMinutes = List(5000) { i ->
            val price = (i + 1) * 100L
            Candle(i * 60_000L, price, price, price, price, 1)
        }
        val manyFive = manyMinutes.chunked(5).map { group ->
            Candle(group.first().timeMs, group.first().open, group.maxOf { it.high }, group.minOf { it.low }, group.last().close, 5)
        }
        val result = run("plot(request.security(syminfo.tickerid, \"5\", ta.sma(close, 2)))", manyMinutes,
            mapOf(Timeframe.M5 to manyFive))
        assertEquals(5000, result.plots.single().values.size)
        assertEquals(4997.5, result.plots.single().values.last())
    }

    @Test fun requestedBarLimitAppliesBeforeIndicatorsWarmUpAndKeepsSeparateContexts() {
        val result = run("""
            n = input.int(1, "Requested bars")
            plot(request.security("", "5", ta.sma(close, 2), calc_bars_count=n))
            plot(request.security("", "5", ta.sma(close, 2), calc_bars_count=2))
            plot(request.security("", timeframe.period, bar_index, calc_bars_count=2))
        """)
        assertTrue(result.plots[0].values.all { it.isNaN() })
        assertEquals(7.5, result.plots[1].values.last())
        assertTrue(result.plots[2].values.take(8).all { it.isNaN() })
        assertEquals(listOf(0.0, 1.0), result.plots[2].values.takeLast(2))
        val lower = runPine(script("""plot(array.size(request.security_lower_tf("", "1", close, calc_bars_count=3)))"""),
            five, instrument, Timeframe.M5, security = PineSecurityContext(mapOf(Timeframe.M1 to minutes)))
        assertEquals(listOf(0.0, 3.0), lower.plots.single().values.toList())
    }

    @Test fun aLimitedSameFrameRequestSlidesItsCalculationWindowOnLiveAppend() {
        val code = script("""plot(request.security("", timeframe.period, bar_index, calc_bars_count=2))""")
        val session = PineRealtimeSession(code, instrument, Timeframe.M1, 0, 0, emptyMap())
        session.update(minutes.take(4), true, false)
        val updated = assertNotNull(session.update(minutes.take(5), true, false))
        assertContentEquals(doubleArrayOf(Double.NaN, Double.NaN, Double.NaN, 0.0, 1.0), updated.plots.single().values)
    }

    @Test fun invalidSymbolsReturnTypedMissingResultsOnlyWhenRequested() {
        val context = PineSecurityContext(emptyMap())
        val result = run("""
            [price, exists] = request.security("UNKNOWN", "5", [close, close > open], ignore_invalid_symbol=true)
            array<float> prices = request.security_lower_tf("UNKNOWN", "1", close, ignore_invalid_symbol=true)
            plot(na(price) and not exists and na(prices) ? 1 : 0)
        """, context = context)
        assertEquals(List(minutes.size) { 1.0 }, result.plots.single().values.toList())
        assertTrue(context.requested.isEmpty() && context.crossRequested.isEmpty())
        assertFailsWith<PineException> { run("""plot(request.security("UNKNOWN", "5", close, ignore_invalid_symbol=false))""") }
        assertFailsWith<PineException> { run("""plot(request.security("", "5", close, calc_bars_count=-1))""") }
    }
}
