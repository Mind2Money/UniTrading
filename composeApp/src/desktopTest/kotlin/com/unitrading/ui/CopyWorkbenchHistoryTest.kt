package com.unitrading.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.broker.Execution
import com.unitrading.broker.Instrument
import com.unitrading.broker.OrderRole
import com.unitrading.broker.Side
import java.nio.file.Files
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class CopyWorkbenchHistoryTest {
    private val master = CopyAccount("TDV", "L")
    private val first = CopyAccount("Rithmic", "A")
    private val second = CopyAccount("TDV", "A")
    private val g = CopyGroup("desk", "Desk", master, followers = listOf(CopyFollower(first), CopyFollower(second)))
    private val execution = Execution("EF", "NQH27", Side.BUY, 200L, 2200025L, 1000L, "M-005")
    private val symbol = execution.symbol
    private val route = CopyRouteKey(master, symbol)
    private fun row(account: CopyAccount, id: String, cumulative: Long, fillPrice: String) = CopyEvent(
        1000L + cumulative, "reported", CopyEventKind.FILL, g.id, account, symbol,
        CopyReceipt("EF", id, "C-55", cumulative, 200, 41, 2, 1, 20, 18, 1.0, CopyOperation.OPEN,
            sources = listOf("EF"), quantity = 100L, masterTime = execution.timeMs, fillPrice = fillPrice), leader = master)
    private val partial = row(first, "1", 100, "22000.25")
    private val complete = row(first, "2", 200, "22000.75")
    private val events = listOf(complete, partial, row(second, "1", 100, "22000.50"))
    private val view = CopyView(groups = listOf(g), events = events, executions = mapOf(master to listOf(execution)),
        specs = mapOf(route to Instrument(symbol, "NQ", "Futures", 2, 25, 5_000_000)),
        accounts = g.members().map { CopyChoice(it, it.account, false, true) })

    @Test fun fillsAreJoinedByDeliveryAndLoginAndFinalReceiptsCountOnce() {
        val orders = historyOrders(view, listOf(complete) + events)
        val order = orders.single()
        assertEquals(execution.orderId, order.id)
        assertEquals("22000.25", order.price)
        assertEquals(2, order.legs.size)
        assertEquals(1, order.successes)
        assertTrue(order.issue)
        assertEquals("22000.5", order.legs.single { it.account == first }.price)
        assertEquals(41L, order.latency)
        val otherSymbols = historyOrders(view, events + complete.copy(symbol = "MNQH27"))
        assertEquals(2, otherSymbols.size)
        assertNull(otherSymbols.last().source)
        val stale = view.copy(executions = mapOf(master to listOf(execution.copy(timeMs = 900))))
        assertNull(historyOrders(stale, events).single().source)
        val ambiguous = view.copy(executions = mapOf(master to listOf(execution, execution.copy(orderId = "different"))))
        assertNull(historyOrders(ambiguous, events).single().id)
    }

    @Test fun incompleteBooksNeverPublishOrdersAndStandaloneEntriesAreExcluded() {
        val order = CopyWorkingOrder("SL", symbol, "21990", 200L, OrderRole.STOP_LOSS, Side.SELL, 800L)
        val snapshot = view.copy(workingOrders = mapOf(master to listOf(order, order.copy(id = "ENTRY", role = OrderRole.ENTRY))))
        val locked = snapshot.historyBook(g, listOf(symbol))
        assertTrue(locked.incomplete)
        assertTrue(locked.orders.isEmpty())
        val position = CopyExposureRow(symbol, 200L, 1, 1, true, true, false, stopLots = 200)
        val current = snapshot.copy(books = g.members().associateWith {
            CopyBook(if (it == master) listOf(position) else emptyList(), true)
        }).historyBook(g, listOf(symbol))
        assertFalse(current.incomplete)
        assertEquals(order, current.orders.single().order)
        assertEquals(200L, current.positions.single().target)
    }

    @Test fun filtersAndCsvKeepLoginIdentityAndDoNotExposeCredentials() {
        val skip = CopyEvent(10L, "token=test-secret", CopyEventKind.SKIP, g.id, second, symbol,
            leader = master, masterFill = "=BAD")
        val all = events + skip
        val rows = historySelection(0, historyOrders(view, all), view.historyBook(g, listOf(symbol)), all, view,
            "BAD", 1, second, null, CopyWords(false))
        assertEquals(1, rows.count)
        val dir = Files.createTempDirectory("history-test").toFile()
        try {
            val file = dir.resolve("result.csv")
            exportHistory(file, 0, rows)
            val csv = file.readText()
            assertTrue("'=BAD" in csv)
            assertTrue("[redacted]" in csv)
            assertFalse("test-secret" in csv)
            assertFalse("Rithmic" in csv)
            assertFailsWith<java.nio.file.FileAlreadyExistsException> { exportHistory(file, 0, rows) }
        } finally { dir.deleteRecursively() }
    }

    @Test fun expandTraceAndOpenRelatedEventsWithoutDispatchingAnyOrder() =
        runDesktopComposeUiTest(width = 1060, height = 580) {
            var tab by mutableIntStateOf(0)
            var filter by mutableIntStateOf(0)
            var owner by mutableStateOf<CopyAccount?>(null)
            val logs = events + complete.copy(masterFill = "unrelated", sources = listOf("unrelated"))
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingTheme {
                        WorkbenchTheme {
                            CopyHistory(g, view, logs, listOf(symbol), false, {}, Modifier.fillMaxSize(), tab, { tab = it },
                                filter, owner, { mode, account -> filter = mode; owner = account }, { fail("unexpected action") })
                        }
                    }
                }
            }
            onNodeWithTag("copy-event-0").performClick()
            onNodeWithText("2 / 2", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("M-005", useUnmergedTree = true).performClick()
            onNodeWithTag("copy-history-trace").assertIsDisplayed()
            onNodeWithTag("copy-related-logs").performClick()
            onNodeWithTag("copy-section-3").assertIsSelected()
            onNodeWithTag("copy-event-2").assertIsDisplayed()
            onNodeWithTag("copy-event-3").assertDoesNotExist()
            onNodeWithTag("copy-history-search").performTextInput("Rithmic")
            onNodeWithTag("copy-event-1").assertIsDisplayed()
            onNodeWithTag("copy-event-2").assertDoesNotExist()
            onNodeWithTag("copy-history-clear").performClick()
            onNodeWithTag("copy-event-3").assertIsDisplayed()
        }
}
