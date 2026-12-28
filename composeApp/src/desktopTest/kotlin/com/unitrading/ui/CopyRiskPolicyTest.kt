package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.*
import kotlin.time.Duration.Companion.minutes

class CopyRiskPolicyTest {
    private class Policy : CopyRiskPolicy {
        var member = true
        val paused = mutableSetOf<String>()
        val reviewed = mutableListOf<RiskCheck>()
        val finished = mutableListOf<TradeResult?>()
        override fun isFollower(broker: BrokerPlugin, id: String) = member && id == "100"
        override fun pauseFollower(broker: BrokerPlugin, id: String) { paused += id }
        override fun room(broker: BrokerPlugin, session: AccountSession, order: OrderRequest) =
            if (session.account.id == "200") 200L else null
        override fun reserve(broker: BrokerPlugin, session: AccountSession, action: RiskCheck): CopyRiskReservation? {
            if (session.account.id != "200") return null
            reviewed += action
            val qty = when (action) {
                is RiskCheck.Place -> action.request.lotsHundredths
                is RiskCheck.Change -> action.lotsHundredths
                else -> null
            }
            require(qty == null || qty <= 200) { "超过跟单组上限" }
            return CopyRiskReservation { finished += it }
        }
    }

    private fun TestScope.controller(broker: RiskFixture, policy: Policy) =
        AccountRiskController(MemorySnapshotStore(), broker.clock, StandardTestDispatcher(testScheduler))
            .apply { copyPolicy.value = policy }

    @Test fun membershipLocksEachRiskWriterUntilRemovalAndRechecksOnRejoin() = runTest {
        val broker = RiskFixture()
        val policy = Policy()
        val risk = controller(broker, policy)
        val child = broker.openSession("100")
        val master = broker.openSession("200")
        assertNull(risk.copyConflict(broker, child, true))
        val limits = AccountOrderLimits(100, setOf("NQ"))
        assertEquals(COPY_RISK_LOCK, risk.configureOrders(broker, "100", limits))
        assertEquals(COPY_RISK_LOCK, risk.configureCooldown(broker, "100", 10, false))
        assertEquals(COPY_RISK_LOCK, risk.configure(broker, "100", RiskLimits(loss = 100_000)))
        assertEquals(COPY_RISK_LOCK, risk.configureBrackets(broker, "100", AccountBrackets(loss = 100_000)))
        assertNull(risk.configureOrders(broker, "200", limits))
        assertNull(risk.copyConflict(broker, master, false))
        assertNotNull(risk.copyConflict(broker, master, true))
        policy.paused += "100"
        assertEquals(COPY_RISK_LOCK, risk.configureOrders(broker, "100", limits))
        risk.withCopyBinding { policy.member = false }
        assertNull(risk.configureOrders(broker, "100", limits))
        assertNotNull(risk.copyConflict(broker, child, true))
        assertNull(risk.configureOrders(broker, "100", AccountOrderLimits()))
        assertNull(risk.configureCooldown(broker, "100", 10, true))
        assertNotNull(risk.copyConflict(broker, child, true))
        assertNull(risk.configureCooldown(broker, "100", null, true))
        assertNull(risk.copyConflict(broker, child, true))
        risk.withCopyBinding { policy.member = true }
        assertEquals(COPY_RISK_LOCK, risk.configureCooldown(broker, "100", 10, true))
    }

    @Test fun activeSoftAndHardLossFreezesBlockEitherRoleEvenBeforeMonitorLatches() = runTest {
        for (hard in listOf(false, true)) {
            val broker = RiskFixture()
            val risk = controller(broker, Policy().apply { member = false })
            val account = broker.openSession("100")
            broker.hold("100", listOf(riskPosition(Side.BUY, 100)))
            assertNull(risk.configureCooldown(broker, "100", 10, hard))
            assertNull(risk.copyConflict(broker, account, false))
            val state = broker.snapshots.getValue("100")
            state.value = state.value.copy(positions = emptyList(), balanceMicros = state.value.balanceMicros - 1)
            assertNotNull(risk.copyConflict(broker, account, false))
            assertNotNull(risk.copyConflict(broker, account, true))
            assertFalse(risk.guard(broker, account).placeOrder("freeze", broker.request).accepted)
            broker.clock.time += 11.minutes
            assertNull(risk.copyConflict(broker, account, false))
            assertNotNull(risk.copyConflict(broker, account, true)) // configured, even after expiry
        }
    }

    @Test fun savedFollowerRejectsOpensAddsReversalsPendingEntriesAndDrawingOrders() = runTest {
        val broker = RiskFixture()
        val policy = Policy()
        val risk = controller(broker, policy)
        val child = risk.guard(broker, broker.openSession("100"))
        val order = broker.request
        for (input in listOf(order, order.copy(fromPositionDrawing = true),
            order.copy(kind = OrderKind.LIMIT, entryPrice = 500_000))) {
            assertEquals(COPY_ENTRY_LOCK, risk.refusal(broker, child, RiskCheck.Place(input)))
            assertFalse(child.placeOrder("manual", input).accepted)
        }
        broker.hold("100", listOf(riskPosition(Side.BUY, 200)),
            listOf(riskOrder("pending", Side.BUY, OrderKind.LIMIT, 100, 540_000)))
        assertFalse(child.placeOrder("add", order).accepted)
        assertFalse(child.placeOrder("reverse", order.copy(side = Side.SELL, lotsHundredths = 300)).accepted)
        assertFalse(child.modifyOrder("move", "pending", 1, 510_000).accepted)
        assertFalse(child.changeOrder("raise", "pending", 1, 510_000, 200).accepted)
        assertTrue(policy.paused.isEmpty())
        assertTrue(broker.events.isEmpty())
        assertTrue(withContext(CopyOrderOrigin) { child.placeOrder("auto", order) }.accepted)
        assertTrue(policy.paused.isEmpty())
    }

    @Test fun reductionRequiresAvailableNetAndRechecksSnapshotAtTheSendFence() = runTest {
        val broker = RiskFixture()
        val policy = Policy()
        val risk = controller(broker, policy)
        val raw = broker.openSession("100")
        val child = risk.guard(broker, object : AccountSession by raw {
            override suspend fun placeOrder(requestId: String, request: OrderRequest): TradeResult {
                assertTrue("100" in policy.paused)
                assertNull(currentCoroutineContext()[CopyOrderOrigin.Key])
                val fence = assertNotNull(currentCoroutineContext()[CopyWriteFence])
                assertTrue(fence.allowsSend())
                broker.hold("100")
                assertFalse(fence.allowsSend())
                return TradeResult(false, "position closed", outcome = CommandOutcome.NOT_SENT)
            }
        })
        val exit = broker.request.copy(side = Side.SELL)
        val held = riskPosition(Side.BUY, 100)
        broker.hold("100", listOf(held), listOf(riskOrder("pending", Side.SELL, OrderKind.LIMIT, 100, 560_000)))
        assertFalse(child.placeOrder("too-many", exit).accepted)
        assertTrue(policy.paused.isEmpty())
        assertTrue(child.cancelOrder("cancel", "pending").accepted)
        assertTrue("100" in policy.paused)
        policy.paused.clear()
        assertEquals(CommandOutcome.NOT_SENT, child.placeOrder("reduce", exit).outcome)
        broker.hold("100", listOf(held))
        policy.paused.clear()
        assertTrue(child.closePosition("close", held.id).accepted)
        assertTrue("100" in policy.paused)
    }

    @Test fun staleCopyWritesCannotModifyOrCloseAfterPauseAndBulkExitRemainsAvailable() = runTest {
        val broker = RiskFixture()
        val policy = Policy()
        val risk = controller(broker, policy)
        val child = risk.guard(broker, broker.openSession("100"))
        val held = riskPosition(Side.BUY, 100)
        broker.hold("100", listOf(held))
        withContext(CopyOrderOrigin + CopyWriteFence { false }) {
            assertEquals(CommandOutcome.NOT_SENT, child.modifyProtection("sl", held.id, 1, 540_000, null).outcome)
            assertEquals(CommandOutcome.NOT_SENT, child.closePosition("exit", held.id).outcome)
        }
        assertTrue(broker.events.isEmpty())
        assertTrue(policy.paused.isEmpty())
        val outcomes = risk.flattenAccounts(BrokerRegistry(listOf(broker)), listOf(FlattenTarget(broker, child.account)))
        assertTrue(outcomes.single().confirmed)
        assertTrue("100" in policy.paused)
        assertEquals(listOf("close:held"), broker.events)
    }

    @Test fun masterChecksPlacementAndQuantityChangeAndReleasesOnlyAfterReceipt() = runTest {
        val broker = RiskFixture()
        val policy = Policy()
        val risk = controller(broker, policy)
        val raw = broker.openSession("200")
        val sent = CompletableDeferred<Unit>()
        val ack = CompletableDeferred<TradeResult>()
        val master = risk.guard(broker, object : AccountSession by raw {
            override suspend fun placeOrder(requestId: String, request: OrderRequest): TradeResult {
                sent.complete(Unit)
                return ack.await()
            }
        })
        val tooLarge = broker.request.copy(lotsHundredths = 300)
        assertNotNull(risk.refusal(broker, master, RiskCheck.Place(tooLarge)))
        assertTrue(policy.reviewed.isEmpty())
        assertFalse(master.placeOrder("over", tooLarge).accepted)
        broker.hold("200", orders = listOf(riskOrder("buy", Side.BUY, OrderKind.LIMIT, 100, 540_000)))
        assertFalse(master.changeOrder("raise", "buy", 1, 540_000, 300).accepted)
        val pending = async { master.placeOrder("valid", broker.request) }
        sent.await()
        assertNotNull(risk.withCopyBinding { risk.copyConflict(broker, master, false) })
        assertTrue(policy.finished.isEmpty())
        val receipt = TradeResult(true, "submitted", "broker-id")
        ack.complete(receipt)
        assertEquals(receipt, pending.await())
        assertEquals(receipt, policy.finished.single())
        assertNull(risk.copyConflict(broker, master, false))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun settingsLockUpdatesWithoutReopeningTheWindow() =
        runDesktopComposeUiTest(width = 1280, height = 850) {
            val broker = RiskFixture()
            val policy = Policy()
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker))
            val risk = runtime.accountRisk
            risk.copyPolicy.value = policy
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingTheme {
                        SettingsPage(runtime, broker, "100", broker.market.value, false,
                            {}, {}, {}, {}, {}, {}, {}, {})
                    }
                }
            }
            onNodeWithTag("settings-nav-SETTINGS_TRADING").performScrollTo().performClick()
            onNodeWithTag("copy-risk-locked").performScrollTo().assertIsDisplayed()
            onNodeWithTag("edit-account-order-limits").assertDoesNotExist()
            onNodeWithTag("edit-loss-cooldown").assertDoesNotExist()
            runOnIdle { runBlocking { risk.withCopyBinding { policy.member = false } } }
            onNodeWithTag("edit-account-order-limits").performScrollTo().assertIsEnabled()
            onNodeWithTag("edit-loss-cooldown").performScrollTo().assertIsEnabled()
            runOnIdle { runBlocking { risk.withCopyBinding { policy.member = true } } }
            onNodeWithTag("copy-risk-locked").performScrollTo().assertIsDisplayed()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test fun masterRiskTicketClampsLocallyAndRechecksTheSubmittedSize() =
        runDesktopComposeUiTest(width = 1440, height = 960) {
            val broker = RiskFixture(children = listOf(AccountInfo("200", "模拟主账户")))
            val policy = Policy()
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
            runtime.accountRisk.copyPolicy.value = policy
            runBlocking { runtime.tradingPreferences.setDesktopOrderMode(DesktopOrderMode.FLOATING) }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingScreen(runtime)
                }
            }
            if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performClick()
            if (onAllNodesWithTag("ticket-mode-risk").fetchSemanticsNodes().isEmpty()) onNodeWithTag("rail-order").performClick()
            onNodeWithTag("ticket-mode-risk").performScrollTo().performClick()
            onNodeWithTag("risk-preset-1").performScrollTo().performClick()
            onNodeWithTag("ticket-limit").performScrollTo().performTextReplacement("10")
            onNodeWithTag("order-sl-unit").performScrollTo().performClick()
            onNodeWithTag("order-sl-TICKS").performClick()
            onNodeWithTag("order-sl").performScrollTo().performTextReplacement("20")
            onNodeWithTag("order-risk-sized-quantity").assertTextContains("2 张")
            assertTrue(policy.reviewed.isEmpty())
            onNodeWithTag("review-order").assertIsEnabled().performClick()
            onNodeWithTag("confirm-action").performClick()
            waitUntil(timeoutMillis = 5000) { broker.placed.size == 1 }
            assertEquals(200L, broker.placed.single().lotsHundredths)
            assertEquals(1, policy.reviewed.size)
        }
}
