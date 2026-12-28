package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.DesktopDensity
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import com.unitrading.chart.OrderTagButtons
import com.unitrading.chart.PriceScale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.*

/**
 * [standalone]: the unresolved orders change on their own, price and quantity, as Tradovate's do. [oco]: stops and targets are
 * added after entry as plain orders paired by OCO, as on Tradovate and Rithmic. [positionProtectionEditable] can lock grouped
 * edits without dropping the recognized prices and ids; [standaloneStop] and [standaloneTarget] allow mixed per-leg permissions.
 * [publishStandaloneChanges] opts new regressions into publishing the changed order, leaving the older fixtures unchanged.
 */
private class OfflineProtectionBroker(
    unresolved: Boolean = false,
    unprotected: Boolean = false,
    standalone: Boolean = false,
    oco: Boolean = false,
    positionProtectionEditable: Boolean = !unresolved,
    standaloneStop: Boolean = standalone,
    standaloneTarget: Boolean = standalone,
    private val publishStandaloneChanges: Boolean = false,
    averageEntry: Long = 550000,
) : BrokerPlugin {
    val spec = Instrument("TESTZ6", "Offline futures", "离线测试", 2, 25, 1_250_000, minLotsHundredths = 100,
        lotStepHundredths = 100, quantityUnit = "张", quantityDecimals = 0, estimatesIncludeFees = false)
    val time = 1_798_589_000_000L
    override val descriptor = BrokerDescriptor("offline-protection", "离线保护单测试", "Only synthetic fixtures", true, BrokerEnvironment.REMOTE_DEMO)
    override val capabilities = if (oco) BrokerCapabilities(hedging = false, addProtection = false, removeProtection = false, atomicProtectionEdit = false, ocoProtection = true)
        else BrokerCapabilities(hedging = false, modifyOrderQuantity = standaloneStop || standaloneTarget)
    override val instruments = listOf(spec)
    override val accounts = listOf(AccountInfo("100", "离线测试账户"))
    override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
    override val market = MutableStateFlow(MarketSnapshot(mapOf(spec.symbol to Quote(550500, 550525, time)), time, connected = true))
    val position = Position("100:200", spec.symbol, Side.BUY, 100, averageEntry, time - 300000,
        stopLoss = if (unresolved || unprotected) null else 549000, takeProfit = if (unresolved || unprotected) null else 552000, marginMicros = 0,
        protectionEditable = positionProtectionEditable, feesKnown = false, stopLossOrderId = if (unresolved || unprotected) null else "702", takeProfitOrderId = if (unresolved || unprotected) null else "701")
    val orders = if (unprotected) emptyList() else listOf(
        PendingOrder("701", OrderRequest(spec.symbol, Side.SELL, OrderKind.LIMIT, 100, 552000), time,
            role = if (unresolved) OrderRole.UNRESOLVED else OrderRole.TAKE_PROFIT, positionId = if (unresolved) null else position.id, editable = !unresolved && positionProtectionEditable,
            standaloneEditable = standaloneTarget),
        PendingOrder("702", OrderRequest(spec.symbol, Side.SELL, OrderKind.STOP, 100, 549000), time,
            role = if (unresolved) OrderRole.UNRESOLVED else OrderRole.STOP_LOSS, positionId = if (unresolved) null else position.id, editable = !unresolved && positionProtectionEditable,
            standaloneEditable = standaloneStop),
    )
    val accountState = MutableStateFlow(AccountSnapshot("100", 25_000_000_000, positions = listOf(position), orders = orders))
    var entryCalls = 0
    var protectionCalls = 0
    /** The stop loss and take profit of the last protection request. */
    var lastProtection: Pair<Long?, Long?>? = null
    /** Every order changed on its own: id, price and quantity. */
    val changes = mutableListOf<Triple<String, Long, Long>>()
    /** Read-only standalone previews, including those made before the pointer is released. */
    val changePreviews = mutableListOf<Triple<String, Long, Long>>()
    override fun history(symbol: String, timeframe: Timeframe) = (0..100).map { i ->
        val close = 550000L + i % 5 * 25
        Candle(time - (100 - i) * timeframe.millis, close, close + 50, close - 50, close)
    }
    override fun openSession(accountId: String) = object : AccountSession {
        override val account = accounts.single()
        override val state = accountState
        override fun preview(request: OrderRequest) = OrderPreview(550525, marginKnown = false, feesKnown = false)
        override fun previewOrderModification(orderId: String, entryPrice: Long): OrderPreview {
            entryCalls++
            return OrderPreview(null, errors = listOf("Fixture must not use entry flow for TP/SL"))
        }
        override suspend fun modifyOrder(requestId: String, orderId: String, expectedVersion: Long, entryPrice: Long): TradeResult { entryCalls++; return TradeResult(false, "offline") }
        /** A sell stop at or over the 5505.00 bid would trigger at once, a sell limit at or under it would fill. */
        override fun previewOrderChange(orderId: String, price: Long, lotsHundredths: Long): OrderPreview {
            changePreviews += Triple(orderId, price, lotsHundredths)
            val order = state.value.orders.first { it.id == orderId }
            val crossed = if (order.request.kind == OrderKind.STOP) price >= 550500 else price <= 550500
            return if (crossed) OrderPreview(null, errors = listOf(CROSSED_ORDER_PRICE), marginKnown = false, feesKnown = false)
            else OrderPreview(price, marginKnown = false, feesKnown = false, warnings = listOfNotNull("数量大于当前净仓 1 张，全部成交后会反向持仓".takeIf { lotsHundredths > 100 }))
        }
        override suspend fun changeOrder(requestId: String, orderId: String, expectedVersion: Long, price: Long, lotsHundredths: Long): TradeResult {
            changes += Triple(orderId, price, lotsHundredths)
            if (publishStandaloneChanges) state.value = state.value.copy(orders = state.value.orders.map { order ->
                if (order.id == orderId) order.copy(request = order.request.copy(entryPrice = price, lotsHundredths = lotsHundredths), version = order.version + 1)
                else order
            })
            return TradeResult(true, "离线订单已单独修改")
        }
        override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?): TradeResult {
            protectionCalls++
            lastProtection = stopLoss to takeProfit
            state.value = state.value.copy(positions = listOf(position.copy(stopLoss = stopLoss, takeProfit = takeProfit, version = 2)))
            return TradeResult(true, "离线保护价已更新")
        }
        override suspend fun placeOrder(requestId: String, request: OrderRequest) = error("No orders permitted in this offline UI fixture")
        override suspend fun closePosition(requestId: String, positionId: String) = error("No closing permitted in this fixture")
        override suspend fun cancelOrder(requestId: String, orderId: String) = error("No cancellation permitted in this fixture")
    }
}

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
class ProtectionUiTest {
    @get:Rule val compose = createComposeRule()
    private fun render(broker: OfflineProtectionBroker, skipConfirmation: Boolean = false, finishGuide: Boolean = false) {
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = true).apply { paused.value = true }
        if (finishGuide) runBlocking { runtime.tradingPreferences.finishGuide(com.unitrading.app.InterfaceGuide.WORKSPACE) }
        if (skipConfirmation) runBlocking { assertTrue(runtime.tradingPreferences.setSkipConfirmation(true)) }
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f)) { TradingScreen(runtime) } }
        compose.onNodeWithTag("quick-account-picker").performClick()
        compose.onNodeWithTag("quick-login-${broker.descriptor.id}").performClick()
        compose.onNodeWithTag("quick-account-100").performClick()
    }
    private fun chart() = compose.onNodeWithTag("trading-chart")
    private fun chartState() = chart().fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]
        .split(';').associate { it.substringBefore(':') to it.substringAfter(':') }
    private fun button(hint: String): Offset = chart().fetchSemanticsNode().config[OrderTagButtons].let { assertNotNull(it[hint], "No button \"$hint\" in ${it.keys}") }.center
    private fun tapButton(hint: String) {
        val at = button(hint)
        chart().performTouchInput { click(at) }
        compose.waitForIdle()
    }
    /** Presses a TP or SL button, drags [dy] pixels and lets go, returning the price under the pointer at the drop. */
    private fun dragButton(hint: String, dy: Float, tick: Long): Long {
        val at = button(hint)
        val state = chartState()
        val price = PriceScale(state.getValue("low").toDouble(), state.getValue("high").toDouble(), 18f * .6f, state.getValue("plotBottom").toFloat()).price(at.y + dy, tick)
        chart().performTouchInput { down(at); moveBy(Offset(0f, dy / 4)); moveBy(Offset(0f, dy * 3 / 4)); up() }
        compose.waitForIdle()
        return price
    }

    @Test fun addingSecondFingerCancelsProtectionPreviewEvenWithConfirmationsSkipped() {
        val broker = OfflineProtectionBroker(unprotected = true)
        render(broker, skipConfirmation = true)
        val at = button("拖动设置止盈")
        val before = chartState().getValue("bars").toDouble()
        chart().performTouchInput {
            down(0, at)
            moveTo(0, at + Offset(0f, -35f))
            down(1, Offset(width * .2f, height * .55f))
            repeat(5) { i ->
                updatePointerTo(0, at + Offset(0f, -35f - i * 4f))
                updatePointerTo(1, Offset(width * (.2f - i * .015f), height * .55f))
                move()
            }
            up(1)
            moveTo(0, at + Offset(0f, -80f))
            up(0)
        }
        assertTrue(chartState().getValue("bars").toDouble() < before)
        assertEquals(0, broker.protectionCalls)
        assertEquals(0, broker.entryCalls)
        compose.onNodeWithTag("protection-dialog").assertDoesNotExist()
        compose.onNodeWithTag("confirm-action").assertDoesNotExist()
    }

    @Test fun protectionIsDraggedOutOfItsButtonAndATapAddsNothing() {
        val broker = OfflineProtectionBroker(unprotected = true)
        render(broker)
        tapButton("拖动设置止盈")
        compose.onNodeWithTag("protection-dialog").assertDoesNotExist()
        val price = dragButton("拖动设置止盈", -40f, broker.spec.tickSize)
        compose.onNodeWithTag("protection-dialog").assertExists()
        compose.onNodeWithTag("protect-tp").assertTextContains(broker.spec.formatPrice(price))
        assertEquals(0, broker.protectionCalls, "Nothing reaches the broker before the confirmation")
    }

    /** As on Tradovate and Rithmic: an unprotected position takes a stop and a target in one step, sent as one OCO pair. */
    @Test fun anUnprotectedPositionTakesBothLinesAtOnceAndTheDialogSaysTheyAreOneOcoPair() {
        val broker = OfflineProtectionBroker(unprotected = true, oco = true)
        render(broker)
        compose.onNodeWithTag("trade-terminal").performScrollToKey("position-100:200")
        compose.onNodeWithTag("protect-position-100:200").performClick()
        compose.onNodeWithText("添加止损 / 止盈").assertDoesNotExist()
        compose.onNodeWithTag("protect-sl").performTextReplacement(broker.spec.formatPrice(549000))
        compose.onNodeWithTag("protect-tp").performTextReplacement(broker.spec.formatPrice(552000))
        compose.onNodeWithText("添加止损 / 止盈").assertExists()
        compose.onNodeWithTag("protection-add-note").assertTextContains("OCO", substring = true)
        compose.onNodeWithTag("confirm-protection").assertIsEnabled().performClick()
        compose.waitUntil(5000) { broker.protectionCalls == 1 }
        assertEquals(549000L to 552000L, broker.lastProtection)
        assertEquals(0, broker.entryCalls)
    }

    @Test fun positionRowCarriesItsRecognizedProtectionAndThePendingSectionDoesNot() {
        val broker = OfflineProtectionBroker()
        render(broker)
        compose.onNodeWithTag("trade-terminal").performScrollToKey("position-100:200")
        compose.onNodeWithTag("terminal-expand-100:200").performClick()
        compose.onNodeWithTag("trade-terminal").performScrollToNode(hasTestTag("terminal-details-100:200"))
        for ((id, label) in listOf("701" to "TP 止盈", "702" to "SL 止损")) {
            compose.onNode(hasTestTag("pending-order-$id") and hasAnyAncestor(hasTestTag("terminal-details-100:200")), useUnmergedTree = true).assertExists()
            compose.onNode(hasText(label) and hasAnyAncestor(hasTestTag("order-role-$id")), useUnmergedTree = true).assertExists()
        }
        compose.onNodeWithText("毛 +100.00 USD").assertExists()
        compose.onNodeWithText("毛 -50.00 USD").assertExists()
        compose.onNodeWithTag("desktop-trade-tab-ORDERS").performClick().assertTextContains("0")
        compose.onNodeWithTag("terminal-section-orders").assertExists()
        compose.onNodeWithTag("pending-order-702").assertDoesNotExist()
        compose.onNodeWithTag("desktop-trade-tab-POSITIONS").performClick()
        compose.onNodeWithTag("terminal-expand-100:200").performClick()
        compose.onNodeWithTag("trade-terminal").performScrollToNode(hasTestTag("cancel-order-702"))
        compose.onNodeWithTag("cancel-order-702").performScrollTo().performClick()
        compose.onNodeWithTag("confirm-action").assertExists()
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithTag("trade-terminal").performScrollToKey("position-100:200")
        compose.onNodeWithTag("protect-position-100:200").performClick()
        compose.onNodeWithTag("protection-dialog").assertExists()
        compose.onNodeWithTag("pending-entry-dialog").assertDoesNotExist()
        compose.onNodeWithText("取消").performClick()
        assertEquals(0, broker.entryCalls)
        assertEquals(0, broker.protectionCalls)
    }
    @Test fun tpDragUsesProtectionFlowWithoutSubmittingBeforeConfirmation() {
        val broker = OfflineProtectionBroker()
        render(broker)
        val chart = compose.onNodeWithTag("trading-chart")
        val bounds = chart.fetchSemanticsNode().size
        val scale = chart.chartAxis(.6f)
        val y = scale.y(552000)
        chart.performTouchInput { down(Offset(bounds.width * .55f, y)); moveBy(Offset(0f, -6f)); moveBy(Offset(0f, -18f)); up() }
        compose.onNodeWithTag("protection-dialog").assertExists()
        compose.onNodeWithTag("pending-entry-dialog").assertDoesNotExist()
        assertEquals(0, broker.entryCalls)
        assertEquals(0, broker.protectionCalls)
        compose.onNodeWithTag("confirm-protection").performClick()
        compose.waitUntil(5000) { broker.protectionCalls == 1 }
        assertEquals(0, broker.entryCalls)
        compose.waitForIdle()
        assertEquals(bounds, chart.fetchSemanticsNode().size)
        assertEquals(scale, chart.chartAxis(.6f))
    }
    @Test fun theDialogChecksTheMovedLineAgainstTheMarketAndNeverTheEntry() {
        val broker = OfflineProtectionBroker()
        render(broker)
        compose.onNodeWithTag("trade-terminal").performScrollToKey("position-100:200")
        compose.onNodeWithTag("protect-position-100:200").performClick()
        val stop = compose.onNodeWithTag("protect-sl")
        val confirm = compose.onNodeWithTag("confirm-protection")
        val error = compose.onNodeWithTag("protection-price-error")
        // Break-even at the 5500.00 entry, then one tick under the 5505.00 bid.
        for (price in listOf(550000L, 550475L)) {
            stop.performTextReplacement(broker.spec.formatPrice(price))
            error.assertDoesNotExist()
            confirm.assertIsEnabled()
        }
        stop.performTextReplacement(broker.spec.formatPrice(550500))
        error.assertTextContains("买入仓位的止损须低于当前 Bid 5505.00")
        confirm.assertIsNotEnabled()
        stop.performTextReplacement(broker.spec.formatPrice(549000))
        compose.onNodeWithTag("protect-tp").performTextReplacement(broker.spec.formatPrice(550500))
        error.assertTextContains("买入仓位的止盈须高于当前 Bid 5505.00")
        confirm.assertIsNotEnabled()
        assertEquals(0, broker.protectionCalls)
    }
    @Test fun aDropPastTheMarketNeverReachesTheBrokerWhenConfirmationsAreSkipped() {
        val broker = OfflineProtectionBroker()
        render(broker, skipConfirmation = true)
        val chart = compose.onNodeWithTag("trading-chart")
        val bounds = chart.fetchSemanticsNode().size
        val scale = chart.chartAxis(.6f)
        val from = scale.y(549000)
        val distance = scale.y(551000) - from
        chart.performTouchInput { down(Offset(bounds.width * .55f, from)); moveBy(Offset(0f, distance / 4)); moveBy(Offset(0f, distance * 3 / 4)); up() }
        compose.waitForIdle()
        compose.onNodeWithTag("protection-dialog").assertDoesNotExist()
        compose.onNodeWithText("买入仓位的止损须低于当前 Bid 5505.00").assertExists()
        assertEquals(0, broker.protectionCalls)
    }
    @Test fun unresolvedRowsCannotBeEditedAsEntries() {
        val broker = OfflineProtectionBroker(unresolved = true)
        render(broker)
        if (compose.onAllNodesWithTag("desktop-trade-tab-ORDERS").fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithTag("desktop-trade-tab-ORDERS").performClick()
        compose.onNodeWithTag("trade-terminal").performScrollToKey("order-701")
        compose.onNode(hasText("关联待确认") and hasAnyAncestor(hasTestTag("order-role-701")), useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("edit-order-701").assertIsNotEnabled()
        compose.onNodeWithTag("trade-terminal").performScrollToKey("order-702")
        compose.onNode(hasText("关联待确认") and hasAnyAncestor(hasTestTag("order-role-702")), useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("edit-order-702").assertIsNotEnabled()
        assertEquals(0, broker.entryCalls)
        assertEquals(0, broker.protectionCalls)
    }
    /** A stop or target the broker could not pair changes on its own: the trade list's button opens the dialog for it. */
    @Test fun anUnpairedOrderChangesOnItsOwnFromTheTradeList() {
        val broker = OfflineProtectionBroker(unresolved = true, standalone = true)
        render(broker)
        if (compose.onAllNodesWithTag("desktop-trade-tab-ORDERS").fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithTag("desktop-trade-tab-ORDERS").performClick()
        compose.onNodeWithTag("trade-terminal").performScrollToKey("order-702")
        compose.onNodeWithTag("edit-order-702").assertIsEnabled().assertTextContains("单独改单").performClick()
        compose.onNodeWithTag("standalone-order-dialog").assertExists()
        val price = compose.onNodeWithTag("standalone-price")
        val confirm = compose.onNodeWithTag("confirm-standalone-order")
        price.assertTextContains("5490.00")
        compose.onNodeWithTag("standalone-quantity").assertTextContains("1")
        price.performTextReplacement("5506.00")
        compose.onNodeWithText(CROSSED_ORDER_PRICE).assertExists()
        confirm.assertIsNotEnabled()
        price.performTextReplacement("5480.00")
        compose.onNodeWithTag("standalone-quantity").performTextReplacement("2")
        compose.onNodeWithText("数量大于当前净仓 1 张，全部成交后会反向持仓").assertExists()
        confirm.assertIsEnabled().performClick()
        compose.waitUntil(5_000) { broker.changes.isNotEmpty() }
        assertEquals(listOf(Triple("702", 548_000L, 200L)), broker.changes)
        assertEquals(0, broker.entryCalls)
        assertEquals(0, broker.protectionCalls)
    }

    /** Its line on the chart drags like any order line; the drop opens the same dialog at the dropped price, its size kept. */
    @Test fun anUnpairedOrderLineDragsToANewPrice() {
        val broker = OfflineProtectionBroker(unresolved = true, standalone = true)
        render(broker)
        val state = chartState()
        val scale = PriceScale(state.getValue("low").toDouble(), state.getValue("high").toDouble(), 18f * .6f, state.getValue("plotBottom").toFloat())
        val from = scale.y(549000)
        val bounds = chart().fetchSemanticsNode().size
        chart().performTouchInput { down(Offset(bounds.width * .55f, from)); moveBy(Offset(0f, 10f)); moveBy(Offset(0f, 30f)); up() }
        compose.waitForIdle()
        compose.onNodeWithTag("standalone-order-dialog").assertExists()
        compose.onNodeWithTag("standalone-price").assertTextContains(broker.spec.formatPrice(scale.price(from + 40f, broker.spec.tickSize)))
        compose.onNodeWithTag("standalone-quantity").assertTextContains("1")
        assertTrue(broker.changes.isEmpty(), "nothing reaches the broker before the confirmation")
    }

    @Test fun aDraggedUnpairedLineGoesOutAtOnceWhenConfirmationsAreSkipped() {
        val broker = OfflineProtectionBroker(unresolved = true, standalone = true)
        render(broker, skipConfirmation = true)
        val state = chartState()
        val scale = PriceScale(state.getValue("low").toDouble(), state.getValue("high").toDouble(), 18f * .6f, state.getValue("plotBottom").toFloat())
        val from = scale.y(549000)
        val bounds = chart().fetchSemanticsNode().size
        chart().performTouchInput { down(Offset(bounds.width * .55f, from)); moveBy(Offset(0f, 10f)); moveBy(Offset(0f, 30f)); up() }
        compose.waitUntil(5_000) { broker.changes.isNotEmpty() }
        assertEquals(listOf(Triple("702", scale.price(from + 40f, broker.spec.tickSize), 100L)), broker.changes)
        compose.onNodeWithTag("standalone-order-dialog").assertDoesNotExist()
    }

    /** Keep both recognized lines on the selected position, but never offer an unsafe grouped edit. */
    private fun selectLockedPosition(broker: OfflineProtectionBroker) {
        assertFalse(broker.position.protectionEditable)
        assertEquals(549000L, broker.position.stopLoss)
        assertEquals(552000L, broker.position.takeProfit)
        assertEquals("702", broker.position.stopLossOrderId)
        assertEquals("701", broker.position.takeProfitOrderId)
        compose.onNodeWithTag("trade-terminal").performScrollToKey("position-${broker.position.id}")
        compose.onNodeWithTag("position-${broker.position.id}").performClick()
        compose.onNodeWithTag("protect-position-${broker.position.id}").assertIsNotEnabled()
    }

    /** Stops before release so each test can distinguish a read-only preview from a submitted change. */
    private fun startProtectionLineDrag(price: Long, dy: Float, tick: Long, mouse: Boolean): Long {
        val state = chartState()
        val scale = PriceScale(state.getValue("low").toDouble(), state.getValue("high").toDouble(), 18f * .6f, state.getValue("plotBottom").toFloat())
        val at = Offset(chart().fetchSemanticsNode().size.width * .55f, scale.y(price))
        if (mouse) chart().performMouseInput { moveTo(at); press(); moveBy(Offset(0f, dy / 4)); moveBy(Offset(0f, dy * 3 / 4)) }
        else chart().performTouchInput { down(at); moveBy(Offset(0f, dy / 4)); moveBy(Offset(0f, dy * 3 / 4)) }
        compose.waitForIdle()
        return scale.price(at.y + dy, tick)
    }
    private fun releaseProtectionLineDrag(mouse: Boolean) {
        if (mouse) chart().performMouseInput { release() } else chart().performTouchInput { up() }
        compose.waitForIdle()
    }
    private fun assertNoProtectionOrEntryFlow(broker: OfflineProtectionBroker) {
        compose.onNodeWithTag("protection-dialog").assertDoesNotExist()
        compose.onNodeWithTag("pending-entry-dialog").assertDoesNotExist()
        compose.onNodeWithTag("pending-protection-dialog").assertDoesNotExist()
        assertEquals(0, broker.protectionCalls)
        assertEquals(0, broker.entryCalls)
    }
    private fun assertOnlyStandaloneOrderChanged(broker: OfflineProtectionBroker, id: String, price: Long) {
        val original = broker.orders.single { it.id == id }
        assertEquals(listOf(Triple(id, price, original.request.lotsHundredths)), broker.changes)
        val updated = broker.accountState.value.orders.single { it.id == id }
        assertEquals(original.copy(request = original.request.copy(entryPrice = price), version = original.version + 1), updated)
        assertEquals(broker.orders.filterNot { it.id == id }, broker.accountState.value.orders.filterNot { it.id == id }, "The other leg is unchanged")
        assertEquals(listOf(broker.position), broker.accountState.value.positions, "A standalone change does not rewrite the grouped position")
        assertTrue(broker.changePreviews.isNotEmpty())
        assertTrue(broker.changePreviews.all { it.first == id && it.third == original.request.lotsHundredths }, "Preview only the dragged id, keeping its quantity")
        assertNoProtectionOrEntryFlow(broker)
    }
    private fun lockedProtectionLineUsesStandaloneConfirmation(id: String, dy: Float, mouse: Boolean) {
        val broker = OfflineProtectionBroker(standalone = true, positionProtectionEditable = false, publishStandaloneChanges = true)
        render(broker)
        selectLockedPosition(broker)
        val original = broker.orders.single { it.id == id }
        val price = startProtectionLineDrag(original.request.entryPrice!!, dy, broker.spec.tickSize, mouse)
        compose.onNodeWithTag("chart-readout").assertTextContains("单独改价预览 ${broker.spec.formatPrice(price)}", substring = true)
        compose.onNodeWithTag("standalone-order-dialog").assertDoesNotExist()
        assertTrue(broker.changes.isEmpty(), "Holding the drag only previews it")
        assertEquals(broker.orders, broker.accountState.value.orders)
        assertNoProtectionOrEntryFlow(broker)
        releaseProtectionLineDrag(mouse)
        compose.onNodeWithTag("standalone-order-dialog").assertExists()
        compose.onNodeWithTag("standalone-price").assertTextContains(broker.spec.formatPrice(price))
        compose.onNodeWithTag("standalone-quantity").assertTextContains("1")
        compose.onNodeWithText("#${original.id}", substring = true).assertExists()
        assertTrue(broker.changes.isEmpty(), "Dropping the line still requires confirmation")
        assertEquals(broker.orders, broker.accountState.value.orders)
        assertNoProtectionOrEntryFlow(broker)
        compose.onNodeWithTag("confirm-standalone-order").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { broker.changes.isNotEmpty() }
        compose.waitForIdle()
        assertOnlyStandaloneOrderChanged(broker, id, price)
    }

    @Test fun aLockedPositionStopLineUsesStandaloneConfirmationWithTheMouse() =
        lockedProtectionLineUsesStandaloneConfirmation("702", 40f, mouse = true)

    @Test fun aLockedPositionTargetLineUsesStandaloneConfirmationWithTouch() =
        lockedProtectionLineUsesStandaloneConfirmation("701", -25f, mouse = false)

    private fun lockedProtectionLineSkipsOnlyItsOwnConfirmation(id: String, dy: Float, mouse: Boolean) {
        val broker = OfflineProtectionBroker(standalone = true, positionProtectionEditable = false, publishStandaloneChanges = true)
        render(broker, skipConfirmation = true)
        selectLockedPosition(broker)
        val price = startProtectionLineDrag(broker.orders.single { it.id == id }.request.entryPrice!!, dy, broker.spec.tickSize, mouse)
        assertTrue(broker.changes.isEmpty(), "Skip confirmation does not send a drag before release")
        assertEquals(broker.orders, broker.accountState.value.orders)
        releaseProtectionLineDrag(mouse)
        compose.waitUntil(5_000) { broker.changes.isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithTag("standalone-order-dialog").assertDoesNotExist()
        assertOnlyStandaloneOrderChanged(broker, id, price)
    }

    @Test fun aLockedPositionStopLineSkipsConfirmationForOnlyThatOrderWithTouch() =
        lockedProtectionLineSkipsOnlyItsOwnConfirmation("702", 40f, mouse = false)

    @Test fun aLockedPositionTargetLineSkipsConfirmationForOnlyThatOrderWithTheMouse() =
        lockedProtectionLineSkipsOnlyItsOwnConfirmation("701", -25f, mouse = true)

    /** Tradovate can report one plain editable leg beside a managed, non-editable leg; a group unlock is never inferred. */
    @Test fun aLockedPositionWithMixedLegPermissionsOnlyDragsTheStandaloneLeg() {
        val broker = OfflineProtectionBroker(positionProtectionEditable = false, standaloneStop = true, standaloneTarget = false,
            publishStandaloneChanges = true)
        render(broker, skipConfirmation = true)
        selectLockedPosition(broker)
        compose.onNodeWithTag("terminal-expand-${broker.position.id}").performClick()
        compose.onNodeWithTag("trade-terminal").performScrollToNode(hasTestTag("terminal-details-${broker.position.id}"))
        compose.onNodeWithTag("pending-order-701").assertExists()
        compose.onNodeWithTag("edit-order-702").assertIsEnabled()
        compose.onNodeWithTag("edit-order-701").assertDoesNotExist()
        startProtectionLineDrag(552000, -25f, broker.spec.tickSize, mouse = false)
        releaseProtectionLineDrag(mouse = false)
        compose.onNodeWithTag("standalone-order-dialog").assertDoesNotExist()
        assertTrue(broker.changes.isEmpty(), "The managed target must stay read-only")
        assertTrue(broker.changePreviews.isEmpty(), "A read-only leg must not enter a standalone preview")
        assertEquals(broker.orders, broker.accountState.value.orders)
        assertNoProtectionOrEntryFlow(broker)
        // A denied line drag pans the chart, so read the current scale again for the allowed stop.
        val price = startProtectionLineDrag(549000, 40f, broker.spec.tickSize, mouse = true)
        releaseProtectionLineDrag(mouse = true)
        compose.waitUntil(5_000) { broker.changes.isNotEmpty() }
        compose.waitForIdle()
        assertOnlyStandaloneOrderChanged(broker, "702", price)
    }

    @Test fun chartButtonsAskForTheSameConfirmationAsTheTradeList() {
        val broker = OfflineProtectionBroker()
        render(broker)
        tapButton("撤销止损 #702")
        compose.onNodeWithText("确认撤单").assertExists()
        compose.onNodeWithText("撤销SL 止损 #702", substring = true).assertExists()
        compose.onNodeWithText("取消").performClick()
        tapButton("平仓 买入 1 张 #200")
        compose.onNodeWithText("确认平仓").assertExists()
        compose.onNodeWithText("取消").performClick()
        assertEquals(0, broker.protectionCalls)
    }
    @Test fun anOrderOfUnknownPurposeCanBeCancelledFromTheChart() {
        render(OfflineProtectionBroker(unresolved = true))
        tapButton("撤单 卖出突破 1 张 #702")
        compose.onNodeWithText("撤销关联待确认 #702", substring = true).assertExists()
    }
    @Test fun aRightClickOffersTheLineButtonsByName() {
        render(OfflineProtectionBroker())
        val at = button("撤销止损 #702")
        chart().performMouseInput { moveTo(at); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        compose.waitForIdle()
        compose.onNodeWithTag("line-menu-0").assertTextContains("撤销止损 #702").performClick()
        compose.onNodeWithText("确认撤单").assertExists()
        compose.onNodeWithTag("line-menu-0").assertDoesNotExist()
    }
    @Test fun aLongPressOffersTheLineButtonsByNameAsARightClickDoes() {
        render(OfflineProtectionBroker())
        val at = button("撤销止损 #702")
        chart().performTouchInput { longClick(at) }
        compose.waitForIdle()
        compose.onNodeWithTag("plot-menu-horizontal-line").assertDoesNotExist()
        compose.onNodeWithTag("line-menu-0").assertTextContains("撤销止损 #702").performClick()
        compose.onNodeWithText("确认撤单").assertExists()
        compose.onNodeWithTag("line-menu-0").assertDoesNotExist()
    }

    @Test fun aDesktopRightClickMovesOnlyTheStopToEntry() = moveStopFromMenu(ChartPlatform.DESKTOP, 960, 720)

    @Test fun aPhoneLongPressMovesOnlyTheStopToEntry() = moveStopFromMenu(ChartPlatform.ANDROID, 420, 900)

    @Test fun aTabletLongPressMovesOnlyTheStopToEntry() = moveStopFromMenu(ChartPlatform.ANDROID, 1050, 800)

    @Test fun aDesktopRightClickRoundsALongAverageUpToTheFirstValidTick() =
        moveStopFromMenu(ChartPlatform.DESKTOP, 960, 720, averageEntry = 550010, expectedStop = 550025)

    private fun moveStopFromMenu(platform: ChartPlatform, width: Int, height: Int,
        averageEntry: Long = 550000, expectedStop: Long = averageEntry) =
        runDesktopComposeUiTest(width = width, height = height) {
            val broker = OfflineProtectionBroker(averageEntry = averageEntry)
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform, LocalPanelWindowHost provides null) {
                    Box(Modifier.requiredSize(width.dp, height.dp)) { TradingScreen(runtime) }
                }
            }
            val chart = onNodeWithTag("trading-chart")
            val at = chart.fetchSemanticsNode().config[OrderTagButtons].entries.single { it.key.startsWith("平仓 买入") }.value.center
            if (platform == ChartPlatform.DESKTOP)
                chart.performMouseInput { moveTo(at); press(MouseButton.Secondary); release(MouseButton.Secondary) }
            else chart.performTouchInput { longClick(at) }
            val menu = onNodeWithTag("move-stop-to-entry").assertIsDisplayed()
            val font = when {
                platform == ChartPlatform.DESKTOP -> (DesktopDensity.STANDARD.bodySp + 1).sp
                width < 600 -> 12.sp
                else -> 14.sp
            }
            onNode(hasText("一键推保本") and hasAnyAncestor(hasTestTag("move-stop-to-entry")), useUnmergedTree = true).assertMenuFontSize(font)
            onNodeWithTag("plot-icon-break-even", useUnmergedTree = true).assertExists()
            assertEquals(0, broker.protectionCalls)
            menu.performClick()
            waitUntil(timeoutMillis = 5_000) { broker.protectionCalls == 1 }
            assertEquals(expectedStop to broker.position.takeProfit, broker.lastProtection)
            assertEquals(expectedStop, broker.accountState.value.positions.single().stopLoss)
            onNodeWithTag("confirm-protection").assertDoesNotExist()
        }
    @Test fun theWheelZoomsTimeOverThePlotAndPriceOverTheAxis() {
        render(OfflineProtectionBroker())
        val size = chart().fetchSemanticsNode().size
        val before = chartState()
        chart().performMouseInput { moveTo(Offset(size.width * .4f, size.height * .5f)); scroll(-3f) }
        compose.waitForIdle()
        val zoomed = chartState()
        assertTrue(zoomed.getValue("bars").toDouble() < before.getValue("bars").toDouble(), "Rolling away zooms in")
        assertEquals(0.0, zoomed.getValue("offset").toDouble(), "The chart keeps following the newest bar")
        assertEquals("true", zoomed.getValue("auto"))
        chart().performMouseInput { moveTo(Offset(size.width - 10f, size.height * .3f)); scroll(4f) }
        compose.waitForIdle()
        val axis = chartState()
        assertEquals(zoomed.getValue("bars"), axis.getValue("bars"))
        assertEquals("false", axis.getValue("auto"))
        assertTrue(axis.getValue("high").toDouble() - axis.getValue("low").toDouble() > zoomed.getValue("high").toDouble() - zoomed.getValue("low").toDouble())
    }
    @Test fun aDraftTagTurnsProtectionOnAndCanBeDiscarded() {
        val broker = OfflineProtectionBroker()
        render(broker, finishGuide = true)
        compose.onNodeWithTag("legend-buy").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("order-tp-enabled").assertIsOff()
        tapButton("拖动设置止盈")
        compose.onNodeWithTag("order-tp-enabled").assertIsOff()
        val price = dragButton("拖动设置止盈", -60f, broker.spec.tickSize)
        compose.onNodeWithTag("order-tp-enabled").assertIsOn()
        compose.onNodeWithTag("order-tp").assertTextContains(broker.spec.formatPrice(price))
        tapButton("取消止盈")
        compose.onNodeWithTag("order-tp-enabled").assertIsOff()
        tapButton("关闭下单预览")
        assertFalse("关闭下单预览" in chart().fetchSemanticsNode().config[OrderTagButtons])
    }
    @Test fun offlineScreenshotShowsPositionProtectionWithoutDuplicateEntryLines() {
        val broker = OfflineProtectionBroker()
        render(broker)
        compose.onNodeWithTag("trade-terminal").performScrollToKey("position-100:200")
        val file = File("../artifacts/offline-tpsl.png")
        file.parentFile.mkdirs()
        ImageIO.write(compose.onRoot().captureToImage().toAwtImage(), "png", file)
        assertEquals(0, broker.entryCalls)
        assertEquals(0, broker.protectionCalls)
    }
}
