package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.unitrading.app.CachedCapacity
import com.unitrading.app.HyperpropAccountDetails
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.OrderCapacityCache
import com.unitrading.app.hyperpropOrderCapacity
import com.unitrading.broker.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class CapacitySession(accountId: String = "A1") : AccountSession {
    var answer = OrderCapacity(500)
    val lastKnown = mutableListOf<Long?>()
    val requests = mutableListOf<OrderRequest>()
    override val account = AccountInfo(accountId, "Test")
    override val state = MutableStateFlow(AccountSnapshot(accountId, 0))
    override fun preview(request: OrderRequest) = OrderPreview(1)
    override suspend fun orderCapacity(request: OrderRequest, lastKnown: Long?): OrderCapacity { this.lastKnown.add(lastKnown); requests.add(request); return answer }
    override fun previewOrderModification(orderId: String, entryPrice: Long) = OrderPreview(1)
    override suspend fun modifyOrder(requestId: String, orderId: String, expectedVersion: Long, entryPrice: Long) = TradeResult(false, "unused")
    override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?) = TradeResult(false, "unused")
    override suspend fun placeOrder(requestId: String, request: OrderRequest) = TradeResult(false, "unused")
    override suspend fun closePosition(requestId: String, positionId: String) = TradeResult(false, "unused")
    override suspend fun cancelOrder(requestId: String, orderId: String) = TradeResult(false, "unused")
}

class OrderCapacityUiTest {
    @get:Rule val compose = createComposeRule()
    private val mes = Instrument("MESZ6", "Micro", "Futures", 6, tickValueMicrosPerLot = 1250000, minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0, quantityUnit = "张")
    private val store = MemorySnapshotStore()
    private val cache = OrderCapacityCache(store)
    private val session = CapacitySession()
    private var draft by mutableStateOf(OrderDraft(quantity = "1"))
    private var account by mutableStateOf(AccountSnapshot("A1", 0))
    private var state = QuantityCapacityState()
    private var refresh: (() -> Unit)? = null

    private fun render() = compose.setContent {
        val (capacity, onRefresh) = rememberQuantityCapacity(cache, "broker", session, mes, draft, account, ready = true, localDemo = false)
        state = capacity
        refresh = onRefresh
    }
    private fun awaitChecks(count: Int) {
        compose.waitUntil(5_000) { session.lastKnown.size >= count }
        compose.waitForIdle()
    }

    private fun awaitSettledLimit(maximum: Long) {
        // The cache can publish the server's answer before the refresh coroutine clears the loading state.
        compose.waitUntil(5_000) { state.maximum == maximum && !state.loading }
    }

    @Test fun theLastLimitStaysUntilTheServerAnswersDifferently() {
        render()
        compose.runOnIdle { assertEquals(QuantityCapacityState(message = "正在确认可下单数量", loading = true), state) }
        awaitChecks(1)
        awaitSettledLimit(500L)
        assertFalse(state.loading)
        session.answer = OrderCapacity(message = "账户状态已变化，请刷新数量上限")
        compose.runOnIdle { refresh!!() }
        awaitChecks(2)
        compose.waitUntil(5_000) { !state.loading }
        assertEquals(500, state.maximum, "A failed check is not an answer")
        assertTrue(state.message.orEmpty().contains("上次缓存的上限"))
        assertTrue(state.message.orEmpty().contains("账户状态已变化"))
        assertEquals(listOf(null, 500L), session.lastKnown)
        session.answer = OrderCapacity(300)
        compose.runOnIdle { refresh!!() }
        awaitChecks(3)
        awaitSettledLimit(300L)
        assertEquals(CachedCapacity(300), OrderCapacityCache(store).entries.value.values.single(), "The next launch starts from it")
    }

    @Test fun switchingAccountsUsesTheActiveSessionAndItsOwnCachedCapacity() {
        val first = CapacitySession("A1").apply { answer = OrderCapacity(29700) }
        val second = CapacitySession("A2").apply { answer = OrderCapacity(0, "MaxOrderQtyLimitReached") }
        var active by mutableStateOf(first)
        val nnq = mes.copy(symbol = "NNQZ6")
        compose.setContent {
            state = rememberQuantityCapacity(cache, "broker", active, nnq, draft, active.state.value, true, false).first
        }
        compose.waitUntil(5_000) { first.requests.isNotEmpty() && state.maximum == 29700L }
        assertEquals("NNQZ6", first.requests.last().symbol)
        compose.runOnIdle { active = second }
        compose.waitUntil(5_000) { second.requests.isNotEmpty() && state.maximum == 0L }
        assertEquals("NNQZ6", second.requests.last().symbol)
        assertEquals(null, second.lastKnown.first(), "A different account's capacity must not be reused")
        compose.runOnIdle { active = first }
        compose.waitUntil(5_000) { first.requests.size >= 2 && state.maximum == 29700L }
        assertTrue(cache.entries.value.keys.any { it.contains("/A1/NNQZ6/") })
        assertTrue(cache.entries.value.keys.any { it.contains("/A2/NNQZ6/") })
    }

    @Test fun aCachedZeroIsIdentifiedWhenRefreshCannotConfirmIt() {
        session.answer = OrderCapacity(0, "券商试算拒绝 1 张（MaxPosLimitReached）")
        render()
        awaitChecks(1)
        awaitSettledLimit(0L)
        session.answer = OrderCapacity(message = "报价不可用")
        compose.runOnIdle { refresh!!() }
        awaitChecks(2)
        compose.waitUntil(5_000) { !state.loading && state.message.orEmpty().contains("上次缓存") }
        assertEquals(0L, state.maximum, "Failed verification must not silently bypass the earlier limit")
        assertTrue(state.message.orEmpty().contains("报价不可用"))
        session.answer = OrderCapacity(100)
        compose.runOnIdle { refresh!!() }
        awaitChecks(3)
        awaitSettledLimit(100L)
        assertNull(state.message)
    }

    @Test fun hyperpropNeverUsesPersistedCapacityAndRechecksRuleChanges() {
        val broker = "hyperprop-personal"
        val key = OrderCapacityCache.key(broker, session.account.id, mes.symbol, draft.side)
        kotlinx.coroutines.runBlocking { cache.put(key, CachedCapacity(9_900, "old")) }
        session.answer = OrderCapacity(500, "current")
        compose.setContent {
            state = rememberQuantityCapacity(cache, broker, session, mes, draft, account, ready = true, localDemo = false).first
        }
        compose.runOnIdle { assertNull(state.maximum, "A previous portfolio's capacity must not be shown") }
        awaitChecks(1)
        compose.waitUntil(5_000) { state.maximum == 500L }
        assertNull(session.lastKnown.single())
        assertEquals(9_900L, cache.entries.value[key]?.maximum, "Dynamic capacity is not persisted")

        session.answer = OrderCapacity(message = "rule unavailable")
        compose.runOnIdle { account = account.copy(orderCapacityRevision = "changed-rule") }
        awaitChecks(2)
        compose.waitUntil(5_000) { !state.loading && state.message == "rule unavailable" }
        assertNull(state.maximum, "An unavailable rule must not reuse the old result")
    }

    @Test fun hyperpropEstimatedLimitIsVisibleOnTheOrderForm() {
        val snapshot = AccountSnapshot("A1", 0,
            positions = listOf(Position("p", "MESZ6", Side.BUY, 300, 5_000_000_000, 0, marginMicros = 0)),
            orders = listOf(PendingOrder("o", OrderRequest("MESZ6", Side.BUY, OrderKind.LIMIT, 300, 5_000_000_000), 0)))
        val estimate = hyperpropOrderCapacity(HyperpropAccountDetails(maxContracts = "1", microRatio = "10"), snapshot,
            OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100))
        assertEquals(400L, estimate.maximumLotsHundredths)
        compose.setContent { TradingTheme { Box(Modifier.requiredSize(360.dp, 820.dp)) {
            OrderForm(mes, Quote(5_000_000_000, 5_000_250_000, 1), BrokerCapabilities(),
                OrderDraft(quantity = "1"), {}, null, false, {},
                capacity = QuantityCapacityState(estimate.maximumLotsHundredths, estimate.message), onRefreshCapacity = {})
        } } }
        compose.onNodeWithTag("order-quantity-capacity").assertTextContains("最多 4 张", substring = true)
        compose.onNodeWithTag("order-quantity-capacity").assertTextContains("TL 规则可能更严格", substring = true)
        val output = File("../artifacts/hyperprop-capacity/order-form.png").also { it.parentFile.mkdirs() }
        ImageIO.write(compose.onRoot().captureToImage().toAwtImage(), "png", output)
    }

    @Test fun thePlusButtonWorksUntilTheServerGivesALimit() {
        var form by mutableStateOf(OrderDraft(quantity = "1"))
        var capacity by mutableStateOf(QuantityCapacityState(message = "正在确认可下单数量", loading = true))
        compose.setContent { TradingTheme { Box(Modifier.requiredSize(420.dp, 700.dp)) {
            OrderForm(mes, null, BrokerCapabilities(), form, { form = it }, null, false, {}, capacity = capacity, onRefreshCapacity = {})
        } } }
        val plus = compose.onNodeWithTag("quantity-increase")
        for (state in listOf(capacity, QuantityCapacityState(message = "可下单数量暂时无法确认，请刷新"), QuantityCapacityState(0, "当前资金或账户限额不足以开仓"))) {
            compose.runOnIdle { form = OrderDraft(quantity = "1"); capacity = state }
            plus.assertIsEnabled().performClick()
            compose.runOnIdle { assertEquals("2", form.quantity, "$state") }
            compose.onNodeWithTag("quantity-decrease").assertIsEnabled().performClick()
            compose.runOnIdle { assertEquals("1", form.quantity) }
        }
        compose.runOnIdle { form = OrderDraft(quantity = "3"); capacity = QuantityCapacityState(300) }
        plus.assertIsNotEnabled()
    }

    @Test fun aReturningOrderContextShowsItsLimitBeforeTheCheckAnswers() {
        render()
        awaitChecks(1)
        compose.waitUntil(5_000) { state.maximum == 500L }
        session.answer = OrderCapacity(800)
        compose.runOnIdle { draft = draft.copy(side = Side.SELL) }
        compose.runOnIdle { assertNull(state.maximum, "Each side has its own limit"); assertTrue(state.loading) }
        awaitChecks(2)
        assertEquals(500L, session.lastKnown.last(), "The other side's limit is tried first")
        compose.waitUntil(5_000) { state.maximum == 800L }
        session.answer = OrderCapacity(500)
        compose.runOnIdle { draft = draft.copy(side = Side.BUY) }
        compose.runOnIdle {
            assertEquals(500L, state.maximum, "The known upper bound stays visible")
            assertTrue(state.loading, "A cached value must be identified while the broker verifies it")
            assertTrue(state.message.orEmpty().contains("缓存"))
        }
        awaitChecks(3)
        assertEquals(500L, session.lastKnown.last())
    }

    @Test fun onlyPositionsAndOrdersAskTheServerAgainAndTheLimitNeverBlanks() {
        render()
        awaitChecks(1)
        compose.waitUntil(5_000) { state.maximum == 500L }
        compose.runOnIdle { account = account.copy(balanceMicros = 123_000_000, marginMicros = 5, equityMicros = 9) }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        assertEquals(1, session.lastKnown.size, "A balance update alone does not query")
        assertEquals(QuantityCapacityState(500), state)
        compose.runOnIdle { account = account.copy(positions = listOf(Position("p", "MESZ6", Side.BUY, 100, 5_000_000_000, 0, marginMicros = 0))) }
        compose.runOnIdle { assertEquals(500L, state.maximum, "The upper bound stays visible while the check runs") }
        awaitChecks(2)
        assertEquals(500L, session.lastKnown.last())
    }

    @Test fun aSearchStartsFromTheClosestLimitKnown() = kotlinx.coroutines.test.runTest {
        fun key(account: String, symbol: String, side: Side) = OrderCapacityCache.key("b", account, symbol, side)
        fun hint(side: Side = Side.BUY) = cache.hint("b", "A1", "MGCZ6", side)
        assertNull(hint())
        cache.put(key("A2", "MGCZ6", Side.BUY), CachedCapacity(900))
        assertNull(hint(), "Another account says nothing about this one")
        cache.put(key("A1", "MESZ6", Side.BUY), CachedCapacity(200))
        cache.put(key("A1", "MNQZ6", Side.SELL), CachedCapacity(15000))
        assertEquals(15000, hint(), "The account's largest, for an account-wide limit")
        cache.put(key("A1", "MGCZ6", Side.SELL), CachedCapacity(700))
        assertEquals(700, hint(), "The other side of this contract is closer")
        cache.put(key("A1", "MGCZ6", Side.BUY), CachedCapacity(0))
        assertEquals(0, hint(), "This side's own answer comes first")
    }

    @Test fun aCorruptCacheFileIsIgnoredAndAnUnchangedAnswerWritesNothing() = kotlinx.coroutines.test.runTest {
        var writes = 0
        val counted = object : com.unitrading.app.SnapshotStore {
            override fun read(key: String) = "{bad"
            override fun write(key: String, value: String) { writes++ }
        }
        val loaded = OrderCapacityCache(counted)
        assertTrue(loaded.entries.value.isEmpty())
        loaded.put("k", CachedCapacity(100))
        loaded.put("k", CachedCapacity(100))
        assertEquals(1, writes)
    }

    @Test fun sliderUsesTheAccountMaximumAndDisappearsWhenItCannotBeConfirmed() {
        val instrument = Instrument("MES", "Micro", "Futures", 6, tickValueMicrosPerLot = 1250000,
            minLotsHundredths = 100, maxLotsHundredths = Int.MAX_VALUE.toLong() * 100, lotStepHundredths = 100,
            quantityDecimals = 0, quantityUnit = "张")
        var capacity by mutableStateOf(QuantityCapacityState(500))
        var draft by mutableStateOf(OrderDraft(quantity = "1"))
        compose.setContent {
            TradingTheme {
                Box(Modifier.requiredSize(400.dp, 180.dp)) {
                    OrderQuantitySlider(instrument, draft, { draft = it }, true, capacity, {})
                }
            }
        }
        compose.onNodeWithTag("order-quantity-slider").assertIsEnabled().performTouchInput {
            swipe(Offset(width * .1f, centerY), Offset(width * .8f, centerY))
        }
        compose.runOnIdle { assertTrue(draft.quantity.toInt() in 2..5) }
        compose.onNodeWithTag("order-quantity-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        compose.runOnIdle { assertEquals("5", draft.quantity); capacity = QuantityCapacityState(200) }
        compose.onNodeWithText("当前最多 2 张").assertExists()
        compose.runOnIdle { assertEquals("5", draft.quantity) } // A lower cap must not rewrite a user's draft.
        // The over-cap draft already renders at fraction 1; move away before choosing the new maximum.
        compose.onNodeWithTag("order-quantity-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        compose.onNodeWithTag("order-quantity-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        compose.runOnIdle { assertEquals("2", draft.quantity); capacity = QuantityCapacityState(message = "可下单数量未知") }
        compose.onNodeWithTag("order-quantity-slider").assertDoesNotExist()
        compose.onNodeWithText("可下单数量未知").assertExists()
        compose.runOnIdle { capacity = QuantityCapacityState(0) }
        compose.onNodeWithTag("order-quantity-slider").assertDoesNotExist()
        compose.onNodeWithText("当前最多 0 张").assertExists()
    }
}
