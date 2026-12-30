package com.unitrading.broker

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ProtectionResizerTest {
    private fun state(account: String, net: Long, remaining: Long = 5): AccountSnapshot {
        val id = "$account:200"
        val p = Position(id,"ES",Side.BUY,100*net,5000,1,marginMicros=0)
        val stop = PendingOrder("s-$account",OrderRequest("ES",Side.SELL,OrderKind.STOP,100*remaining,4950),
            1,role=OrderRole.STOP_LOSS,positionId=id)
        return AccountSnapshot(account,0,positions=listOf(p),orders=listOf(stop))
    }

    @Test fun lateCopyRepairStopsAtTheLastGateOnPauseOrReplacement() = runTest {
        for (mode in listOf("pause", "price", "extra", "position", "ambiguous", "undersized")) {
            var frame = state("a", 2, if (mode == "undersized") 1 else 5)
            val p = frame.positions.single()
            val sl = frame.orders.single()
            if (mode == "ambiguous") frame = frame.copy(orders = listOf(sl, sl.copy(id = "second")))
            var allowed = true
            val worker = ProtectionResizer(backgroundScope, Mutex(), { frame }, { true }, { _, _ -> true },
                { fail("unexpected write for $mode") }, { _, _ -> })
            val scheduled = worker.shrinkCopy("a", p, CopyWriteFence { allowed }) { true }
            assertEquals(mode != "ambiguous" && mode != "undersized", scheduled)
            when (mode) {
                "pause" -> allowed = false
                "price" -> frame = frame.copy(orders = listOf(sl.copy(request = sl.request.copy(entryPrice = 4940))))
                "extra" -> frame = frame.copy(orders = listOf(sl, sl.copy(id = "entry", role = OrderRole.ENTRY)))
                "position" -> frame = state("a", 3)
            }
            advanceTimeBy(500)
            runCurrent()
        }
    }

    @Test fun lateCopyRepairUsesRemainingQuantityAndStopFirst() = runTest {
        var frame = state("a", 2)
        val p = frame.positions.single()
        val sl = frame.orders.single()
        val tp = sl.copy(id = "tp", role = OrderRole.TAKE_PROFIT, filledLotsHundredths = 100,
            request = sl.request.copy(kind = OrderKind.LIMIT, entryPrice = 5100))
        frame = frame.copy(orders = listOf(tp, sl))
        val sent = mutableListOf<Pair<String, Long>>()
        val worker = ProtectionResizer(backgroundScope, Mutex(), { frame }, { false }, { _, _ -> true }, { edit ->
            assertNotNull(currentCoroutineContext()[CopyOrderOrigin.Key])
            sent += edit.order.id to edit.total
            frame = frame.copy(orders = frame.orders.map {
                if (it == edit.order) it.copy(request = it.request.copy(lotsHundredths = edit.total * 100)) else it
            })
            TradeResult(true, "ok")
        }, { _, note -> fail(note) })
        assertTrue(worker.shrinkCopy("a", p, CopyWriteFence { true }) { true })
        assertFalse(worker.shrinkCopy("a", p, CopyWriteFence { true }) { true })
        advanceTimeBy(1500)
        runCurrent()
        assertEquals(listOf("s-a" to 2L, "tp" to 3L), sent)
        assertFalse(worker.shrinkCopy("a", p, CopyWriteFence { true }) { true })
    }

    @Test fun acknowledgedResizeOnlyRelaxesTheBarrierForItsOwnClose() {
        val frame = state("a", 2)
        val p = frame.positions.single()
        val exit = CopyLiquidation("a", p, frame.orders)
        fun gate(account: String, leg: String? = null) = CopyReadiness(true,
            listOf(CopyReadiness.Wait("a/command", account, leg)))
        assertTrue(gate("a", "s-a").allows("a", exit))
        assertTrue(gate("a").allows("b"))
        assertFalse(gate("a").allows("a", exit))
        assertFalse(gate("a", "other").allows("a", exit))
        assertFalse(gate("a", "s-a").allows("a"))
        assertFalse(gate("", "s-a").allows("a", exit))
        assertFalse(gate("a", "s-a").copy(available = false).allows("a", exit))
    }

    @Test fun concurrentAccountsAndSupersededWrites() = runTest {
        val accounts = mutableMapOf<String,AccountSnapshot>()
        val sent = mutableListOf<Pair<String,Long>>()
        lateinit var worker: ProtectionResizer
        var occupied = false
        worker = ProtectionResizer(backgroundScope,Mutex(),accounts::get,{ !occupied },{ _,_ -> true },{ edit ->
            delay(75)
            if (worker.valid(edit)) {
                sent += edit.account to edit.total
                occupied = true
                backgroundScope.launch {
                    delay(300)
                    accounts[edit.account] = state(edit.account,edit.total,edit.total)
                    occupied = false
                }
                TradeResult(true,"ack")
            } else TradeResult(false,"superseded")
        },{ _,note -> fail(note) })
        fun update(account: String, n: Long) {
            val after = state(account,n)
            val before = accounts.put(account,after) ?: state(account,5)
            worker.changed(before,after,"$account:200")
        }
        update("a",4); update("b",2)
        advanceTimeBy(225)
        update("a",3)
        advanceTimeBy(2500)
        assertEquals(listOf("b" to 2L,"a" to 3L),sent)
    }

    @Test fun noReplayOrBlindRetryAndNoIncreasingAnUndersizedStop() = runTest {
        val sent = mutableListOf<ProtectionShrink>()
        val notices = mutableListOf<String>()
        var current = state("a",5)
        val worker = ProtectionResizer(backgroundScope,Mutex(),{ current },{ true },{ _,_ -> true },
            { sent += it; TradeResult(false,"unknown",outcome=CommandOutcome.UNKNOWN) },{ _,text -> notices += text })
        fun push(after: AccountSnapshot) {
            val before = current
            current = after
            worker.changed(before,after,"a:200")
        }
        push(state("a",4)); worker.reset()
        advanceTimeBy(1000)
        push(state("a",6,2)); push(state("a",4,2))
        advanceTimeBy(1000)
        push(state("a",5)); push(state("a",3))
        advanceTimeBy(1000)
        repeat(20) { push(current) }
        advanceTimeBy(15000)
        assertEquals(3L,sent.single().total)
        assertEquals(1,notices.size)
    }

    @Test fun ambiguousOrReplacedOrdersAreNotTouched() = runTest {
        val before = state("a",5)
        val leg = before.orders.single()
        val two = listOf(leg,leg.copy(id="s2"))
        var after = state("a",3).copy(orders=two)
        var warnings = 0
        val worker = ProtectionResizer(backgroundScope,Mutex(),{ after },{ true },{ _,_ -> true },
            { fail("unexpected write") },{ _,_ -> warnings++ })
        worker.changed(before.copy(orders=two),after,"a:200")
        after = after.copy(orders=listOf(leg.copy(id="replacement")))
        worker.changed(before,after,"a:200")
        advanceTimeBy(11000)
        assertEquals(2,warnings)
    }
}
