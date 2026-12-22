package com.unitrading.tradovate

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class IncrementalFeeBenchmarkTest {
    @Test fun bothModes() = runTest(timeout = 15.minutes) {
        for (batch in listOf(true, false)) {
            for (size in listOf(100, 500, 1000)) scenario(batch, size)
            for (kind in listOf("flightNew", "flightOther", "late")) scenario(batch, 100, kind)
            scenario(batch, 500, "trusted")
        }
    }

    private suspend fun TestScope.scenario(batch: Boolean, n: Int, other: String? = null) {
        ApiDiagnostics.install(ApiMeter({ currentTime }, backgroundScope) {})
        val f = FeeFixture(this, n, multi = n == 100, verifiedHost = if (batch) TradovateEnvironment.DEMO.host else null)
        val values = (1L..n.toLong()).associateWith { f.expectedFee(it) }.toMutableMap()
        fun row(id: Long): JsonObject {
            val micros = values.getValue(id) - 600000L
            val raw = JsonObject(f.row(id) + mapOf("id" to JsonPrimitive(if (batch) id else 10000 + id),
                "commission" to Json.parseToJsonElement("0.$micros")))
            return if (other == "trusted") JsonObject(raw + ("timestamp" to JsonPrimitive(1770000000000L + micros))) else raw
        }
        val gate = CompletableDeferred<Unit>()
        var paused = false
        var missing = other == "late"
        f.respond = { ids ->
            val result = JsonArray(ids.reversed().filterNot { missing && it == 1L }.map(::row))
            if (paused) gate.await()
            result
        }
        suspend fun push(id: Long, full: Boolean = false, change: Boolean = true) {
            if (change) values[id] = values.getValue(id) + 1L
            val raw = row(id)
            val payload = if (full) raw else JsonObject(raw.filterKeys { it == "id" || it == "commission" })
            f.fake.account.entity("fillFee", payload)
        }
        suspend fun add() {
            val id = n + 1L
            values[id] = f.expectedFee(id)
            fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
            f.fake.account.entity("order", obj("""{"id":$id,"accountId":100,"contractId":200,"ordStatus":"Filled"}"""))
            f.fake.account.entity("fill", obj("""{"id":$id,"orderId":$id,"contractId":200,"qty":1,"price":5500,"active":true,"action":"Buy","timestamp":"2026-10-28T10:00:01Z"}"""))
            // A valid pair reference whose other leg is not available yet.
            f.fake.account.entity("fillPair", obj("""{"id":$id,"positionId":90,"buyFillId":$id,"sellFillId":${id+1},"qty":1,"buyPrice":5500,"sellPrice":5501,"active":true}"""))
        }
        suspend fun step(label: String, action: suspend () -> Unit) {
            suspend fun counts(): List<Long> {
                val report = ApiDiagnostics.summary()
                return listOf("WsApplied", "Invalidated", "BatchRequests", "SingleRequests").map {
                    report.substringAfter("fee$it=").substringBefore(' ').substringBefore('\n').substringAfterLast('/').toLong()
                }
            }
            val before = counts()
            f.sent.clear()
            val start = currentTime
            action()
            f.settle()
            assertEquals(values, f.fees(), label)
            for (account in listOf(100, 101)) {
                val trades = f.broker.openSession(account.toString()).state.value.trades
                val expectedIds = (1..n/2).filter { (if (n == 100 && it % 2 == 0) 101 else 100) == account }
                assertEquals(expectedIds.map { "pair-$it" }.toSet(), trades.map { it.id }.toSet())
                assertEquals(expectedIds.size, trades.size)
                for (trade in trades) {
                    val sell = trade.id.substringAfter('-').toLong() * 2
                    val fee = values.getValue(sell-1) + values.getValue(sell)
                    assertEquals(fee, trade.feesMicros)
                    assertEquals(5_000_000L, trade.grossPnlMicros)
                    assertEquals(5_000_000L - fee, trade.netPnlMicros)
                }
                println("AMOUNT $batch $label $account ${trades.size} ${trades.sumOf { it.feesMicros!! }} ${trades.sumOf { it.netPnlMicros!! }}")
            }
            assertTrue(f.sent.all { it.path.startsWith(if (batch) "fillFee/items?" else "fillFee/deps?") })
            val expectedSends = when (label) {
                "one", "complete", "add" -> 1
                "ten" -> if (batch) 1 else 10
                "same", "trusted", "trusted100" -> 0
                "different" -> if (batch) 2 else 100
                "flightNew", "flightOther" -> 2
                "late" -> if (batch) 1 else n // no record ID mapping for a missing deps response
                else -> if (batch) (n + FILL_FEE_BATCH_SIZE - 1) / FILL_FEE_BATCH_SIZE else n
            }
            assertEquals(expectedSends, f.sent.size, label)
            assertEquals(f.sent.flatMap { it.ids }.distinct(), f.sent.flatMap { it.ids }, label)
            val delta = counts().zip(before) { a, b -> a - b }
            assertEquals(f.sent.size.toLong(), delta[2] + delta[3])
            if (label == "trusted" || label == "trusted100") assertEquals(if (label == "trusted") 1L else 100L, delta[0])
            println("COUNTS $batch $label ${delta[0]} ${delta[1]}")
            println("MEASURE $batch $label ${f.sent.size} ${currentTime-start} ${values.size}")
        }
        try {
            if (other == null) {
                step("load$n") { f.connect() }
                if (n == 500) {
                    step("one") { push(1) }
                    step("ten") { for (id in 11L..20L) push(id) }
                    step("same") { repeat(100) { push(1, full = true, change = false) } }
                    step("different") { for (id in 51L..150L) push(id, full = true) }
                    step("complete") { push(201, full = true) }
                    step("reconnect") { f.replaceSockets(); advanceTimeBy(3000) }
                    step("resync") { f.broker.resynchronize() }
                    step("add") { add() }
                }
            } else {
                f.connect(); f.settle()
                if (other == "trusted") {
                    step("trusted") { push(1, full = true) }
                    step("trusted100") { for (id in 2L..101L) push(id, full = true) }
                } else if (missing) {
                    assertNull(f.fees()[1])
                    step(other) { missing = false; push(1, full = true, change = false) }
                } else step(other) {
                    paused = true
                    push(1)
                    advanceTimeBy(500)
                    assertEquals(1, f.sent.size)
                    if (other == "flightNew") add() else push(98)
                    runCurrent()
                    gate.complete(Unit)
                }
            }
        } finally { gate.complete(Unit); f.stop(); ApiDiagnostics.disable() }
    }
}
