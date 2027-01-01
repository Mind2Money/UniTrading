package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class FundedNextBrokerTest {
    private class Disk : FundedNextStore {
        val files = mutableMapOf<String,String>()
        var reads = 0
        var writes = 0
        var readGate: CompletableDeferred<Unit>? = null
        var writeGate: CompletableDeferred<Unit>? = null
        override suspend fun read(key: String): String? {
            reads++
            val value = files[key]
            readGate?.await()
            return value
        }
        override suspend fun write(key: String, value: String) {
            writes++
            writeGate?.await()
            files[key] = value
        }
    }

    private val identity = quotaRow("""{"userId":42,"organizationName":"FundedNext"}""")
    private val symbols = listOf("MES" to "5", "NQ" to "20", "MNQ" to "2", "ES" to "50", "CL" to "1000", "MCL" to "100")
    private fun TestScope.login(disk: Disk, accounts: Int = 1, me: suspend () -> JsonObject = { identity }) =
        QuotaWire(this, denied = true, accounts = accounts, products = symbols, store = disk, me = me).apply {
            if (accounts > 2) fake.snapshot = JsonObject(fake.snapshot + ("accounts" to JsonArray((0 until accounts).map {
                quotaRow("""{"id":${100+it},"name":"Demo account $it","userId":42}""")
            })))
            cap(50)
        }

    private fun QuotaWire.cap(size: Int, reason: String = "MaxTotalPosLimitReached") {
        fake.capacityCheck = {
            val qty = it.getValue("orders").jsonArray.single().jsonObject.long("orderQty")!!
            quotaRow("""{"rejectReason":"${if (qty <= size) "Success" else reason}"}""")
        }
    }

    private suspend fun QuotaWire.learn(size: Int = 50, symbol: String = "MESZ6", reason: String = "MaxTotalPosLimitReached") {
        cap(size, reason)
        val proof = account.orderCapacity(input.copy(symbol = symbol), size * 100L)
        assertEquals(size * 100L, proof.maximumLotsHundredths, proof.message)
        tick()
    }

    private suspend fun QuotaWire.local(size: Long, symbol: String = "MESZ6") {
        val request = input.copy(symbol = symbol)
        val reference = checks.reference(request).first()
        assertEquals("FUNDEDNEXT_LOCAL", reference.status, reference.message)
        assertEquals(size, reference.remainingNative)
        assertNull(checks.preflight(request, null))
        assertNull(checks.firstDeniedCheck(request, null))
    }

    private fun QuotaWire.hold(contract: Int, size: Int) {
        fake.snapshot = JsonObject(fake.snapshot + ("positions" to JsonArray(listOf(quotaRow(
            """{"id":901,"accountId":100,"contractId":$contract,"netPos":$size,"netPrice":5500}""")))))
    }

    @Test fun authenticatedOrganizationOnly() = runTest {
        for (wrong in listOf("""{"userId":42,"organizationName":"NotFundedNext"}""",
            """{"userId":43,"organizationName":"FundedNext"}""", """{"organizationName":"FundedNext"}""",
            """{"userId":42,"organizationName":"FundedNext","errorText":"denied"}""",
            """{"userId":42,"name":"FundedNext"}""")) {
            val disk = Disk()
            with(login(disk) { quotaRow(wrong) }) {
                try {
                    load()
                    assertFalse(checks.reference(input).first().status.startsWith("FUNDEDNEXT"))
                    assertEquals(0, disk.reads)
                    assertEquals(1, paths.count { it == "auth/me" })
                } finally { broker.disconnect() }
            }
        }
    }

    @Test fun independentAccountsTwoGroupsWarmRestartAndNoSyntheticProof() = runTest {
        val disk = Disk()
        with(login(disk, 6)) {
            try {
                load()
                learn()
                local(50, "MNQZ6")
                assertEquals("FUNDEDNEXT_COLD", checks.reference(input.copy(symbol = "NQZ6")).first().status)
                learn(5, "NQZ6")
                local(5, "ESZ6")
                assertEquals("FUNDEDNEXT_COLD", checks.reference(input.copy(symbol = "MCLZ6")).first().status)
                learn(12, "MCLZ6")
                assertEquals("FUNDEDNEXT_COLD", checks.reference(input.copy(symbol = "CLZ6")).first().status)
                val b = broker.openSession("101")
                assertEquals("FUNDEDNEXT_COLD", b.quantityChecks!!.reference(input).first().status)
                cap(30)
                assertEquals(3000, b.orderCapacity(input, 3000).maximumLotsHundredths)
                tick()
                assertEquals(6, disk.reads)
                assertEquals(2, disk.files.size)
                assertTrue(disk.files.values.none { "Demo account" in it || "token" in it })
            } finally { broker.disconnect() }
        }
        with(login(disk, 6)) {
            try {
                load()
                repeat(100) { local(50, "MNQZ6"); local(5, "ESZ6"); local(12, "MCLZ6") }
                assertEquals(30, broker.openSession("101").quantityChecks!!.reference(input).first().remainingNative)
                assertNull(checks.cachedMaximum(input))
                assertEquals(0, checks.remainingMs(input, OrderCapacity(5000)))
                assertEquals(0, sends)
                learn()
                assertEquals(2, sends)
            } finally { broker.disconnect() }
        }
    }

    @Test fun parallelScreensJoinByGroupAfterFirstBoundary() = runTest {
        with(login(Disk())) {
            try {
                load()
                val a = async { checks.preflight(input, 5000) }
                val b = async { checks.preflight(input.copy(symbol = "MNQZ6"), 5000) }
                assertEquals(5000, a.await()?.maximumLotsHundredths)
                assertNull(b.await()?.maximumLotsHundredths)
                local(50, "MNQZ6")
                assertEquals(2, sends)
            } finally { broker.disconnect() }
        }
    }

    @Test fun holdingAnySymbolNeverCreatesOrOverwritesFlatLimit() = runTest {
        for (other in listOf(200,201,204)) {
            val disk = Disk()
            with(login(disk)) {
                try {
                    hold(other, 2)
                    load()
                    assertTrue(account.state.value.positions.isNotEmpty())
                    learn(17)
                    assertEquals(0, disk.writes)
                } finally { broker.disconnect() }
            }
            with(login(disk)) {
                try { load(); learn() } finally { broker.disconnect() }
            }
            val before = disk.files.toMap()
            with(login(disk)) {
                try {
                    hold(other, 2)
                    load()
                    if (other != 204) local(if (other == 201) 30 else 48)
                    learn(17)
                    assertEquals(1, disk.writes)
                    assertEquals(before, disk.files)
                } finally { broker.disconnect() }
            }
            with(login(disk)) {
                try { load(); local(50); assertEquals(0, sends) } finally { broker.disconnect() }
            }
        }
    }

    @Test fun positionRoundTripDuringSearchCannotBecomeFlatEvidence() = runTest {
        val disk = Disk()
        with(login(disk)) {
            try {
                load()
                val pending = async { account.orderCapacity(input, 5000) }
                tick(450)
                assertEquals(1, sends)
                for (n in listOf(2,0)) push("position",
                    """{"id":901,"contractId":201,"netPos":$n,"accountId":100,"netPrice":5500}""")
                assertNull(pending.await().maximumLotsHundredths)
                assertEquals(0, disk.writes)
            } finally { broker.disconnect() }
        }
    }

    @Test fun workingEntriesDeductOnceAndDoNotTrain() = runTest {
        val disk = Disk()
        with(login(disk)) {
            try {
                load()
                learn()
                push("orderVersion","""{"id":888,"orderId":777,"orderType":"Limit","orderQty":7,"price":5000}""")
                push("order","""{"id":777,"contractId":202,"accountId":100,"action":"Buy","ordStatus":"Working"}""")
                local(43)
                learn(43)
                assertEquals(1, disk.writes)
                push("order","""{"id":777,"contractId":202,"accountId":100,"action":"Buy","ordStatus":"Canceled"}""")
                local(50)
            } finally { broker.disconnect() }
        }
    }

    @Test fun onlyPositionBoundariesAreReusable() = runTest {
        val disk = Disk()
        with(login(disk)) {
            try {
                load()
                learn(12, reason = "NotEnoughLiquidity")
                learn(8, reason = "MaxOrderQtyLimitReached")
                assertEquals(0, disk.writes)
                learn(6, reason = "MaxPosLimitReached")
                local(6)
                assertEquals("FUNDEDNEXT_COLD", checks.reference(input.copy(symbol = "MNQZ6")).first().status)
                push("executionReport","""{"id":900,"accountId":100,"rejectReason":"MaxTotalPosLimitReached"}""")
                assertEquals("FUNDEDNEXT_COLD", checks.reference(input).first().status)
                assertEquals(2, disk.writes)
            } finally { broker.disconnect() }
        }
    }

    @Test fun slowDiskCannotBlockAnEntry() = runTest {
        for (reading in listOf(true, false)) {
            val disk = Disk()
            val gate = CompletableDeferred<Unit>()
            if (reading) disk.readGate = gate else disk.writeGate = gate
            with(login(disk)) {
                try {
                    load()
                    allowMockTrade = true
                    broker.watch("MESZ6", Timeframe.M5)
                    tick(600)
                    if (reading) {
                        assertEquals("FUNDEDNEXT_PENDING", checks.reference(input).first().status)
                        assertNull(checks.preflight(input,null))
                    } else learn()
                    tick(400)
                    fake.market.quote(time = 1798589000000 + currentTime)
                    tick()
                    val before = currentTime
                    val result = account.placeOrder("during-storage",input)
                    assertTrue(result.accepted, result.message)
                    assertEquals(before, currentTime)
                    assertFalse(gate.isCompleted)
                    assertEquals("FUNDEDNEXT_PENDING", checks.reference(input).first().status)
                } finally { gate.complete(Unit); broker.disconnect() }
            }
        }
    }

    @Test fun slowRestoreDoesNotDelayFlattenCancelOrEitherProtectiveEdit() = runTest {
        for (action in listOf("close","cancel","stop","target")) {
            val disk = Disk()
            val gate = CompletableDeferred<Unit>()
            disk.readGate = gate
            with(login(disk)) {
                try {
                    if (action != "cancel") hold(200,1)
                    load()
                    allowMockTrade = true
                    broker.watch("MESZ6",Timeframe.M5)
                    tick(600)
                    if (action != "close") {
                        val ids = if (action == "cancel") listOf(702) else listOf(701,702)
                        for (id in ids) {
                            val link = if (action == "cancel") "" else ""","parentId":700,"ocoId":${1403-id}"""
                            val detail = if (id == 701) """"orderType":"Stop","stopPrice":5490"""
                                else """"orderType":"Limit","price":5510"""
                            push("order","""{"id":$id,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working"$link}""")
                            push("orderVersion","""{"id":${1000+id},"orderId":$id,"orderQty":1,$detail}""")
                        }
                    }
                    tick(400)
                    fake.market.quote(time = 1798589000000 + currentTime)
                    tick()
                    assertEquals("FUNDEDNEXT_PENDING", checks.reference(input).first().status)
                    assertTrue(disk.reads > 0)
                    val p = account.state.value.positions.singleOrNull()
                    val before = currentTime
                    val result = when (action) {
                        "close" -> account.closePosition(action, p!!.id)
                        "cancel" -> account.cancelOrder(action, "702")
                        "stop" -> account.modifyProtection(action, p!!.id, p.version, 5_491_000_000, p.takeProfit)
                        else -> account.modifyProtection(action, p!!.id, p.version, p.stopLoss, 5_512_000_000)
                    }
                    assertTrue(result.accepted, "$action ${result.message}")
                    assertEquals(before, currentTime, action)
                    assertFalse(gate.isCompleted)
                    assertEquals(0,sends)
                    assertEquals(1,paths.count { it.startsWith("order/") })
                } finally { gate.complete(Unit); broker.disconnect() }
            }
        }
    }

    @Test fun planChangeAndManualContradictionRetireOnlyTheCorrectAccount() = runTest {
        val disk = Disk()
        with(login(disk,6)) {
            try {
                load()
                learn()
                val second = broker.openSession("101")
                assertEquals(5000, second.orderCapacity(input,5000).maximumLotsHundredths)
                push("account","""{"id":100,"phase":"funded"}""")
                tick(1000)
                // The earlier batch 403 still imposes its read cooldown. An account
                // reset must not turn it into a new automatic permission or reopen other IDs.
                val reset = checks.reference(input).first()
                assertEquals("COOLDOWN", reset.status)
                assertNull(reset.remainingNative)
                assertEquals(50, second.quantityChecks!!.reference(input).first().remainingNative)
                assertEquals(1, paths.count { it == "$LIMITS/ldeps" })
            } finally { broker.disconnect() }
        }
        with(login(disk,6)) {
            try {
                load()
                val second = broker.openSession("101")
                assertEquals("FUNDEDNEXT_COLD", checks.reference(input).first().status)
                learn()
                learn(8, reason = "MaxOrderQtyLimitReached")
                assertEquals("FUNDEDNEXT_COLD", checks.reference(input).first().status)
                assertEquals(50, second.quantityChecks!!.reference(input).first().remainingNative)
            } finally { broker.disconnect() }
        }
    }

    @Test fun staleReadCannotResurrectRejectedLimit() = runTest {
        val disk = Disk()
        with(login(disk)) {
            try { load(); learn() } finally { broker.disconnect() }
        }
        disk.readGate = CompletableDeferred()
        with(login(disk)) {
            try {
                load()
                assertEquals("FUNDEDNEXT_PENDING", checks.reference(input).first().status)
                push("executionReport","""{"id":899,"accountId":100,"rejectReason":"MaxPosLimitReached"}""")
                disk.readGate!!.complete(Unit)
                tick()
                assertEquals("FUNDEDNEXT_COLD", checks.reference(input).first().status)
            } finally { broker.disconnect() }
        }
        with(login(disk)) {
            try {
                load()
                assertEquals("FUNDEDNEXT_COLD", checks.reference(input).first().status)
            } finally { broker.disconnect() }
        }
    }

    @Test fun remoteExposureNotYetVisibleLocallyVetoesPersistence() = runTest {
        val disk = Disk()
        with(login(disk)) {
            try {
                load()
                fake.capacityCheck = {
                    val qty = it.getValue("orders").jsonArray.single().jsonObject.long("orderQty")!!
                    quotaRow("""{"rejectReason":"${if (qty <= 30) "Success" else "MaxTotalPosLimitReached"}","details":{"beforeNetPos":0,"beforeInitialMarginReq":2000}}""")
                }
                assertEquals(3000, account.orderCapacity(input,3000).maximumLotsHundredths)
                tick()
                assertEquals(0,disk.writes)
            } finally { broker.disconnect() }
        }
    }

    @Test fun quantityEditsReuseOnlyTheCurrentAccountAndBookRevision() {
        val slot = FundedNextLimits.Slot("test","test")
        var scans = 0L
        repeat(1_000) {
            assertEquals(1, slot.projection(3,8,200,Side.BUY) { ++scans })
        }
        assertEquals(2, slot.projection(3,8,200,Side.SELL) { ++scans })
        assertEquals(3, slot.projection(3,8,201,Side.BUY) { ++scans })
        assertEquals(4, slot.projection(3,9,200,Side.BUY) { ++scans })
        assertEquals(5, slot.projection(4,9,200,Side.BUY) { ++scans })
        assertTrue(slot.values.isEmpty())
    }
}
