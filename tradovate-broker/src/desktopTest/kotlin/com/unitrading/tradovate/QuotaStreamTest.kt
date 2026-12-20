package com.unitrading.tradovate

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/** Coherent counterpart to the deliberately unmatched position burst in QuotaTrafficTest. */
@OptIn(ExperimentalCoroutinesApi::class)
class QuotaStreamTest {
    @Test fun oneThousandReconciledFillsAndWorkingSizeChanges() = runTest {
        with(QuotaWire(this)) {
            try {
                shared(220)
                load()
                val start = counts()
                push("order","""{"id":700,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working"}""")
                suspend fun amend(n: Int) {
                    push("orderVersion","""{"id":${2000+n},"orderId":700,"orderType":"Limit","price":5500,"orderQty":${1001+n}}""")
                }
                suspend fun observe(expected: Long?) {
                    val r = checks.reference(input).first()
                    if (r.explicitDenial) checks.firstDeniedCheck(input,700)
                    assertEquals(expected,r.remainingNative,r.message)
                }
                amend(0)
                for (n in 1..1000) {
                    val p = """{"id":801,"accountId":100,"contractId":200,"netPos":$n,"netPrice":5500}"""
                    val f = """{"id":${4000+n},"orderId":700,"contractId":200,"action":"Buy","qty":1,"price":5500,"active":true}"""
                    if (n%2==0) push("position",p) else push("fill",f)
                    observe(null)
                    if (n%2==0) push("fill",f) else push("position",p)
                    observe(1200L-n)
                    amend(n)
                    observe(1199L-n)
                }
                tick(2400)
                log("reconciled",start)
                assertEquals(100000L,account.state.value.positions.single().lotsHundredths)
                assertEquals(100000L,account.state.value.orders.single().filledLotsHundredths)
                assertEquals(200100L,account.state.value.orders.single().request.lotsHundredths)
                observe(199)
                assertEquals(0,sends)
            } finally { broker.disconnect() }
        }
    }
}
