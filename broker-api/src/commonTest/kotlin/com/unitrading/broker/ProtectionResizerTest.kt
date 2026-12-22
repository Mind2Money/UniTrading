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
