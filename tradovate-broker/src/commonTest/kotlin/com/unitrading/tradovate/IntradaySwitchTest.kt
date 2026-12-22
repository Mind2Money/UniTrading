package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Instant

private const val UNIT = 60_000L
private const val MIDNIGHT = 1797897600000L
private const val PRODUCT = "MESZ6"
private const val DEPTH = 180
private val periods = listOf(1, 5, 15, 60).map { Timeframe.ofMinutes(it) }

@OptIn(ExperimentalCoroutinesApi::class)
class IntradaySwitchTest {
    private class Store : CandleCacheStore {
        val data = mutableMapOf<String, String>()
        val previewReads = mutableListOf<String>()
        override suspend fun read(key: String): String? {
            if ("tradovate-preview-v1" in key) previewReads += key
            return data[key]
        }
        override suspend fun write(key: String, value: String) { data[key] = value }
    }

    // Independent exchange fixture: build native OHLCV directly from prints, never from the adapter's candles.
    private data class Trade(val at: Long, val price: Long, val size: Long)
    private class Exchange(val scope: CoroutineScope, val delegate: MockTradovateWire = MockTradovateWire()) : TradovateWire by delegate {
        var clock = MIDNIGHT + 114_000
        var omitMinute: Long? = null
        var gets = 0
        var cancels = 0
        var other = 0
        var next = 100
        lateinit var md: MockTradovateWire.MockSocket
        val live = mutableMapOf<Int, Int>()
        val prints = mutableMapOf<Long,MutableList<Trade>>()
        val corrections = mutableMapOf<Long, Long>()
        fun native(at: Long, n: Int): Candle {
            val ticks = (0 until n).flatMap { j ->
                val t = at + j * UNIT
                val i = t / UNIT
                listOf(Trade(t, 5500 + i % 11, 2), Trade(t+9000, 5495 - i % 5, 3),
                    Trade(t+26000, 5520 + i % 7, 4), Trade(t+48000, corrections[t] ?: (5499 + i % 13), 1)) + prints[t].orEmpty()
            }.filter { it.at <= clock }
            return Candle(at, ticks.first().price, ticks.maxOf { it.price }, ticks.minOf { it.price },
                ticks.last().price, ticks.sumOf { it.size })
        }
        fun bar(n: Int) = native(clock / (UNIT*n) * (UNIT*n), n)
        fun asJson(b: Candle) = """{"timestamp":"${Instant.fromEpochMilliseconds(b.timeMs)}","open":${b.open},"high":${b.high},"low":${b.low},"close":${b.close},"upVolume":${b.volume},"downVolume":0}"""
        fun expected(b: Candle) = b.copy(open=b.open*1000000, high=b.high*1000000, low=b.low*1000000, close=b.close*1000000)
        suspend fun update(at: Long = clock) {
            for ((id, n) in live.toMap()) {
                val b = native(at / (UNIT*n) * (UNIT*n), n)
                md.queue.send("""a[{"e":"chart","d":{"charts":[{"id":$id,"s":"s","bars":[${asJson(b)}]}]}}]""")
            }
        }
        override suspend fun socket(url: String): TradovateWireSocket {
            if ("md" !in url) return delegate.MockSocket(false)
            live.clear()
            val socket = delegate.MockSocket(true).also { md = it }
            return object : TradovateWireSocket by socket {
                override suspend fun send(text: String) {
                    val route = text.substringBefore('\n')
                    if (route != "md/getChart" && route != "md/cancelChart") {
                        if (text != "[]") other++
                        return socket.send(text)
                    }
                    val request = text.split('\n')[1]
                    val body = Json.parseToJsonElement(text.substringAfter("\n\n")).jsonObject
                    if (route == "md/cancelChart") {
                        cancels++
                        live.remove(body.getValue("subscriptionId").jsonPrimitive.int)
                        socket.queue.send("""a[{"i":$request,"s":200,"d":{}}]""")
                        return
                    }
                    gets++
                    val range = body.getValue("timeRange").jsonObject
                    val n = body.getValue("chartDescription").jsonObject.long("elementSize")!!.toInt()
                    val step = n * UNIT
                    val h = next++
                    val r = next++
                    if ("asMuchAsElements" in range) live[r] = n
                    val end = range.str("closestTimestamp")?.let { Instant.parse(it).toEpochMilliseconds() } ?: clock
                    val begin = range.str("asFarAsTimestamp")?.let { Instant.parse(it).toEpochMilliseconds() } ?: 0
                    val count = minOf(256, range.long("asMuchAsElements")?.toInt() ?: 256)
                    val bars = List(count) { end / step * step - it * step }
                        .filter { it >= begin && !(n == 1 && it == omitMinute) }.reversed()
                        .joinToString(",") { asJson(native(it, n)) }
                    delay(40)
                    socket.queue.send("""a[{"i":$request,"s":200,"d":{"historicalId":$h,"realtimeId":$r}}]""")
                    socket.queue.send("""a[{"e":"chart","d":{"charts":[{"id":$h,"s":"db","bars":[$bars]},{"id":$h,"eoh":true}]}}]""")
                }
            }
        }
    }

    private suspend fun TestScope.broker(w: Exchange, store: Store = Store()): TradovateBroker {
        val session = TradovateSession(TradovateEnvironment.DEMO, "mock-intraday-testing-only-123456789", null, 42, "test", 4102444800000)
        val owner = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job]))
        return TradovateBroker(session,w,owner,now={w.clock},candleCacheStore=store,chartCacheBars=DEPTH).also { it.connect() }
    }
    private fun TradovateBroker.select(frames: List<Timeframe>) {
        watchIntraday(frames.map { PRODUCT to it }, emptySet(), emptySet(), emptySet())
    }
    private fun Exchange.checkBar(b: TradovateBroker, frame: Timeframe) {
        val expected = expected(bar(frame.seconds/60))
        assertEquals(expected,b.history(PRODUCT,frame).lastOrNull(), "frame=$frame at $clock")
    }

    @Test fun switchBenchmark() = switching(false)
    @Test fun watchlistBenchmark() = switching(true)
    @Test fun realTimeRapidSwitch() = switching(true,200L)
    @Test fun realTimeSwitch() = switching(true,500L)
    private fun switching(quoted: Boolean, spacing: Long = UNIT) = runTest {
        val w = Exchange(backgroundScope)
        val b = broker(w)
        if (quoted) {
            b.watchQuotes(setOf(PRODUCT))
            advanceTimeBy(2000); runCurrent()
        }
        b.select(periods)
        advanceTimeBy(1200); runCurrent()
        for (f in periods) w.checkBar(b,f)
        println("quoted=$quoted cold gets=${w.gets} cancel=${w.cancels} live=${w.live.values}")
        val pause = minOf(500L,spacing)
        val before = w.gets to w.cancels
        val other = w.other
        val rest = w.delegate.requests.size
        val elapsed = mutableListOf<Long>()
        var comparisons = 0
        repeat(100) { i ->
            val frame = periods[(i+1)%periods.size]
            w.clock += spacing
            if (spacing != UNIT) w.prints.getOrPut(w.clock/UNIT*UNIT) { mutableListOf() }.add(Trade(w.clock,5510L+i,3))
            w.update()
            runCurrent()
            val started = currentTime
            b.select(listOf(frame))
            runCurrent()
            val reference = w.expected(w.bar(frame.seconds/60))
            while (b.history(PRODUCT,frame).lastOrNull()!=reference && currentTime-started < 500) {
                advanceTimeBy(1); runCurrent()
            }
            w.checkBar(b,frame)
            elapsed += currentTime-started
            advanceTimeBy(pause-(currentTime-started)); runCurrent()
            val shown = b.history(PRODUCT,frame)
            assertTrue(shown.zipWithNext().all { it.first.timeMs < it.second.timeMs })
            for (bar in shown.takeLast(3)) {
                assertEquals(w.expected(w.native(bar.timeMs,frame.seconds/60)),bar)
                comparisons++
            }
        }
        println("step=$spacing warm gets=${w.gets-before.first} cancel=${w.cancels-before.second} rest=${w.delegate.requests.size-rest} otherMD=${w.other-other} p50=${elapsed.sorted()[49]} p95=${elapsed.sorted()[94]} max=${elapsed.max()} mean=${elapsed.average()} checked=$comparisons")
        b.select(emptyList()); advanceTimeBy(1500); runCurrent()
        assertTrue(w.live.isEmpty())
        b.disconnect()
    }

    @Test fun rapidChangesBeforeAcknowledgement() = runTest {
        val w = Exchange(backgroundScope)
        val b = broker(w)
        repeat(100) {
            b.select(listOf(periods[it % periods.size]))
            advanceTimeBy(10);runCurrent()
        }
        advanceTimeBy(3000);runCurrent()
        w.clock += UNIT
        w.update();runCurrent()
        w.checkBar(b,Timeframe.H1)
        println("cold burst gets=${w.gets} cancel=${w.cancels} attached=${w.live.values}")
        b.select(emptyList())
        advanceTimeBy(1200);runCurrent()
        assertTrue(w.live.isEmpty())
        assertEquals(w.gets*2,w.cancels)
        b.disconnect()
    }

    @Test fun longHotRun() = runTest {
        val w = Exchange(backgroundScope)
        val b = broker(w)
        b.select(periods)
        advanceTimeBy(1500);runCurrent()
        val gets = w.gets
        val cancels = w.cancels
        var waits = 0
        repeat(1000) { i ->
            val frame = periods[i%4]
            w.clock += 500
            w.prints.getOrPut(w.clock/UNIT*UNIT) { mutableListOf() }.add(Trade(w.clock,5510L+i,3))
            w.update();runCurrent()
            b.select(listOf(frame));runCurrent()
            if (b.history(PRODUCT,frame).lastOrNull() != w.expected(w.bar(frame.seconds/60))) waits++
            advanceTimeBy(500);runCurrent()
            w.checkBar(b,frame)
        }
        println("1000 warm gets=${w.gets-gets} cancel=${w.cancels-cancels} waits=$waits")
        assertEquals(0,waits)
        assertEquals(gets,w.gets)
        assertEquals(cancels,w.cancels)
        b.select(emptyList())
        advanceTimeBy(1200);runCurrent()
        assertTrue(w.live.isEmpty())
        assertEquals(w.gets*2,w.cancels)
        b.disconnect()
    }

    @Test fun midMinuteAndRevisions() = runTest {
        val w = Exchange(backgroundScope)
        val b = broker(w)
        b.select(periods)
        advanceTimeBy(1200); runCurrent()
        assertEquals(listOf(1),w.live.values.toList())
        var checked = 0
        repeat(125) {
            w.clock = w.clock / UNIT * UNIT + UNIT
            for (advance in listOf(0,9000,17000,22000,0)) {
                w.clock += advance
                w.update()
                runCurrent()
                for (f in periods) { w.checkBar(b,f); checked++ }
            }
        }
        val corrected = w.clock / UNIT * UNIT - 8 * UNIT
        w.corrections[corrected] = 5600
        w.update(corrected); runCurrent()
        advanceTimeBy(1300); runCurrent()
        for (f in periods.drop(1)) {
            val bucket = corrected / f.millis * f.millis
            val revised = w.expected(w.native(bucket,f.seconds/60))
            assertEquals(revised,b.history(PRODUCT,f).single { it.timeMs == bucket })
            val disk = b.projectedHistory(PRODUCT to f)
            assertEquals(revised,disk.single { it.timeMs == bucket })
            assertTrue(disk.last().timeMs + f.millis <= w.clock)
            w.checkBar(b,f)
        }
        println("snapshot checks=$checked and closed OHLCV corrections OK")
        b.disconnect()
    }

    @Test fun sparseStartAndLateGapKeepNative() = runTest {
        val w = Exchange(backgroundScope)
        w.omitMinute = MIDNIGHT
        val b = broker(w)
        b.select(listOf(Timeframe.M5))
        advanceTimeBy(1200); runCurrent()
        assertEquals(setOf(1,5),w.live.values.toSet())
        w.checkBar(b,Timeframe.M5)
        w.omitMinute = null
        w.update(MIDNIGHT); runCurrent()
        assertEquals(listOf(1),w.live.values.toList())
        w.clock += 3*UNIT
        w.update(); advanceTimeBy(1000); runCurrent()
        w.checkBar(b,Timeframe.M5)
        assertTrue(5 in w.live.values)
        b.disconnect()
    }

    @Test fun reconnectUsesNativeHistoryAgain() = runTest {
        val w = Exchange(backgroundScope)
        val b = broker(w)
        b.select(periods)
        advanceTimeBy(1200); runCurrent()
        assertEquals(listOf(1),w.live.values.toList())
        val old = w.md
        old.queue.close()
        runCurrent()
        w.clock += 13*UNIT
        advanceTimeBy(12000); runCurrent()
        assertNotSame(old,w.md)
        for (f in periods) {
            w.checkBar(b,f)
            val data = b.history(PRODUCT,f)
            assertTrue(data.zipWithNext().all { (a,c) -> c.timeMs-a.timeMs == f.millis })
            for (bar in data.takeLast(16)) assertEquals(w.expected(w.native(bar.timeMs,f.seconds/60)),bar)
        }
        assertEquals(listOf(1),w.live.values.toList())
        b.disconnect()
    }

    @Test fun consumersShareValidatedSourceAndRestoreStandalone() = runTest {
        val w = Exchange(backgroundScope)
        val b = broker(w)
        b.select(periods)
        advanceTimeBy(1200); runCurrent()
        val keys = periods.map { PRODUCT to it }
        b.watchIntraday(keys, emptySet(),setOf(keys[1]),setOf(keys[2]))
        advanceTimeBy(900); runCurrent()
        assertEquals(listOf(1),w.live.values.sorted())
        w.clock += UNIT
        w.update(); runCurrent()
        for (f in periods) w.checkBar(b,f)
        b.watchIntraday(keys.slice(1..2),emptySet(),setOf(keys[1]),setOf(keys[2]))
        advanceTimeBy(1000); runCurrent()
        assertEquals(listOf(5,15),w.live.values.sorted())
        w.clock += UNIT
        w.update(); runCurrent()
        for (f in periods.slice(1..2)) w.checkBar(b,f)
        b.disconnect()
    }

    @Test fun localOnlyPreload() = runTest {
        val w = Exchange(backgroundScope)
        val b = broker(w)
        b.preferLocalIntradayPreload()
        val input = (0..4).flatMap { i -> periods.map { "Q$i" to it } }
        b.preloadHistory(input)
        advanceTimeBy(30000); runCurrent()
        println("preload 20 series gets=${w.gets} cancel=${w.cancels}")
        assertEquals(0,w.gets)
        b.disconnect()
    }

    @Test fun restartAfterSeparateCheckpoint() = runTest {
        val store = Store()
        val w = Exchange(backgroundScope)
        val b = broker(w,store)
        b.select(periods)
        advanceTimeBy(1200); runCurrent()
        repeat(20) { w.clock += UNIT; w.update(); runCurrent() }
        advanceTimeBy(1200); runCurrent()
        val native = b.cachedHistory(PRODUCT,Timeframe.M5).candles
        val tail = b.projectedHistory(PRODUCT to Timeframe.M5)
        assertEquals(MIDNIGHT-5*UNIT,native.last().timeMs)
        assertEquals(MIDNIGHT+15*UNIT,tail.last().timeMs)
        assertEquals(tail.last(),joinedPreview(native,tail,Timeframe.M5,w.clock,DEPTH)?.last())
        assertNull(joinedPreview(native,tail.dropLast(2)+tail.last(),Timeframe.M5,w.clock,DEPTH))
        assertNull(joinedPreview(native,tail,Timeframe.M5,tail.last().timeMs,DEPTH))
        b.disconnect(); advanceTimeBy(1000);runCurrent()
        val next = Exchange(backgroundScope).apply { clock=w.clock+9*UNIT }
        val fresh = broker(next,store)
        fresh.select(periods)
        advanceTimeBy(2000); runCurrent()
        assertEquals(listOf(1),next.live.values.toList())
        for (f in periods) next.checkBar(fresh,f)
        store.data.clear()
        fresh.clearChartHistory(null)
        advanceTimeBy(1500); runCurrent()
        assertTrue(fresh.projectedHistory(PRODUCT to Timeframe.M5).isEmpty())
        for (f in periods) next.checkBar(fresh,f)
        fresh.disconnect()
    }

    @Test fun tenProductsAllAlignedPeriods() = runTest {
        val pairs = listOf("ES","MES","NQ","MNQ","YM","MYM","GC","MGC","CL","MCL")
        val frames = (2..60).map { Timeframe.ofMinutes(it) }.filter { it.canProjectMinutes() }
        var checks = 0
        for ((index,symbol) in pairs.withIndex()) {
            val w = Exchange(backgroundScope)
            val b = broker(w)
            val keys = (listOf(Timeframe.M1)+frames).map { (symbol+"Z6") to it }
            b.watchIntraday(keys+keys+keys+keys,emptySet(),emptySet(),emptySet())
            advanceTimeBy(2200);runCurrent()
            assertEquals(listOf(1),w.live.values.toList())
            assertEquals(keys.size,w.gets)
            repeat(65) { i ->
                w.clock += UNIT
                w.prints[w.clock/UNIT*UNIT] = mutableListOf(Trade(w.clock,5500L+index*10+i,1L+index))
                w.update();runCurrent()
                for ((name,f) in keys) {
                    assertEquals(w.expected(w.bar(f.seconds/60)),b.history(name,f).last())
                    checks++
                }
            }
            assertEquals(keys.size,w.gets)
            b.select(emptyList()); advanceTimeBy(800);runCurrent()
            assertTrue(w.live.isEmpty())
            b.disconnect();runCurrent()
        }
        println("ten products four copies frames=${frames.size+1} checks=$checks")
    }

    @Test fun invalidInputCannotReplaceNative() {
        val w = Exchange(CoroutineScope(Job()))
        val native = listOf(w.native(MIDNIGHT-5*UNIT,5),w.bar(5))
        val mins = (-5..1).map { w.native(MIDNIGHT+it*UNIT,1) }
        fun attach(input:List<Candle>) = IntradayProjection.attach(Timeframe.M5,native,input,DEPTH)
        assertNotNull(attach(mins))
        assertNull(attach(mins.drop(1)))
        assertNull(attach(mins.dropLast(1)+mins.last().copy(volume=null)))
        assertNull(attach(mins.dropLast(1)+mins.last().copy(volume=Long.MAX_VALUE)))
        assertNull(attach(mins.dropLast(1)+mins.last().copy(low=1)))
        assertNull(attach(mins.dropLast(1)+mins.last().copy(timeMs=mins.last().timeMs+500)))
        assertFalse(Timeframe.ofMinutes(7).canProjectMinutes())
        assertFalse(Timeframe.ofSeconds(15).canProjectMinutes())
        assertFalse(Timeframe.ofMinutes(120).canProjectMinutes())
        w.scope.cancel()
    }

    // Desktop Pine and alert tests consume the same independently generated exchange prints.
    fun compareSignals(check: (List<Candle>, List<Candle>) -> Unit) = runTest {
        val w = Exchange(backgroundScope)
        val b = broker(w)
        val key = PRODUCT to Timeframe.M5
        b.watchIntraday(listOf(PRODUCT to Timeframe.M1,key,key),emptySet(),setOf(key),setOf(key))
        advanceTimeBy(800); runCurrent()
        assertEquals(listOf(1),w.live.values.toList())
        repeat(80) {
            w.clock += UNIT
            w.update(); runCurrent()
            val local = b.history(PRODUCT,Timeframe.M5)
            val last = w.clock / (5*UNIT) * (5*UNIT)
            val native = List(DEPTH) { i -> w.expected(w.native(last - (DEPTH - 1 - i) * 5 * UNIT,5)) }
            assertEquals(native,local)
            check(native,local)
        }
        b.disconnect()
    }

    @Test fun silentDatedM1NeedsFreshTradeEvidence() = runTest {
        // MockTradovateWire sends an initial quote dated Dec 30. Later evidence must be newer.
        val w = Exchange(backgroundScope).apply { clock += 9 * 86_400_000L }
        val b = broker(w)
        b.select(periods)
        advanceTimeBy(1100); runCurrent()
        assertEquals(listOf(1),w.live.values.toList())
        val previous = w.live.keys.single()
        val before = w.gets
        suspend fun send(entry: String, at: Long) {
            w.md.queue.send("""a[{"e":"md","d":{"quotes":[{"contractId":200,"timestamp":"${Instant.fromEpochMilliseconds(at)}","entries":{"$entry":{"price":5525}}}]}}]""")
        }
        w.clock += 3 * UNIT
        // Clock advance, old trade, and best bid alone must not trigger any broker reads.
        send("Trade",w.clock-10000)
        send("Bid",w.clock)
        w.md.quote("5525","5525.25",w.clock)
        advanceTimeBy(3000);runCurrent()
        assertEquals(w.clock, b.market.value.quotes[PRODUCT]?.timeMs)
        assertEquals(before,w.gets)
        repeat(100) { send("Trade",w.clock) }
        advanceTimeBy(2500);runCurrent()
        println("stalled M1 recovery reads=${w.gets-before}, active=${w.live.values}")
        assertTrue(previous !in w.live)
        assertEquals(listOf(1),w.live.values.toList())
        assertTrue(w.gets-before in 1..8)
        for (f in periods) w.checkBar(b,f)
        w.clock += UNIT
        w.update();runCurrent()
        for (f in periods) w.checkBar(b,f)
        b.select(emptyList());advanceTimeBy(1500);runCurrent()
        assertEquals(w.gets*2,w.cancels)
        b.disconnect()
    }

    @Test fun singleColdChangeStartsWithoutDebounceAndClosingDuringBurstReleasesEverything() = runTest {
        val w = Exchange(backgroundScope)
        val b = broker(w)
        b.select(listOf(Timeframe.M5));runCurrent()
        assertEquals(1,w.gets)
        assertEquals(listOf(5),w.live.values.toList())
        advanceTimeBy(10)
        b.select(listOf(Timeframe.M15));runCurrent()
        advanceTimeBy(10)
        b.select(listOf(Timeframe.H1));runCurrent()
        b.select(emptyList())
        advanceTimeBy(1000);runCurrent()
        assertEquals(1,w.gets)
        assertEquals(2,w.cancels)
        assertTrue(w.live.isEmpty())
        b.disconnect()
    }
    @Test fun firstVisitAndSwipe() = runTest {
        val frames = listOf(5,15,60,2,3,4,6,10,12,20,30).map { Timeframe.ofMinutes(it) }
        for (gap in listOf(500L, 10L, 25L, 50L)) {
            val w = Exchange(backgroundScope)
            val b = broker(w)
            b.select(listOf(Timeframe.M1))
            advanceTimeBy(1400); runCurrent()
            assertEquals(1, w.gets)
            val rest = w.delegate.requests.size
            val other = w.other
            val first = mutableListOf<Long>()
            val confirmed = mutableListOf<Long>()
            var checks = 0
            for (f in frames) {
                val t = currentTime
                b.select(listOf(f)); runCurrent()
                val n = f.seconds/60
                val expected = w.expected(w.bar(n))
                fun visible() = b.history(PRODUCT,f).ifEmpty { b.intradayPreview(PRODUCT,f) }
                while (currentTime-t < gap && visible().lastOrNull() != expected) {
                    advanceTimeBy(1); runCurrent()
                }
                if (visible().lastOrNull() == expected) {
                    first += currentTime-t
                    val shown = visible()
                    assertTrue(shown.zipWithNext().all { it.second.timeMs-it.first.timeMs==f.millis })
                    for (bar in shown) {
                        assertEquals(w.expected(w.native(bar.timeMs,n)),bar)
                        checks++
                    }
                }
                while (currentTime-t < gap && b.history(PRODUCT,f).lastOrNull() != expected) {
                    advanceTimeBy(1);runCurrent()
                }
                if (b.history(PRODUCT,f).lastOrNull()==expected) confirmed += currentTime-t
                advanceTimeBy(gap-(currentTime-t));runCurrent()
            }
            advanceTimeBy(1800);runCurrent()
            if (gap==500L) assertEquals(frames.size,confirmed.size)
            w.checkBar(b,frames.last())
            assertEquals(listOf(1),w.live.values.toList())
            println("first-visit gap=$gap get=${w.gets-1} cancel=${w.cancels} REST=${w.delegate.requests.size-rest} otherMD=${w.other-other} visible=$first native=$confirmed checked=$checks")
            b.select(emptyList());advanceTimeBy(1500);runCurrent()
            assertTrue(w.live.isEmpty())
            assertEquals(w.gets*2,w.cancels)
            b.disconnect()
        }
    }

    @Test fun allPreviewsArePaintOnlyAndUseOneMinuteChannel() = runTest {
        val w = Exchange(backgroundScope)
        val store = Store()
        val b = broker(w,store)
        b.select(listOf(Timeframe.M1))
        advanceTimeBy(1400); runCurrent()
        val expected = listOf(2, 3, 5, 10, 15, 30, 60)
        assertEquals(expected, MinutePreview.frames.map { it.seconds / 60 })
        val written = store.data.keys.filter { "tradovate-preview-v1" in it }
        assertEquals(expected, written.map { it.substringAfterLast('-').toInt() }.sorted())
        println("prebuilt=$expected writes=${written.size}")
        assertEquals(1,w.gets)
        assertEquals(0,w.cancels)
        assertEquals(listOf(1),w.live.values.toList())
        assertTrue(b.intradayPreview(PRODUCT,Timeframe.ofMinutes(7)).isEmpty())
        assertTrue(b.intradayPreview(PRODUCT,Timeframe.ofMinutes(120)).isEmpty())
        assertTrue(b.intradayPreview("NQZ6",Timeframe.M5).isEmpty())
        var checks = 0
        repeat(125) { minute ->
            if (minute > 0) w.clock += UNIT
            val at = w.clock/UNIT*UNIT
            w.prints.getOrPut(at) { mutableListOf() }.add(Trade(w.clock,5560L+minute,8))
            w.update();w.update()
            if (minute == 60) {
                w.corrections[at - 3*UNIT] = 5432
                w.update(at - 3*UNIT)
            }
            runCurrent()
            for (f in MinutePreview.frames) {
                val rows = b.intradayPreview(PRODUCT,f)
                assertTrue(rows.size in 2..65)
                assertEquals(w.expected(w.bar(f.seconds/60)), rows.last())
                assertTrue(b.history(PRODUCT,f).isEmpty())
                for (bar in rows) {
                    assertEquals(w.expected(w.native(bar.timeMs,f.seconds/60)),bar)
                    checks++
                }
            }
        }
        println("preview-only OHLCV checks=$checks gets=${w.gets} cancels=${w.cancels}")
        assertTrue(b.cachedHistory(PRODUCT,Timeframe.M5).candles.isEmpty())
        assertTrue(b.projectedHistory(PRODUCT to Timeframe.M5).isEmpty())
        assertEquals(1,w.gets)
        assertEquals(0,w.cancels)
        b.select(listOf(Timeframe.M5));runCurrent()
        assertTrue(b.history(PRODUCT,Timeframe.M5).isEmpty())
        assertTrue(b.intradayPreview(PRODUCT,Timeframe.M5).isNotEmpty())
        advanceTimeBy(150);runCurrent()
        assertTrue(b.intradayPreview(PRODUCT,Timeframe.M5).isEmpty())
        w.checkBar(b,Timeframe.M5)
        b.select(emptyList());advanceTimeBy(1500);runCurrent()
        assertTrue(b.intradayPreview(PRODUCT,Timeframe.H1).isEmpty())
        assertEquals(2*w.gets,w.cancels)
        b.disconnect()
    }

    @Test fun previewsStayOffWhenSparseOrStaleAndNativeWinsMismatch() = runTest {
        val w = Exchange(backgroundScope).apply { omitMinute = MIDNIGHT }
        val b = broker(w)
        b.select(listOf(Timeframe.M1)); advanceTimeBy(1000);runCurrent()
        assertTrue(b.intradayPreview(PRODUCT,Timeframe.M5).isEmpty())
        w.omitMinute = null
        w.update(MIDNIGHT);runCurrent()
        val prior = b.intradayPreview(PRODUCT,Timeframe.M5).last()
        // A print known only to the independent native 5m response must prevent handoff.
        w.prints.getOrPut(w.clock/UNIT*UNIT) { mutableListOf() }.add(Trade(w.clock,5678,11))
        b.select(listOf(Timeframe.M5));advanceTimeBy(250);runCurrent()
        assertNotEquals(prior,b.history(PRODUCT,Timeframe.M5).last())
        w.checkBar(b,Timeframe.M5)
        assertEquals(setOf(1,5),w.live.values.toSet())
        assertTrue(b.intradayPreview(PRODUCT,Timeframe.M5).isEmpty())
        w.clock += UNIT
        assertTrue(b.intradayPreview(PRODUCT,Timeframe.H1).isEmpty())
        w.update();runCurrent()
        b.disconnect();runCurrent()
        assertTrue(b.intradayPreview(PRODUCT,Timeframe.H1).isEmpty())
    }

    @Test fun restartShowsOnlyClosedPreviewBeforeCalibration() = runTest {
        val store = Store()
        val w = Exchange(backgroundScope)
        val b = broker(w,store)
        b.select(listOf(Timeframe.M1))
        advanceTimeBy(1800);runCurrent()
        b.disconnect();advanceTimeBy(1000);runCurrent()
        val next = Exchange(backgroundScope)
        val fresh = broker(next,store)
        fresh.select(listOf(Timeframe.M5));runCurrent()
        val rows = fresh.intradayPreview(PRODUCT,Timeframe.M5)
        assertEquals(MIDNIGHT-5*UNIT,rows.last().timeMs)
        for (bar in rows) assertEquals(next.expected(next.native(bar.timeMs,5)),bar)
        assertTrue(fresh.history(PRODUCT,Timeframe.M5).isEmpty())
        advanceTimeBy(1000);runCurrent()
        next.checkBar(fresh,Timeframe.M5)
        assertTrue(fresh.intradayPreview(PRODUCT,Timeframe.M5).isEmpty())
        fresh.disconnect()
    }

    @Test fun allSevenCalibratedTailsFollowTheMinuteFeedAfterSwitchingAway() = runTest {
        val w = Exchange(backgroundScope)
        val b = broker(w, Store())
        val frames = listOf(2, 3, 5, 10, 15, 30, 60).map { Timeframe.ofMinutes(it) }
        for (frame in frames + Timeframe.M1) {
            b.select(listOf(frame))
            advanceTimeBy(1500); runCurrent()
            w.checkBar(b, frame)
        }
        assertEquals(listOf(1), w.live.values.toList())
        val requests = w.gets to w.cancels
        repeat(61) {
            w.clock += UNIT
            w.update(); runCurrent()
            for (frame in frames) w.checkBar(b, frame)
        }
        assertEquals(requests, w.gets to w.cancels)
        b.select(emptyList()); advanceTimeBy(1500); runCurrent()
        assertTrue(w.live.isEmpty())
        assertEquals(2*w.gets, w.cancels)
        b.disconnect()
    }

    @Test fun otherAlignedPeriodsOnlyRunOnDemand() = runTest {
        for (n in listOf(4, 6, 12, 20)) {
            val frame = Timeframe.ofMinutes(n)
            val w = Exchange(backgroundScope)
            val store = Store()
            val b = broker(w, store)
            b.select(listOf(frame))
            runCurrent()
            assertTrue(store.previewReads.isEmpty(), "Must not read a legacy ${n}m preview")
            advanceTimeBy(1400); runCurrent()
            w.checkBar(b, frame)
            assertEquals(listOf(1), w.live.values.toList())
            w.clock += UNIT
            w.update(); runCurrent()
            w.checkBar(b, frame)
            val last = b.history(PRODUCT, frame).last()
            b.select(listOf(Timeframe.M1))
            advanceTimeBy(900); runCurrent()
            w.clock += UNIT
            w.update(); runCurrent()
            assertEquals(last, b.history(PRODUCT, frame).last(), "Hidden ${n}m must stop updating")
            assertTrue(b.intradayPreview(PRODUCT, frame).isEmpty())
            assertFalse(store.data.keys.any { "tradovate-preview-v1" in it && it.endsWith("-$n") })
            b.select(listOf(frame))
            advanceTimeBy(900); runCurrent()
            w.checkBar(b, frame)
            b.select(emptyList()); advanceTimeBy(1200); runCurrent()
            assertTrue(w.live.isEmpty())
            assertEquals(2*w.gets, w.cancels)
            b.disconnect()
        }
    }
}
