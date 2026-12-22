package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Instant

private val roots = listOf("MNQ", "MES", "NQ", "ES", "MGC", "MCL")
private fun row(raw: String) = Json.parseToJsonElement(raw).jsonObject

/** One login, six real watch-list aliases, two dated candidates each. Count only the mock wire. */
@OptIn(ExperimentalCoroutinesApi::class)
private class SixWire(val scenario: String, val test: TestScope, val base: MockTradovateWire = MockTradovateWire()) : TradovateWire by base {
    val rest = mutableListOf<String>()
    val ws = mutableListOf<String>()
    val dates = mutableSetOf<String>()
    val calendarTimes = mutableListOf<Long>()
    val daily = mutableListOf<String>()
    val subscriptions = mutableListOf<String>()
    val chartTimes = mutableListOf<Long>()
    val dailyStarts = mutableListOf<Long>()
    val retryStarts = mutableListOf<Long>()
    val restStarts = mutableListOf<Long>()
    val metadataStarts = mutableListOf<Long>()
    val holds = mutableListOf<Pair<Long, Long>>()
    val issued = mutableMapOf<String, JsonObject>()
    val retried = mutableListOf<Pair<String, JsonObject>>()
    var changed = false
    var injected = false
    var now = Instant.parse(when (scenario) {
        "open" -> "2026-12-18T16:00:00Z"
        "friday" -> "2026-12-18T23:30:00Z"
        "saturday" -> "2026-12-19T14:00:00Z"
        else -> "2026-12-20T09:00:00Z"
    }).toEpochMilliseconds()
    val contracts = roots.flatMapIndexed { i, root -> listOf("H7", "M7").mapIndexed { j, month ->
        row("""{"id":${200+2*i+j},"contractMaturityId":${300+2*i+j},"name":"$root$month"}""")
    } }
    private val maturities = contracts.indices.map { i ->
        val date = if (i%2 == 0) "2027-03-20" else "2027-06-20"
        row("""{"id":${300+i},"productId":${400+i/2},"expirationDate":"${date}T00:00:00Z"}""")
    }
    private val products = roots.mapIndexed { i, root ->
        row("""{"id":${400+i},"name":"$root","description":"Mock $root","currencyId":1,"productType":"Futures","tickSize":0.25,"valuePerPoint":5}""")
    }
    init {
        base.snapshot = JsonObject(base.snapshot + mapOf("contracts" to JsonArray(contracts),
            "contractMaturities" to JsonArray(maturities), "products" to JsonArray(products)))
    }
    private var channel = 1000
    private fun ids(path: String) = path.substringAfter('=').split(',').map(String::toLong)
    override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
        val route = path.substringBefore('?')
        rest += route
        restStarts += test.currentTime
        if (route in setOf("contractMaturity/deps", "contract/ldeps", "tradingSession/ldeps")) metadataStarts += test.currentTime
        if (scenario == "twoHolds" && route == "contractMaturity/deps" && rest.count { it == route } <= 2)
            return row("""{"p-time":12}""")
        if (!injected && route == "contractMaturity/deps" && scenario in listOf("months", "network", "always")) {
            injected = true
            if (scenario == "network") throw TradovateRemoteException(0, "offline")
            return row("""{"p-time":12,"p-ticket":"mock"}""")
        }
        if (scenario == "always" && route == "contractMaturity/deps") return row("""{"p-time":12}""")
        return when (route) {
            "contractMaturity/deps" -> JsonArray(maturities.filter { it.long("productId") in ids(path) })
            "contract/ldeps" -> JsonArray(contracts.filter { it.long("contractMaturityId") in ids(path) })
            "contract/item" -> contracts.single { it.long("id") in ids(path) }
            "contractMaturity/item" -> maturities.single { it.long("id") in ids(path) }
            "tradingSession/ldeps" -> {
                calendarTimes += test.currentTime
                val days = when (scenario) {
                    "tail" -> listOf(16,17,18)
                    "holiday" -> listOf(16,17,21)
                    else -> listOf(16,17,18,21,22)
                }
                JsonArray(ids(path).flatMap { id -> days.map { d ->
                    row("""{"contractMaturityId":$id,"tradeDate":{"year":2026,"month":12,"day":$d},"startTime":"2026-12-${d-1}T23:00Z","endTime":"2026-12-${d}T22:00Z"}""")
                } })
            }
            else -> base.request(hosts, token, method, path, body)
        }
    }
    var generation = 0
    var lastMarket = base.market
    override suspend fun socket(url: String): TradovateWireSocket {
        val md = "md" in url
        val socket = if (md) {
            if (generation++ > 0) lastMarket = base.MockSocket(true)
            lastMarket
        } else if (generation > 0) base.MockSocket(false) else base.account
        return object : TradovateWireSocket by socket {
            override suspend fun send(text: String) {
                if (text == "[]") return
                val route = text.substringBefore('\n')
                ws += route
                if (route !in listOf("md/getChart", "md/subscribequote")) return socket.send(text)
                val id = text.split('\n')[1]
                val body = row(text.substringAfter("\n\n"))
                val symbol = body.str("symbol")!!
                suspend fun reply(value: String) = socket.queue.send("""a[{"i":$id,"s":200,"d":$value}]""")
                if (route == "md/subscribequote") {
                    subscriptions += symbol
                    if (scenario == "quoteDenied" && symbol == "MNQH7") return reply("""{"errorCode":"AccessDenied","errorText":"No market entitlement"}""")
                    reply("""{"mode":"RealTime"}""")
                    if (scenario == "open") {
                        val contract = contracts.single { it.str("name") == symbol }.long("id")
                        socket.queue.send("""a[{"e":"md","d":{"quotes":[{"contractId":$contract,"timestamp":"${Instant.fromEpochMilliseconds(now)}","entries":{"Bid":{"price":5500},"Offer":{"price":5500.25}}}]}}]""")
                    }
                    return
                }
                val range = body["timeRange"]!!.jsonObject
                val isDaily = body["chartDescription"]!!.jsonObject.str("underlyingType") == "DailyBar"
                val t = test.currentTime
                chartTimes += t
                val ticket = body.str("p-ticket")
                if (ticket != null) {
                    retried += ticket to JsonObject(body - "p-ticket")
                    retryStarts += t
                } else if (isDaily) dailyStarts += t
                suspend fun pause(seconds: Int) {
                    val key = "chart-${issued.size}"
                    issued[key] = body
                    holds += t to (t + 1000L * seconds)
                    reply("""{"p-ticket":"$key","p-time":$seconds}""")
                }
                when (scenario) {
                    // Synthetic service rules for exercising concurrent handshakes.
                    "reissued" -> if (chartTimes.count { t - it < 1000 } > 1) {
                        holds += t to (t + 2000)
                        return reply("""{"p-ticket":"same","p-time":2}""")
                    }
                    "pressure" -> if (chartTimes.count { t - it < 1000 } > 1) return pause(2)
                    "staggered" -> if (isDaily && holds.size < 3) return pause(2 + holds.size)
                    "each" -> if (ticket == null) return pause(2)
                    "persistent" -> return pause(2)
                }
                if (!isDaily) return socket.send(text)
                val date = range.str("asFarAsTimestamp")!!.take(10)
                dates += date
                daily += symbol
                if (!injected && scenario in listOf("ticket", "fraction", "captcha", "noTime", "invalid")) {
                    injected = true
                    when (scenario) {
                        "ticket" -> return reply("""{"p-ticket":"mock","p-time":12}""")
                        "fraction" -> return reply("""{"p-ticket":"mock","p-time":0.75}""")
                        "captcha" -> return reply("""{"p-ticket":"mock","p-time":2,"p-captcha":true}""")
                        "noTime" -> return reply("""{"p-ticket":"mock"}""")
                    }
                }
                if (symbol == "@MNQ" && scenario == "denied") return reply("""{"errorText":"No market entitlement","errorCode":"AccessDenied"}""")
                val price = if (symbol.startsWith('@') || symbol.endsWith(if (changed) "M7" else "H7") ||
                    scenario == "tie" && symbol == "MNQM7") 5500 else 5400
                val volume = if (scenario == "one" && symbol == "@MNQ") 1234 else 1000
                val cid = ++channel
                val extra = if (scenario == "invalid") ""","p-ticket":null,"p-time":null""" else ""
                val bars = if (scenario == "missing" && symbol == "@MNQ") "[]" else
                    """[{"timestamp":"${date}T00:00Z","close":$price,"upVolume":$volume,"downVolume":0}]"""
                socket.queue.send("""a[{"e":"chart","d":{"charts":[{"id":$cid,"s":"db","bars":$bars},{"id":$cid,"eoh":true}]}}]""")
                reply("""{"historicalId":$cid,"realtimeId":$cid,"mode":"RealTime"$extra}""")
            }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun TestScope.six(scenario: String, review: suspend TestScope.(TradovateBroker, SixWire) -> Unit = { _, _ -> }) {
    val f = SixWire(scenario, this)
    val worker = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
    val b = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-guard-test-1234", null,
        42, "test", 4102444800000), f, worker, now = { f.now }, budgets = TradovateRequestBudgets(testScheduler.timeSource))
    val seed = if (scenario == "highUsage") 5001 else 0
    repeat(seed) { b.apiBudget.dispatch(false) }
    try {
        b.connect()
        if (scenario == "afterWait") {
            b.apiBudget.observe(null, "md/getChart", 200, penaltyMs = 200)
            advanceTimeBy(201)
            b.apiBudget.tick()
        }
        val all = roots.map { "@$it" }.toSet()
        b.watch("@MNQ", Timeframe.M5)
        b.watchQuotes(all)
        if (scenario == "windows") repeat(10) { b.watch("@MNQ", Timeframe.M5); b.watchQuotes(all) }
        if (scenario == "reconnect") { advanceTimeBy(750); f.lastMarket.queue.close() }
        var done: Long? = null
        repeat(1800) {
            advanceTimeBy(50)
            runCurrent()
            if (done == null && b.instruments.count { it.symbol in all && it.executionSymbol != null } == 6) done = currentTime
        }
        val rows = b.instruments.filter { it.symbol in all }
        val failed = rows.filter { it.executionSymbol == null }
        println("SIX|$scenario|${f.rest.size}|${f.ws.size}|${f.ws.count { it == "md/getChart" }}|${f.ws.count { it == "md/cancelChart" }}|${f.subscriptions.size}|${rows.size-failed.size}|$done|${failed.map { it.tradeSymbolStatus }.distinct()}|${f.calendarTimes.size}|${f.daily.firstOrNull()}")
        assertTrue(f.rest.none { it.startsWith("order/") })
        assertEquals(seed + f.rest.size + f.ws.size, b.apiUsage.value.total)
        review(b, f)
    } finally { b.disconnect(); runCurrent() }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MarketRecoveryTest {
    @Test fun marketSnapshotUsesOnlyMatchedDatedMonthSessions() = runTest {
        six("tail") { b, f ->
            val calendar = assertNotNull(b.market.value.sessionCalendar)
            assertTrue(calendar.ready)
            assertEquals(roots.map { "${it}H7" }.toSet(), calendar.byContract.keys)
            for (hours in calendar.byContract.values) {
                assertEquals(3, hours.size)
                assertEquals(kotlin.time.Instant.parse("2026-12-18T22:00:00Z").toEpochMilliseconds(), hours.last().closeMs)
                assertTrue(hours.none { it.contains(f.now) })
            }
            assertEquals(roots.size, f.calendarTimes.size)
        }
    }

    private suspend fun TestScope.matched(s: String, date: String = "2026-12-18") = six(s) { b, f ->
        assertEquals(setOf(date), f.dates)
        for (root in roots) {
            val spec = b.instruments.single { it.symbol == "@$root" }
            assertEquals("${root}H7", spec.executionSymbol, spec.tradeSymbolStatus)
            assertEquals("${root}H7", spec.quoteSymbol)
            assertTrue("${root}H7" in f.subscriptions)
        }
        if (s != "reconnect") assertEquals(6, f.subscriptions.size)
        if (s == "open") assertTrue(b.market.value.quotes.isNotEmpty())
        else {
            assertTrue(b.market.value.quotes.isEmpty())
            assertFalse(b.openSession("100").preview(OrderRequest("MNQH7", Side.BUY, OrderKind.MARKET, 100,
                sourceSymbol = "@MNQ")).valid)
        }
        val total = b.apiUsage.value.total
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(total, b.apiUsage.value.total)
        assertTrue(b.marketRecovery.value.isEmpty())
    }

    private suspend fun TestScope.checkTicketRecovery(scenario: String) = six(scenario) { b, f ->
        assertEquals(6, b.instruments.count { it.isContinuous && it.executionSymbol != null })
        assertEquals(roots.map { "${it}H7" }.toSet(), f.subscriptions.toSet())
        assertEquals(6, f.subscriptions.size)
        assertTrue(f.holds.isNotEmpty())
        // Same-tick sends may already have left before the first refusal arrived.
        for ((start, end) in f.holds) assertTrue(f.chartTimes.none { it > start && it < end })
        // More than one ticket can now become eligible at the very same deadline.
        assertTrue(f.retryStarts.isNotEmpty())
        assertTrue(f.retryStarts.all { retry -> f.holds.any { retry >= it.second } })
        assertTrue(f.dailyStarts.groupingBy { it }.eachCount().values.any { it >= 2 })
        // The service may replace a ticket on the same body. Validate the complete
        // chain, including the prior ticket and the request that led to its issue.
        val retried = f.retried.toMap()
        assertEquals(f.issued.keys, retried.keys)
        for ((ticket, request) in f.issued) {
            val body = JsonObject(request - "p-ticket")
            assertEquals(body, retried.getValue(ticket))
            request.ticket()?.let { previous ->
                assertNotEquals(previous, ticket)
                assertEquals(body, retried.getValue(previous))
                assertTrue(f.retried.indexOfFirst { it.first == previous } < f.retried.indexOfFirst { it.first == ticket })
            }
        }
        assertEquals(f.issued.size, f.retried.size)
        assertEquals(19 + f.issued.size, f.chartTimes.size)
        assertEquals(18, f.ws.count { it == "md/cancelChart" })
        assertTrue(b.market.value.quotes.isEmpty())
        assertTrue(b.marketRecovery.value.isEmpty())
        val total = b.apiUsage.value.total
        advanceTimeBy(180_000)
        runCurrent()
        assertEquals(total, b.apiUsage.value.total)
    }

    private suspend fun TestScope.parallelMatch(scenario: String) = six(scenario) { broker, wire ->
        assertEquals(6, broker.instruments.count { it.isContinuous && it.executionSymbol != null })
        assertEquals(6, wire.subscriptions.distinct().size)
        assertEquals(12, wire.metadataStarts.size)
        assertTrue(wire.restStarts.zipWithNext().all { (a, b) -> b - a >= 100 })
        assertTrue(wire.metadataStarts.zipWithNext().all { (a, b) -> b - a >= 100 })
        assertTrue(wire.metadataStarts.zipWithNext().any { (a, b) -> b - a == 100L })
        assertEquals(18, wire.dailyStarts.size)
        // Continuous reference and both dated candidates must leave in the same tick.
        assertEquals(List(6) { 3 }, wire.dailyStarts.groupingBy { it }.eachCount().values.toList())
        assertEquals(18, wire.ws.count { it == "md/cancelChart" })
        assertTrue(wire.retryStarts.isEmpty())
    }

    @Test fun matchingSpacesMetadataAndLaunchesDailyChartsTogether() = runTest { parallelMatch("sunday") }
    @Test fun expiredHoldDoesNotSerializeNewMonthChecks() = runTest { parallelMatch("afterWait") }
    @Test fun localRedWarningDoesNotBlockMonthChecks() = runTest { parallelMatch("highUsage") }

    @Test fun sixAliasesRecoverFromBurstLimit() = runTest { checkTicketRecovery("pressure") }
    @Test fun overlappingChartTicketsHonorLatestDeadline() = runTest { checkTicketRecovery("staggered") }
    @Test fun eachRetryUsesItsOwnUnchangedBody() = runTest { checkTicketRecovery("each") }

    @Test fun reissuedTicketStillRequiresWaitAndConcurrentProgress() = runTest {
        six("reissued") { b, f ->
            assertEquals(6, b.instruments.count { it.isContinuous && it.executionSymbol != null })
            assertEquals(roots.map { "${it}H7" }.toSet(), f.subscriptions.toSet())
            for ((start, end) in f.holds) assertTrue(f.chartTimes.none { it > start && it < end })
            assertEquals(19 + f.retried.size, f.chartTimes.size)
            assertTrue(f.retried.isNotEmpty() && f.retried.all { it.first == "same" })
            assertTrue(f.retried.groupingBy { it.second }.eachCount().values.all { it <= 4 })
            val count = f.chartTimes.size
            advanceTimeBy(180_000)
            runCurrent()
            assertEquals(count, f.chartTimes.size)
        }
    }

    @Test fun persistentChartRefusalsDoNotLoopOrBind() = runTest {
        six("persistent") { b, f ->
            assertTrue(f.holds.isNotEmpty())
            assertTrue(f.subscriptions.isEmpty())
            assertTrue(b.instruments.none { it.isContinuous && it.executionSymbol != null })
            val before = f.chartTimes.toList()
            advanceTimeBy(300_000)
            runCurrent()
            assertEquals(before, f.chartTimes)
        }
    }

    @Test fun chartPacingIsCancellableAndDoesNotPauseQuotesOrOtherUsers() = runTest {
        val budget = ApiBudget({ 123456789L }) { currentTime }
        val other = ApiBudget({ 123456789L }) { currentTime }
        val route = "md/getChart"
        val starts = mutableListOf<Long>()
        suspend fun read() {
            budget.awaitChartStart()
            assertNotNull(budget.admit(true, route, BudgetWork.REQUIRED))
            starts += currentTime
        }
        budget.observe(null, route, 200, penaltyMs = 2000)
        assertFalse(budget.permits(BudgetWork.PRELOAD))
        assertTrue(other.permits(BudgetWork.PRELOAD))
        assertNotNull(other.admit(true, route, BudgetWork.REQUIRED))
        val first = launch { read() }
        val cancelled = launch { read() }
        val last = launch { read() }
        runCurrent()
        assertNotNull(budget.admit(true, "md/subscribequote", BudgetWork.REQUIRED))
        assertNotNull(budget.admit(true, "md/cancelChart", BudgetWork.REQUIRED))
        cancelled.cancelAndJoin()
        advanceTimeBy(1000)
        budget.observe(null, route, 200, penaltyMs = 3000)
        advanceTimeBy(3000)
        assertTrue(starts.isEmpty())
        first.join()
        last.join()
        assertEquals(listOf(4000L, 4000L), starts)
        assertEquals(4, budget.state.value.total)
        assertTrue(budget.permits(BudgetWork.PRELOAD))
    }

    @Test fun regularSessionUsesPreviousCompletedDay() = runTest { matched("open", "2026-12-17") }
    @Test fun fridayCloseUsesFriday() = runTest { matched("friday") }
    @Test fun saturdayWithoutLiveTicks() = runTest { matched("saturday") }
    @Test fun sundayWithoutLiveTicks() = runTest { matched("sunday") }
    @Test fun holidayUsesCalendarNotYesterday() = runTest { matched("holiday", "2026-12-17") }
    @Test fun fridayAtCalendarTail() = runTest { matched("tail") }
    @Test fun ticketOnFirstDailyRequest() = runTest { matched("ticket") }
    @Test fun fractionalPenalty() = runTest { matched("fraction") }
    @Test fun metadataRecoversOneSymbolAtATime() = runTest {
        six("months") { b, f ->
            assertEquals(6, b.instruments.count { it.isContinuous && it.executionSymbol != null })
            assertEquals("@MNQ", f.daily.first())
            assertEquals(6, f.calendarTimes.size)
            assertTrue(f.calendarTimes.first() >= 12_000)
            assertTrue(f.calendarTimes.zipWithNext().all { (prev, next) -> next - prev >= 900 })
            assertEquals(7, f.rest.count { it == "contractMaturity/deps" })
        }
    }
    @Test fun temporaryDisconnectRestoresInterruptedMatches() = runTest { matched("reconnect") }
    @Test fun shortNetworkFailureGetsOneBackoff() = runTest { matched("network") }
    @Test fun falsePenaltyPlaceholdersDoNotPause() = runTest { matched("invalid") }
    @Test fun repeatedWindowsDoNotDuplicateDailyReads() = runTest {
        six("windows") { _, f ->
            assertEquals(18, f.daily.size)
            assertEquals(18, f.daily.distinct().size)
            assertEquals("@MNQ", f.daily.first())
            assertEquals(6, f.subscriptions.size)
            assertEquals(6, f.calendarTimes.size)
        }
    }
    @Test fun refreshFanInAndManualBinding() = runTest {
        six("sunday") { b, f ->
            val before = f.daily.size
            f.changed = true
            coroutineScope { List(20) { launch { b.refreshContinuousQuotes(setOf("@MNQ")) } }.joinAll() }
            assertEquals(before + 3, f.daily.size)
            assertEquals("MNQM7", b.instruments.single { it.symbol == "@MNQ" }.executionSymbol)
            b.bindContinuousContract("@MNQ", "MNQH7")
            b.refreshContinuousQuotes(setOf("@MNQ"))
            advanceTimeBy(5000)
            val manual = b.instruments.single { it.symbol == "@MNQ" }
            assertEquals("MNQH7", manual.executionSymbol)
            assertEquals("手动绑定", manual.tradeSymbolStatus)
            assertEquals(before + 3, f.daily.size)
        }
    }
    @Test fun onlyTheFailedSymbolStaysUnresolved() = runTest {
        for ((s, expected) in listOf("denied" to "权限不足", "tie" to "无法唯一匹配",
            "missing" to "日线数据", "one" to "无法唯一匹配")) six(s) { b, _ ->
            val spec = b.instruments.single { it.symbol == "@MNQ" }
            assertNull(spec.executionSymbol)
            assertContains(spec.tradeSymbolStatus.orEmpty(), expected)
            assertEquals(5, b.instruments.count { it.isContinuous && it.executionSymbol != null })
            val before = b.apiUsage.value.total
            b.apiBudget.observe(null, "order/dryrun", 200, penaltyMs = 100)
            advanceTimeBy(180_000)
            assertEquals(before, b.apiUsage.value.total)
        }
    }
    @Test fun noRepeatedSubscriptionsOnEntitlementDenial() = runTest {
        six("quoteDenied") { b, f ->
            val alias = b.instruments.single { it.symbol == "@MNQ" }
            assertEquals("MNQH7", alias.executionSymbol)
            assertContains(alias.tradeSymbolStatus.orEmpty(), "权限不足")
            assertEquals(1, f.subscriptions.count { it == "MNQH7" })
        }
    }
    @Test fun secondSharedMetadataHoldRecoversAllAliasesWithoutManualRefresh() = runTest {
        six("twoHolds") { b, f ->
            val starts = f.rest.zip(f.restStarts).filter { it.first == "contractMaturity/deps" }.map { it.second }
            assertEquals(8, starts.size)
            assertTrue(starts[1] - starts[0] >= 12_000 && starts[2] - starts[1] >= 12_000)
            assertEquals(6, b.instruments.count { it.isContinuous && it.executionSymbol != null })
            assertEquals(6, f.subscriptions.size)
            assertEquals(6, f.subscriptions.distinct().size)
            assertTrue(b.marketRecovery.value.isEmpty())
        }
    }

    @Test fun repeatedPenaltiesDoNotLoop() = runTest {
        six("always") { b, f ->
            val total = b.apiUsage.value.total
            advanceTimeBy(300_000)
            runCurrent()
            assertTrue(f.rest.count { it == "contractMaturity/deps" } <= 7)
            assertTrue(f.subscriptions.isEmpty())
            assertEquals(total, b.apiUsage.value.total)
        }
    }
    @Test fun unknownWaitAndCaptchaNeverUseAShortRetry() = runTest {
        for (s in listOf("captcha", "noTime")) six(s) { b, f ->
            assertTrue(f.subscriptions.isEmpty())
            assertTrue(b.apiUsage.value.routeWaitMs.getValue("md/getChart") > 3_000_000L)
            assertTrue("@MNQ" in b.marketRecovery.value.getValue("md/getChart"))
            assertTrue(b.apiUsage.value.cooldownMs == 0L)
        }
    }

    @Test fun penaltyEvidenceIsTypedAndRedacted() = runTest {
        val budget = ApiBudget({ 123456789L }) { currentTime }
        val path = "md/getChart"
        for (text in listOf("""{"errorText":"ordinary business refusal"}""",
            """{"p-time":"bad","p-ticket":null}""", """{"p-time":-1,"p-ticket":{}}""",
            """{"p-captcha":false,"p-ticket":"   ","p-time":null}""", """{"p-time":0}""")) {
            val body = row(text)
            budget.observe(null, path, 200, body)
            assertTrue(budget.state.value.routeWaitMs.isEmpty())
            assertNull(penalty(200, body))
        }
        budget.observe(null, "$path?private=1", 200, row("""{"p-time":0.7501,"p-ticket":"private-ticket"}"""))
        val usage = budget.state.value
        assertEquals(751L, usage.routeWaitMs[path])
        assertEquals("p-ticket + p-time", usage.routeCauses[path]?.signal)
        assertEquals(123456789L, usage.routeCauses[path]?.observedAtMs)
        assertFalse("private" in usage.toString())
        assertFailsWith<TradovateRemoteException> { budget.checkRoute(path) }
        assertEquals(usage, budget.state.value)
        budget.checkRoute("order/cancelorder")
        advanceTimeBy(750)
        assertFailsWith<TradovateRemoteException> { budget.checkRoute(path) }
        advanceTimeBy(1)
        budget.tick()
        assertTrue(budget.state.value.routeCauses.isEmpty())
    }
}
