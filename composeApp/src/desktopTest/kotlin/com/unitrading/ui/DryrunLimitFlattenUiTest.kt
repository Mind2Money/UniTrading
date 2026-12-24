package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import com.unitrading.tradovate.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class DryrunLimitFlattenUiTest {
    @Test fun flattenSelectedAtLimit() = checkFlatten(all = false)
    @Test fun flattenAllAtLimit() = checkFlatten(all = true)

    @Test fun repeatedClicksAtLimitSubmitOnce() = checkFlatten(all = false, repeatClicks = true)

    @Test fun flattenAllUnderBothWarnings() = checkFlatten(all = true, highUsage = true)

    private fun checkFlatten(all: Boolean, repeatClicks: Boolean = false, highUsage: Boolean = false) {
        val scope = TestScope()
        val wire = MockTradovateWire()
        val login = TradovateSession(TradovateEnvironment.DEMO, "synthetic-flatten-test-token", null, 42, "test", 4_102_444_800_000)
        val broker = TradovateBroker(login, wire, scope.backgroundScope, now = { 1_798_589_000_000L + scope.currentTime },
            budgets = TradovateRequestBudgets(scope.testScheduler.timeSource))
        // The REST pacer and the dryrun wire timestamps must use the same virtual clock.
        val queue = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(broker)
        queue.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(queue, scope.testScheduler.timeSource)
        val accounts = listOf(100L, 101L)
        fun position(account: Long, lots: Int) = buildJsonObject {
            put("id", account + 800); put("accountId", account); put("contractId", 200)
            put("netPos", lots); put("netPrice", 5500); put("timestamp", "2026-10-28T12:35:00Z")
        }
        wire.snapshot = JsonObject(wire.snapshot + ("positions" to JsonArray(accounts.map { position(it, 1) })))
        val sentAt = mutableListOf<Long>()
        wire.capacityCheck = {
            sentAt += scope.currentTime
            buildJsonObject { put("rejectReason","MaxOrderQtyLimitReached") }
        }
        wire.onOrder = { path, body ->
            assertEquals("order/liquidateposition", path)
            assertEquals(200L, body!!.getValue("contractId").jsonPrimitive.long)
            wire.account.entity("position", position(body.getValue("accountId").jsonPrimitive.long, 0))
        }
        fun probes() = wire.requests.count { it.path == "order/dryrun" }
        fun liquidations() = wire.requests.filter { it.path == "order/liquidateposition" }
            .map { it.body!!.getValue("accountId").jsonPrimitive.long }
        try {
            val setup = scope.async {
                broker.connect()
                val session = broker.openSession("100")
                if (highUsage) {
                    repeat(4500) { broker.refreshDailyPnl("100") }
                    assertEquals(ApiPressure.RED, broker.apiUsage.value.pressure)
                }
                val order = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
                repeat(400) { assertEquals(0L, session.orderCapacity(order).maximumLotsHundredths) }
                assertNull(session.orderCapacity(order).maximumLotsHundredths)
                assertEquals(400, probes())
                assertTrue(sentAt.zipWithNext().all { (a, b) -> b - a >= 1_000L })
                assertEquals(1,wire.requests.count { it.path.startsWith("userAccountPositionLimit/") })
                for (id in accounts) assertEquals(1, broker.openSession(id.toString()).state.value.positions.size)
            }
            // Drive foreground work through 4,500 REST starts and the 400 paced probes.
            // Keep the entire test inside a single rolling hour.
            // Await shared requests on backgroundScope as well as foreground actions.
            while (!setup.isCompleted && scope.currentTime < 3_600_000L) scope.advanceTimeBy(25)
            assertTrue(scope.currentTime < 3_600_000L)
            assertTrue(setup.isCompleted)
            runBlocking { setup.await() }

            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
            // The first catalog entry is an unresolved continuous contract, which never triggers a capacity check.
            runBlocking { assertTrue(runtime.chartPreferences.setLastChart(broker.descriptor.id, "MESZ6", Timeframe.M5)) }
            val expected = if (all) accounts else listOf(100L)
            runDesktopComposeUiTest(width = 1600, height = 1000) {
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                        Box(Modifier.requiredSize(1600.dp, 1000.dp)) { TradingScreen(runtime) }
                    }
                }
                mainClock.advanceTimeBy(600)
                if (highUsage) {
                    assertTrue(broker.apiUsage.value.total > 4500)
                    onNodeWithTag("api-percent").performScrollTo().assertIsDisplayed()
                    onNodeWithTag("api-budget-notice").assertDoesNotExist()
                }
                // A refresh at the limit must not consume more dry runs or block liquidation.
                onNodeWithTag("trade-notice").assertDoesNotExist()
                waitUntil(timeoutMillis = 5_000) {
                    scope.advanceTimeBy(25)
                    onAllNodes(hasTestTag("capacity-refresh") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("capacity-refresh").assertIsEnabled().performClick()
                mainClock.advanceTimeBy(400)
                waitUntil(timeoutMillis = 5_000) {
                    scope.advanceTimeBy(25)
                    onAllNodesWithText("右上角的平仓功能", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText("本次未确认数量上限，可使用右上角的平仓功能。").assertExists()
                onNodeWithTag("trade-notice").assertDoesNotExist()
                onNodeWithText("当前额度 400 / 400", substring = true).assertIsDisplayed()
                fun press(tag: String) {
                    val button = onNodeWithTag(tag).assertIsEnabled()
                    if (!repeatClicks) button.performClick() else {
                        val click = button.fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                        runOnIdle { repeat(10) { click() } }
                    }
                }
                press(if (all) "flatten-all-accounts" else "flatten-selected-account")
                onNodeWithTag("confirm-bulk-flatten").assertIsEnabled()
                assertTrue(liquidations().isEmpty())
                press("confirm-bulk-flatten")
                val count = expected.size
                waitUntil(timeoutMillis = 10_000) {
                    scope.advanceTimeBy(25)
                    onAllNodesWithText("已确认空仓且无挂单 $count / $count 个子账户").fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(expected, liquidations().sorted())
                assertEquals(400, probes())
                assertTrue(scope.currentTime < 3_600_000L)
                for (id in accounts) {
                    assertEquals(id in expected, broker.openSession(id.toString()).state.value.positions.isEmpty())
                }
            }
        } finally {
            broker.disconnect()
            scope.runCurrent()
            scope.backgroundScope.cancel()
            scope.cancel()
        }
    }
}
