package com.unitrading.tradovate

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

/** Barrier and clock are test-only. All counts are taken at BalanceFixture's mock POST boundary. */
@OptIn(ExperimentalCoroutinesApi::class)
class BalanceOverlapTest {
    @Test fun compareBalanceTraffic() {
        for (case in listOf("two","ten","hundred","multi","different","together","window","semaphore",
            "queued","already","changed","sync","connect","switch","reconnect","silent","exit","partial",
            "slow","lateRisk","throttle")) runTest { scenario(case) }
    }

    private suspend fun TestScope.scenario(case: String) {
        val n = when (case) { "multi","different" -> 20; "switch" -> 2; else -> 1 }
        val f = BalanceFixture(this,n)
        try {
            if (case != "connect") { f.broker.connect(); f.settle(); f.finishStartup() }
            f.peak = 0
            f.clear()
            val meter = ApiMeter({ currentTime },backgroundScope) {}
            ApiDiagnostics.install(meter)
            val start = currentTime
            val jobs = mutableListOf<Job>()
            val ends = mutableListOf<Long>()
            var logical = 0
            val pace = f.field("restQueue").let { q ->
                q.javaClass.getDeclaredField("pace").apply { isAccessible = true }.get(q) as PrioritySlots
            }
            fun holdQueue(ms: Long) {
                jobs += launch { pace.withPermit({true}) { delay(ms) } }
                runCurrent()
            }
            fun risk(id: Long = 100) {
                logical++
                jobs += launch {
                    f.broker.refreshDailyPnl(id.toString())
                    ends += currentTime - start
                }
            }
            suspend fun event() { logical++; f.change(); runCurrent() }
            var exitAt = -1L
            when (case) {
                "two","ten","hundred","multi","different","throttle" -> {
                    holdQueue(100)
                    if (case == "throttle") f.hook = { _,_ -> throw TradovateRemoteException(429,"fixture") }
                    repeat(when (case) { "two" -> 2; "hundred" -> 100; "different" -> 1; else -> 10 }) {
                        f.ids.forEach { risk(it) }
                    }
                }
                "together" -> { event(); risk() }
                "window","partial","slow" -> {
                    if (case == "partial") f.hook = { _,row ->
                        if (f.sent.size == 1) JsonObject(mapOf("totalPnL" to row.getValue("totalPnL"))) else row
                    }
                    if (case == "slow") f.hook = { _,row -> delay(180); row }
                    event()
                    advanceTimeBy(if (case == "slow") 1950 else 750)
                    risk()
                }
                "queued","semaphore" -> {
                    val slots = f.field("balanceSlots") as Semaphore
                    if (case == "semaphore") repeat(4) { slots.acquire() } else holdQueue(2200)
                    event(); advanceTimeBy(2050); runCurrent()
                    assertTrue(f.sent.isEmpty())
                    risk(); runCurrent()
                    if (case == "semaphore") { advanceTimeBy(150); repeat(4) { slots.release() } }
                }
                "already","silent" -> {
                    f.hook = { _,row -> if (f.sent.size == 1) delay(400); row }
                    event(); advanceTimeBy(2010)
                    assertEquals(1,f.sent.size)
                    if (case == "silent") f.versions[100] = 11
                    risk()
                }
                "changed","sync","switch","reconnect","lateRisk" -> {
                    f.hook = { _,row -> if (f.sent.size == 1) delay(450); row }
                    risk(); advanceTimeBy(10)
                    assertEquals(1, f.sent.size, case)
                    when (case) {
                        "changed" -> event()
                        "sync" -> { logical++; f.broker.resynchronize() }
                        "switch" -> { f.state(101); risk(101) }
                        "lateRisk" -> { f.versions[100] = 12; risk() }
                        else -> { logical++; f.replace(); advanceTimeBy(5000) }
                    }
                }
                "connect" -> {
                    jobs += launch { f.broker.connect() }; logical++
                    while (f.sent.isEmpty()) advanceTimeBy(1)
                    assertFalse(f.broker.market.value.tradingReady)
                    risk()
                }
                "exit" -> {
                    event(); advanceTimeBy(1900); holdQueue(300)
                    repeat(2) { risk() }
                    advanceTimeBy(110)
                    f.writes = { path,_ ->
                        assertEquals("order/liquidateposition",path)
                        assertEquals(-1L,exitAt)
                        exitAt = currentTime-start
                        logical++ // the closing position update belongs to the next event window
                        f.fake.account.entity("position", f.position(100,0))
                        jsonBalance("""{"orderId":920}""")
                    }
                    val session = f.broker.openSession("100")
                    f.broker.confirmedFlatten("100",{true}) { e ->
                        val p = session.state.value.positions.single()
                        e.expectedSide = p.side
                        assertTrue(session.closePosition("mock-close",p.id).accepted)
                    }
                    assertEquals(2200L, exitAt, "Emergency close takes the first free start")
                    assertTrue(f.sent.isEmpty(), "Stale balance read must yield before dispatch")
                }
            }
            jobs.joinAll()
            f.settle()
            val line = meter.summary()
            fun stat(name: String) = Regex("balance$name=[0-9]+/[0-9]+/([0-9]+)").find(line)?.groupValues?.get(1)?.toInt() ?: 0
            assertEquals(f.sent.size,stat("Sent"))
            assertTrue(f.peak <= 4)
            assertTrue(f.sent.zipWithNext().all { (a,b) -> b.at-a.at >= 300 })
            assertEquals(0,f.active)
            val values = f.ids.joinToString(";") { id ->
                val s = f.state(id)
                if (case != "throttle") {
                    assertEquals(f.financial(id),f.storedValues(id))
                    assertEquals(-f.units(id)*1000000L, s.dailyPnl?.totalMicros)
                    assertTrue(s.balanceKnown && s.marginKnown && s.equityKnown)
                } else assertNull(s.dailyPnl)
                listOf(s.balanceMicros,s.equityMicros,s.marginMicros.takeIf { s.marginKnown },s.dailyPnl?.totalMicros,
                    s.dailyPnl?.realizedMicros,s.dailyPnl?.openMicros,s.dailyPnl?.tradingDay,s.drawdown?.roomMicros).joinToString(",")
            }
            val times = f.sent.joinToString(",") { (it.at-start).toString() }.ifEmpty { "-" }
            val counts = f.ids.joinToString(",") { id -> f.sent.count { it.id == id }.toString() }
            val joined = stat("CoalescedBeforeSend")+stat("CoalescedByRisk")
            println("MERGE $case $n $logical ${f.sent.size} ${stat("Admitted")} ${f.peak} $joined ${stat("StaleResponses")} ${ends.minOrNull()} ${ends.maxOrNull()} ${currentTime-start} $exitAt $counts $times $values")
            assertEquals(logical,stat("LogicalRequests"),case)
            assertEquals(f.sent.size,stat("ActualSent"))
            assertEquals(when(case) {
                "multi","different" -> 20
                "already","changed","sync","switch","reconnect","silent","partial","lateRisk" -> 2
                else -> 1
            },f.sent.size,case)
        } finally { f.stop() }
    }
}
