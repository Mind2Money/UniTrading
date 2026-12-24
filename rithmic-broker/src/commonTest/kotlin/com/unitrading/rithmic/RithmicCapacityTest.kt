package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

/** Cross-module ticket tests can use the same simulated protocol without exposing wire internals. */
class RmsTicketFixture(scope: CoroutineScope, ratios: RithmicRatioStore? = null) {
    private val server = FakeRithmicServer().apply {
        knownSymbols["MNQZ6"] = "CME"
        knownSymbols["NQZ6"] = "CME"
        accounts = listOf("ACC1", "ACC2")
        maxOrderQuantity = 40
        accountBuyLimit = 2
        accountSellLimit = 2
        productSides = mapOf("MNQ" to (20 to 20), "NQ" to (2 to 2))
        productMaxOrder = mapOf("MNQ" to 20, "NQ" to 2)
    }
    val broker = RithmicBroker(RithmicCredentials(RithmicEnvironment.TEST, FAKE_GATEWAY,
        RithmicEnvironment.TEST.defaultSystemName, "test", "test"), server,
        CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job])), { FAKE_TIME }, ratioStore = ratios)
    fun setSingleOrderCap(lots: Long) { server.maxOrderQuantity = lots }
    val accountRequests get() = server.requests(Rt.REQUEST_ACCOUNT_RMS_INFO).size
    val productRequests get() = server.requests(Rt.REQUEST_PRODUCT_RMS_INFO).size
    val orders get() = server.requests(Rt.REQUEST_NEW_ORDER).size + server.requests(Rt.REQUEST_BRACKET_ORDER).size
}

@OptIn(ExperimentalCoroutinesApi::class)
class RithmicCapacityTest {
    private fun request(symbol: String, side: Side = Side.BUY, lots: Long = 1) =
        OrderRequest(symbol, side, OrderKind.MARKET, lots * 100)
    private fun position(symbol: String, size: Long, side: Side = Side.BUY) =
        Position(symbol, symbol, side, size * 100, 100, 1, marginMicros = 0)
    private fun entry(symbol: String, size: Long, side: Side = Side.BUY, filled: Long = 0) =
        PendingOrder("order", request(symbol, side, size), 0, 1, filledLotsHundredths = filled * 100)
    private fun RmsBook.lots(symbol: String = "MNQZ6", side: Side = Side.BUY, snapshot: AccountSnapshot = AccountSnapshot("A", 0),
        modifying: Boolean = false) = capacity(snapshot, request(symbol, side), { rmsRoot(null, it) }, modifying).maximumLotsHundredths?.div(100)
    private fun product(buy: Long?, sell: Long? = buy, cap: Long? = null) = ProductRms(RmsLimits(cap, buy, sell))
    private val two = RmsBook(RmsLimits(40, 2, 2), mapOf("NQ" to product(2), "MNQ" to product(20),
        "ES" to product(2), "MES" to product(20)))

    @Test fun allMicroFamiliesRequireEvidenceAndKeepNativeLimits() {
        val micros = "MNQ MES MYM M2K MCL MNG MGC SIL MHG PLM PAM M6E M6A M6B MJY MCD MSF MIR MBT MET MSL MXP MZC MZW MZS MZL MZM MTN MWN 2YY 5YY 10Y 30Y".split(" ")
        val controls = "ES NQ RTY NKD YM 6A 6B 6C 6E 6J 6S 6N CL QM QG NG PL GC SI HG HE LE ZS ZC ZL ZM ZW MX XYZ".split(" ")
        val book = RmsBook(RmsLimits(80, 2, 4), micros.associateWith { product(20, 40) } +
            controls.associateWith { product(2, 4) })
        for (code in micros) {
            assertEquals(20, book.lots(code + "Z6"), code)
            assertEquals(40, book.lots(code + "H27", Side.SELL), code)
            assertEquals(2, book.copy(products = emptyMap()).lots(code + "Z6"), code)
            assertEquals(2, book.copy(account = RmsLimits(2, 2, 4), manual = 10).lots(code + "H7"), code)
        }
        for (code in controls) {
            assertEquals(2, book.lots(code + "Z6"), code)
            assertEquals(4, book.copy(manual = 10).lots(code + "H27", Side.SELL), code)
        }
        assertEquals("MNQ", rmsRoot(" mnq ", "NQH7"))
        assertEquals("SIL", rmsRoot(null, "@sil"))
        assertEquals("M2K", rmsRoot(null, "m2ku27"))
    }

    @Test fun noGuessFromSingleOrderCeilingOrContradictoryPeer() {
        assertEquals(2, RmsBook(RmsLimits(2), mapOf("MNQ" to product(20)), manual = 10).lots())
        assertEquals(2, RmsBook(RmsLimits(null, 2), mapOf("MNQ" to product(null, null, 20))).lots())
        assertEquals(2, two.copy(products = two.products + ("NQ" to product(4))).lots())
        assertEquals(2, two.copy(products = mapOf("MNQ" to product(17))).lots())
        assertEquals(10, two.copy(products = mapOf("MNQ" to product(10))).lots())
        assertEquals(8, two.copy(manual = 4).lots())
        assertEquals(3, two.copy(manual = 10, products = mapOf("MNQ" to product(20, 20, 3))).lots())
        assertEquals(0, two.copy(account = RmsLimits(5, 0, 2)).lots())
        assertEquals(0, two.copy(products = mapOf("MNQ" to product(0, 20))).lots())
        assertNull(RmsBook().lots())
    }

    @Test fun onlyRequestedSideIsRelevantAtEachLevel() {
        val a = RmsBook(RmsLimits(30, 20, 2), mapOf("MNQ" to product(20, 2)))
        assertEquals(20, a.lots())
        assertEquals(2, a.lots(side = Side.SELL))
        val b = RmsBook(RmsLimits(30, 20, 20), mapOf("MNQ" to product(2, 20)))
        assertEquals(2, b.lots())
        assertEquals(20, b.lots(side = Side.SELL))
        assertEquals(0, b.lots(snapshot = AccountSnapshot("A", 0, holdingsComplete = false)))
    }

    @Test fun sharedExposureCountsOnlyUnfilledEntriesAcrossMonthsAndMarkets() {
        val held = AccountSnapshot("A", 0, positions = listOf(position("ESZ6", 1), position("MESZ6", 3, Side.SELL)))
        assertEquals(7, two.lots(snapshot = held))
        assertEquals(7, two.lots(side = Side.SELL, snapshot = held))
        assertEquals(0, two.lots("NQZ6", snapshot = held))
        val pending = held.copy(orders = listOf(entry("MNQH7", 4, filled = 2), entry("MNQH7", 1, Side.SELL),
            entry("MESZ6", 3).copy(role = OrderRole.STOP_LOSS), entry("MESZ6", 3).copy(role = OrderRole.TAKE_PROFIT),
            entry("ESZ6", 1, Side.SELL).copy(reduceOnly = true)))
        assertEquals(5, two.lots(snapshot = pending))
        assertEquals(3, two.lots(snapshot = pending.copy(orders = pending.orders + entry("MNQZ6", 2))))
        val full = held.copy(positions = held.positions + position("MNQZ6", 7))
        assertEquals(0, two.lots(snapshot = full))
        assertEquals(14, two.lots(side = Side.SELL, snapshot = full))
        assertEquals(2, two.copy(account = RmsLimits(2, 2, 2)).lots(side = Side.SELL, snapshot = full))
        assertEquals(40, two.lots(snapshot = full, modifying = true))
        assertEquals(0, two.lots(snapshot = held.copy(orders = listOf(entry("MESZ6", 1, filled = 2)))))
    }

    @Test fun duplicateAndForeignRmsRowsCannotLoosenLimits() {
        fun row(id: String, name: String, buy: Int, sell: Int, single: Int) = decodeProto(ProtoWriter()
            .string(Rf.ACCOUNT_ID, id).string(Rf.PRODUCT_CODE, name).int32(Rf.BUY_LIMIT, buy)
            .int32(Rf.SELL_LIMIT, sell).int32(Rf.MAX_ORDER_QUANTITY, single).toByteArray())
        val rows = listOf(row("A", " mnq ", 20, 5, 19), row("A", "MNQ", 15, 7, 16), row("B", "MNQ", 1, 1, 1))
        assertEquals(RmsLimits(16, 15, 5), accountLimits(rows, "A"))
        assertEquals(RmsLimits(16, 15, 5), productLimits(rows, "A").getValue("MNQ").limits)
    }


    @Test fun refreshedTablesFeedTicketAndPreviewWithoutSendingAnOrder() = runTest {
        val fixture = RmsTicketFixture(backgroundScope)
        val broker = fixture.broker
        broker.connect()
        runCurrent()
        broker.watch("MNQZ6", Timeframe.M5)
        runCurrent()
        val a = broker.openSession("ACC1")
        val b = broker.openSession("ACC2")
        val req = request("MNQZ6").copy(sourceSymbol = "@MNQ")
        assertEquals(2000, a.orderCapacity(req, 200).maximumLotsHundredths)
        assertTrue(a.preview(req.copy(lotsHundredths = 2000)).valid)
        assertFalse(a.preview(req.copy(lotsHundredths = 2100)).valid)
        broker.setMicroRatio("ACC1", 5)
        assertEquals(1000, a.orderCapacity(req).maximumLotsHundredths)
        assertEquals(2000, b.orderCapacity(req).maximumLotsHundredths)
        assertFalse(a.preview(req.copy(lotsHundredths = 1100)).valid)
        broker.setMicroRatio("ACC1", null)
        assertEquals(2000, a.orderCapacity(req).maximumLotsHundredths)
        val before = fixture.accountRequests to fixture.productRequests
        fixture.setSingleOrderCap(2)
        assertEquals(200, a.refreshOrderCapacity(req).maximumLotsHundredths)
        assertEquals(before.first + 1, fixture.accountRequests)
        assertEquals(before.second + 1, fixture.productRequests)
        assertFalse(a.preview(req.copy(lotsHundredths = 300)).valid)
        assertTrue(a.preview(req.copy(lotsHundredths = 200)).valid)
        assertEquals(2000, b.orderCapacity(req).maximumLotsHundredths)
        assertEquals(0, fixture.orders)
        broker.disconnect()
        runCurrent()
    }

    @Test fun failedRefreshCannotDropAPreviousHardCap() = runTest {
        val server = FakeRithmicServer().apply {
            maxOrderQuantity = 3
            accountBuyLimit = 2
            productSides = mapOf("MES" to (20 to 10))
            productMaxOrder = mapOf("MES" to 5)
        }
        val broker = RithmicBroker(RithmicCredentials(RithmicEnvironment.TEST, FAKE_GATEWAY,
            RithmicEnvironment.TEST.defaultSystemName, "offline", "test"), server, backgroundScope, { FAKE_TIME })
        broker.connect()
        broker.watch("MESZ6", Timeframe.M5)
        runCurrent()
        val a = broker.openSession("ACC1")
        val req = request("MESZ6")
        assertEquals(300, a.orderCapacity(req).maximumLotsHundredths)
        server.rejectProductRms = true
        server.maxOrderQuantity = 40
        val incomplete = a.refreshOrderCapacity(req)
        assertEquals(200, incomplete.maximumLotsHundredths) // No automatic conversion on a partial response.
        assertTrue(incomplete.message.orEmpty().contains("不完整"))
        server.rejectProductRms = false
        server.rejectAccountRms = true
        server.productMaxOrder = mapOf("MES" to 1)
        assertEquals(100, a.refreshOrderCapacity(req).maximumLotsHundredths)
        server.rejectAccountRms = false
        server.productMaxOrder = mapOf("MES" to 20)
        assertEquals(2000, a.refreshOrderCapacity(req).maximumLotsHundredths)
        server.position(4, 5500.0)
        runCurrent()
        assertEquals(1600, a.orderCapacity(req).maximumLotsHundredths)
        assertFalse(a.preview(req.copy(lotsHundredths = 1700)).valid)
        assertTrue(server.requests(Rt.REQUEST_NEW_ORDER).isEmpty())
        broker.disconnect()
        runCurrent()
    }
}
