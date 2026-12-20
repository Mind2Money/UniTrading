package com.unitrading.tradovate

import com.unitrading.broker.AccountSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class BalanceSafetyTest {
    private suspend fun TestScope.fixture(n: Int = 5, diagnostics: Boolean = true, block: suspend BalanceFixture.() -> Unit) {
        val f = BalanceFixture(this, n)
        if (diagnostics) ApiDiagnostics.install(ApiMeter({ currentTime }, backgroundScope) {})
        try { f.broker.connect(); f.settle(); f.clear(); f.block() }
        finally { f.stop() }
    }

    @Test fun sparseAndDeletedEventsUseTheOriginalOwner() = runTest {
        for (kind in listOf("position","cashBalance","fill")) fixture {
            val untouched = state(101)
            change(kind = kind); settle()
            val id = when (kind) { "fill" -> 100001; "position" -> 2100; else -> 1100 }
            fake.account.entity(kind, jsonBalance("""{"id":$id}""")); settle()
            deleted(kind, id.toLong()); settle()
            assertEquals(listOf(100L,100L,100L), sent.map { it.id }, kind)
            assertEquals(untouched, state(101))
            if (kind == "cashBalance") assertNull(state().dailyPnl?.tradingDay)
        }
    }

    @Test fun explicitTransfersRetireBothOwners() = runTest {
        for (kind in listOf("position", "cashBalance", "fill")) fixture {
            change(kind = kind); settle(); clear()
            val move = when (kind) {
                "position" -> """{"id":2100,"accountId":101}"""
                "cashBalance" -> """{"id":1100,"accountId":101}"""
                else -> """{"id":100001,"orderId":601}"""
            }
            fake.account.entity(kind, jsonBalance(move))
            runCurrent()
            assertNull(state().dailyPnl)
            assertNull(state(101).dailyPnl)
            assertNotNull(state(102).dailyPnl)
            settle()
            assertEquals(listOf(100L,101L), sent.map { it.id })
        }
    }

    @Test fun missingOrContradictoryOwnershipReconcilesOnlyTheAuthorizedSet() = runTest {
        fixture {
            for ((type, raw) in listOf(
                "fill" to """{"id":100,"contractId":101}""",
                "fill" to """{"id":102,"orderId":98432}""",
                "fill" to """{"id":103,"accountId":101,"orderId":600}""",
                "position" to """{"id":9998,"contractId":100}""",
                "cashBalance" to """{"amount":1200}"""
            )) {
                clear()
                fake.account.entity(type, jsonBalance(raw)); settle()
                assertEquals(ids, sent.map { it.id })
            }
            clear()
            deleted("fill", 76543); settle()
            assertEquals(ids, sent.map { it.id })
            assertContains(ApiDiagnostics.summary(), "balanceUnknownOwner=6/6/6")
        }
    }

    @Test fun foreignClosedAndDeletedAccountsAreNeverQueried() = runTest {
        fixture {
            fake.account.entity("position", position(888))
            fake.account.entity("cashBalance", jsonBalance("""{"id":6000,"accountId":999,"amount":10}"""))
            settle()
            assertTrue(sent.isEmpty())
            val old = broker.openSession("100")
            change()
            deleted("account", 100)
            fake.account.entity("account", jsonBalance("""{"id":101,"closed":true}"""))
            runCurrent()
            broker.refreshDailyPnl("100")
            broker.refreshDailyPnl("101")
            broker.refreshDailyPnl("999")
            settle()
            assertTrue(sent.isEmpty())
            assertNull(old.state.value.dailyPnl)
            assertFalse(old.state.value.marginKnown)
            assertContains(ApiDiagnostics.summary(), "balancePendingAccounts=0")
            fake.account.entity("account", jsonBalance("""{"id":101,"closed":false}""")); settle()
            assertEquals(listOf(101L), sent.map { it.id })
        }
    }

    @Test fun riskAndEventResponsesCanFinishInReverseOrder() = runTest {
        fixture {
            val gate = CompletableDeferred<Unit>()
            hook = { _, row -> if (sent.size == 1) gate.await(); row }
            change(); advanceTimeBy(2100); runCurrent()
            assertEquals(1, sent.size)
            versions[100] = 11
            broker.refreshDailyPnl("100")
            assertEquals(-111000000L, state().dailyPnl?.totalMicros)
            gate.complete(Unit); settle()
            assertEquals(2, sent.size)
            assertEquals(-111000000L, state().dailyPnl?.totalMicros)
            assertContains(ApiDiagnostics.summary(), "balanceStaleResponses=1/1/1")
        }
    }

    @Test fun aRiskReadOfBRemainsValidWhenAChangesAndUserSwitchesSessions() = runTest {
        fixture {
            val gate = CompletableDeferred<Unit>()
            hook = { id, row -> if (id == 101L) gate.await(); row }
            versions[101] = 9
            val risk = launch { broker.refreshDailyPnl("101") }
            advanceTimeBy(150)
            val first = broker.openSession("100")
            change()
            runCurrent()
            assertNull(first.state.value.dailyPnl)
            val second = broker.openSession("101")
            gate.complete(Unit); risk.join(); settle()
            assertEquals(-110000000L, second.state.value.dailyPnl?.totalMicros)
            assertEquals(listOf(101L,100L), sent.map { it.id })
            assertContains(ApiDiagnostics.summary(), "balanceStaleResponses=0/0/0")
        }
    }

    @Test fun queuedEventsDuringSuccessfulSyncDoNotAddAnEventRound() = runTest {
        fixture {
            val gate = CompletableDeferred<Unit>()
            beforeSync = { gate.await() }
            change(102); runCurrent()
            val sync = launch { broker.resynchronize() }
            runCurrent()
            change(101, "cashBalance"); change(103, "fill"); runCurrent()
            assertEquals(2, (field("queuedEvents") as List<*>).size)
            advanceTimeBy(2300)
            assertTrue(sent.isEmpty())
            gate.complete(Unit); sync.join(); settle()
            advanceTimeBy(2500)
            assertEquals(ids, sent.map { it.id })
            assertEquals(-102000000L, state(101).dailyPnl?.totalMicros)
            assertEquals(-104000000L, state(103).dailyPnl?.totalMicros)
            assertEquals(1, state(103).executions.size)
        }
    }

    @Test fun failedSyncAppliesQueuedChangesAndDoesNotKeepOldMoney() = runTest {
        fixture {
            val gate = CompletableDeferred<Unit>()
            beforeSync = { gate.await() }
            val original = fake.snapshot
            fake.snapshot = JsonObject(original - "positions")
            val sync = async { runCatching { broker.resynchronize() }.exceptionOrNull() }
            runCurrent()
            change(102); change(103, "cashBalance"); runCurrent()
            gate.complete(Unit)
            assertIs<TradovateRemoteException>(sync.await())
            assertNull(state(102).dailyPnl)
            assertNull(state(103).dailyPnl)
            assertFalse(state(103).marginKnown)
            assertEquals(1, state(102).positions.size)
            fake.snapshot = original
            settle()
            assertEquals(ids, sent.map { it.id })
            assertEquals(-103000000L, state(102).dailyPnl?.totalMicros)
            assertEquals(-104000000L, state(103).dailyPnl?.totalMicros)
        }
    }

    @Test fun resyncAndReconnectFenceOldRequestsAndOldSocketProps() = runTest {
        for (reconnect in listOf(false,true)) fixture {
            val socket = field("accountSocket")
            val gate = CompletableDeferred<Unit>()
            hook = { _, row -> if (sent.size == 1) gate.await(); row }
            finishStartup()
            val active = launch { broker.refreshDailyPnl("100") }
            advanceTimeBy(150)
            assertEquals(1, sent.size)
            versions[100] = 19
            if (reconnect) {
                replace(); advanceTimeBy(5000); runCurrent()
            } else broker.resynchronize()
            assertEquals(-119000000L, state().dailyPnl?.totalMicros)
            gate.complete(Unit); active.join()
            if (reconnect) {
                val method = broker.javaClass.declaredMethods.single { it.name == "accountEvent" }.apply { isAccessible = true }
                val frame = jsonBalance("""{"e":"props","d":{"entityType":"position","eventType":"Updated","entity":${position(100)}}}""")
                suspendCoroutineUninterceptedOrReturn<Unit> { continuation -> method.invoke(broker,frame,socket,continuation) }
                settle()
                assertTrue(state().positions.isEmpty())
            }
            assertEquals(-119000000L, state().dailyPnl?.totalMicros)
            assertEquals(n+1, sent.size)
        }
    }

    @Test fun queuedAndInFlightReadsRespectSubsequentRevocation() = runTest {
        fixture {
            ids.forEach { change(it) }
            advanceTimeBy(2010)
            val first = broker.openSession("100")
            deleted("account",100)
            deleted("account",101)
            settle()
            assertNull(first.state.value.dailyPnl)
            assertEquals(listOf(100L,102L,103L,104L), sent.map { it.id })
            assertContains(ApiDiagnostics.summary(), "balanceStaleResponses=1/1/1")
        }
    }

    @Test fun hotAlternatingAccountsMakeProgressAndEventuallyConverge() = runTest {
        for (interval in listOf(100L, 300L)) fixture(20) {
            repeat(120) { i ->
                change(100L+i%3, "cashBalance")
                advanceTimeBy(interval)
            }
            if (interval == 100L) {
                // Every 300 ms the same account changes again. The two later
                // members can be obsolete before their reserved start. Require
                // progress during the burst and verify every final snapshot below.
                assertEquals(5, sent.size)
                assertTrue(sent.zipWithNext().all { (a, b) -> b.at - a.at == 2_300L })
                assertEquals(setOf(100L, 101L, 102L), sent.map { it.id }.toSet())
            } else assertTrue(sent.size >= 12)
            settle()
            assertEquals(setOf(100L,101L,102L), sent.map { it.id }.toSet())
            for (id in ids) assertEquals(-units(id)*1000000L, state(id).dailyPnl?.totalMicros)
            assertTrue(peak <= 4)
        }
    }

    @Test fun eventOnWorkerCompletionStartsExactlyOneSuccessor() = runTest {
        fixture {
            change(); runCurrent()
            val job = field("balanceJob") as Job
            job.invokeOnCompletion {
                val frame = """a[{"e":"props","d":{"entityType":"position","eventType":"Updated","entity":${position(101)}}}]"""
                assertTrue(fake.account.queue.trySend(frame).isSuccess)
            }
            job.join(); runCurrent(); settle()
            assertEquals(listOf(100L,101L), sent.map { it.id })
            assertNull(field("balanceJob"))
        }
    }

    @Test fun alternateCurrencyNeverReplacesUsdTradingDay() = runTest {
        fixture {
            fake.account.entity("cashBalance", jsonBalance("""{"id":12,"accountId":100,"currencyId":2,"amount":9000,"tradeDate":{"year":2026,"month":12,"day":3},"timestamp":"2026-11-28T12:35:00Z"}"""))
            settle()
            assertEquals(listOf(100L), sent.map { it.id })
            assertEquals("2026-11-02", state().dailyPnl?.tradingDay)
            fake.account.entity("cashBalance", jsonBalance("""{"id":1100,"tradeDate":{"year":2026,"month":11,"day":3}}"""))
            settle()
            assertEquals("2026-11-03", state().dailyPnl?.tradingDay)
            assertEquals("2026-11-02", state(101).dailyPnl?.tradingDay)
        }
    }

    @Test fun changedOrderOwnershipWithARecordedFillRetiresBothAccounts() = runTest {
        fixture {
            change(kind = "fill"); settle(); clear()
            fake.account.entity("order", jsonBalance("""{"id":600,"accountId":102}"""))
            settle()
            assertEquals(listOf(100L,102L), sent.map { it.id })
            clear()
            fake.account.entity("order", jsonBalance("""{"id":600,"ordStatus":"Filled"}"""))
            settle()
            assertTrue(sent.isEmpty())
        }
    }

    @Test fun multipleExplicitAccountReferencesFallBackToAuthorizedAccounts() = runTest {
        fixture {
            fake.account.entity("position", JsonObject(position(100) + ("accountIds" to JsonArray(listOf(JsonPrimitive(100), JsonPrimitive(101))))))
            settle()
            assertEquals(ids, sent.map { it.id })
        }
    }

    @Test fun rollingOverIntoANewAuthorizationDropsTheRetiredAccount() = runTest {
        fixture {
            val old = broker.openSession("101")
            change(101); runCurrent()
            fake.snapshot = JsonObject(fake.snapshot + ("accounts" to JsonArray(fake.snapshot.array("accounts").filterNot { it.long("id") == 101L })))
            replace(); advanceTimeBy(5000); runCurrent(); settle()
            broker.refreshDailyPnl("101")
            assertEquals(ids.filterNot { it == 101L }, sent.map { it.id })
            assertNull(old.state.value.dailyPnl)
            assertFalse(old.state.value.marginKnown)
        }
    }

    @Test fun normalResultsAreIndependentOfDiagnostics() {
        val results = mutableListOf<Pair<List<BalanceFixture.Sent>, List<AccountSnapshot>>>()
        // Separate virtual clocks start at zero, so timestamps as well as amounts must match.
        for (enabled in listOf(false, true)) runTest {
            fixture(20, enabled) {
                repeat(100) { change(100L + it % 3, "cashBalance") }
                settle()
                assertEquals(listOf(100L,101L,102L), sent.map { it.id })
                results += sent.toList() to ids.map { state(it) }
                if (enabled) {
                    val summary = ApiDiagnostics.summary()
                    assertContains(summary, "balanceEventReceived=100/100/100")
                    assertContains(summary, "balanceInvalidatedAccounts=3/3/3")
                    assertContains(summary, "balanceSent.ACCOUNT_EVENT=3/3/3")
                }
            }
        }
        assertEquals(results.first(), results.last())
    }
}
