package com.unitrading.ui

import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class TicketConvenienceTest {
    private val request = OrderRequest("NQH7", Side.BUY, OrderKind.LIMIT, 200, 10000)
    private val pending = PendingOrder("37", request, 0)
    private val fill = Execution("f", request.symbol, Side.BUY, 100, 10000, 20, pending.id)
    private val empty = AccountSnapshot("A", 0)

    @Test fun receiptRequiresMatchingEvidenceAndDeduplicatesRepeatedFills() {
        val receipt = OrderReceipt("A", pending.id, request, false)
        assertEquals(OrderStage.WORKING, receipt.stage(empty.copy(orders = listOf(pending)), false))
        assertEquals(OrderStage.ACCEPTED, receipt.stage(empty, false))
        assertEquals(OrderStage.CHECK, receipt.stage(empty.copy(accountId = "B"), false))
        val partial = empty.copy(executions = listOf(fill, fill, fill.copy(id = "z", orderId = "77"),
            fill.copy(id = "a", symbol = "ESH7"), fill.copy(id = "b", side = Side.SELL)))
        assertEquals(OrderStage.PARTIAL, receipt.stage(partial, false))
        val cancel = receipt.copy(cancelling = true)
        assertEquals(OrderStage.CANCELLING, cancel.stage(empty, false))
        assertEquals(OrderStage.CANCELLED, cancel.stage(empty, true))
        assertEquals(OrderStage.REMAINDER, cancel.stage(partial, true))
        assertEquals(OrderStage.FILLED, cancel.stage(partial.copy(executions = partial.executions + fill.copy(id = "g")), true))
        assertEquals(OrderStage.CHECK, TradeResult(false, "", outcome = CommandOutcome.UNKNOWN).orderStage(true))
    }

    @Test fun entryWithAnyFillOrLinkedExitCannotChangeSize() {
        assertTrue(pending.editableEntrySize)
        assertFalse(pending.copy(filledLotsHundredths = 100).editableEntrySize)
        assertFalse(pending.copy(ocoGroup = "g").editableEntrySize)
        assertFalse(pending.copy(stopLossOrderId = "s").editableEntrySize)
        assertFalse(pending.copy(request = request.copy(takeProfit = 10500)).editableEntrySize)
        assertFalse(pending.copy(role = OrderRole.STOP_LOSS).editableEntrySize)
        assertFalse(pending.copy(reduceOnly = true).editableEntrySize)
    }

    @Test fun namedTemplatesAreScopedAndSurviveRestartWithoutEntryPrices() = runBlocking {
        val store = MemorySnapshotStore()
        val library = NamedTickets(store)
        val broker = OfflineOrderBroker()
        val spec = broker.spec
        val template = NamedTicket("Test", OrderKind.LIMIT, "2", TicketTerms())
        assertTrue(library.edit("A", spec, null, template))
        assertFalse(library.edit("A", spec, null, template))
        assertFalse(library.edit("A", spec, template, template.copy(size = "0")))
        val reloaded = NamedTickets(store)
        val stored = reloaded.state.value
        assertEquals(listOf(template), stored[reloaded.key("A", spec)])
        assertNull(stored[reloaded.key("B", spec)])
        assertNull(stored[reloaded.key("A", broker.other)])
        assertTrue(reloaded.edit("A", spec, template, null))
        assertTrue(NamedTickets(store).state.value.isEmpty())
    }
}
