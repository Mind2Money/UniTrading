package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*

/** No broker connection. Use the real manual command guard and a fake broker send fence. */
class CopyLiveGateTest {
    private val buy = OrderRequest("NQH7", Side.BUY, OrderKind.MARKET, 100)
    private val notSent = TradeResult(false, "test", outcome = CommandOutcome.NOT_SENT)

    private inner class Pairing(
        leaderEnv: BrokerEnvironment = BrokerEnvironment.LIVE,
        childEnv: BrokerEnvironment = BrokerEnvironment.RITHMIC_LIVE,
    ) {
        val a = Sandbox(CopyAccount("tdv", "a"), tdv, leaderEnv)
        val b = Sandbox(CopyAccount("rithmic", "b"), rith, childEnv)
        val group = CopyGroup("g", "G", a.key, followers = listOf(CopyFollower(b.key)))
        val risk = AccountRiskController(MemorySnapshotStore())
        fun cap(s: Sandbox, max: Int = 2) = CopyCapacity(max, "mock", 1, unit = "Mini",
            liveBalanceMicros = s.state.value.balanceMicros.takeIf { s.descriptor.environment.live })
        val view = MutableStateFlow(CopyView(groups = listOf(group), active = setOf("g"),
            runningFollowers = mapOf("g" to setOf(b.key)),
            trialSetups = mapOf("g" to CopyTrialSetup("NQH7", mapOf(a.key to 10, b.key to 10))),
            capacities = mapOf(a.key to cap(a), b.key to cap(b))))
        var trials = 0
        var writes = 0
        var nextMax = 2
        var trial: suspend () -> Unit = {}
        var onWrite: () -> Unit = {}
        val policy = DesktopCopyPolicy(BrokerRegistry(listOf(a, b)), view, { _, _, _ -> }, { _, _, _ -> }) {
            trials++
            trial()
            view.value = view.value.copy(capacities = mapOf(a.key to cap(a, nextMax), b.key to cap(b, nextMax)))
        }
        init { risk.copyPolicy.value = policy }
        val leader = risk.guard(a, object : AccountSession by a {
            private suspend fun send(): TradeResult {
                val fence = currentCoroutineContext()[CopyWriteFence]
                onWrite()
                if (fence == null || fence.allowsSend()) writes++
                // Keep this fake reusable without leaving fictitious orders in the book.
                return notSent
            }
            override suspend fun placeOrder(requestId: String, request: OrderRequest) = send()
            override suspend fun changeOrder(requestId: String, orderId: String, expectedVersion: Long, price: Long,
                                             lotsHundredths: Long) = send()
        })
        fun change(s: Sandbox) {
            s.state.value = s.state.value.let { it.copy(balanceMicros = it.balanceMicros + 10) }
        }
    }

    @Test fun cashChangeCanRaiseOrLowerTheCeilingBeforeTheOrderIsSent() = runBlocking {
        with(Pairing()) {
            leader.placeOrder("one", buy)
            assertEquals(0, trials)
            change(a)
            assertEquals(200L, policy.room(a, leader, buy)) // unchanged follower still limits the group
            change(b)
            assertNull(policy.room(a, leader, buy))
            nextMax = 3
            leader.placeOrder("two", buy.copy(lotsHundredths = 300))
            assertEquals(1, trials)
            assertEquals(2, writes)
            change(b)
            nextMax = 1
            leader.placeOrder("three", buy.copy(lotsHundredths = 200))
            assertEquals(2, trials)
            assertEquals(2, writes)
            leader.placeOrder("four", buy)
            assertEquals(2, trials)
            assertEquals(3, writes)
        }
    }

    @Test fun demoAndPausedMembersDoNotStartLiveTrials() = runBlocking {
        for (env in listOf(BrokerEnvironment.REMOTE_DEMO, BrokerEnvironment.LIVE)) {
            with(Pairing(env, if (env.live) BrokerEnvironment.RITHMIC_LIVE else BrokerEnvironment.RITHMIC_PAPER)) {
                if (env.live) view.value = view.value.copy(runningFollowers = emptyMap())
                else change(a)
                change(b)
                leader.placeOrder("new", buy)
                assertEquals(0, trials)
                assertEquals(1, writes)
            }
        }
    }

    @Test fun unconfirmedBalanceBlocksNewExposureButNeverBlocksAConfirmedExit() = runBlocking {
        with(Pairing()) {
            b.state.value = b.state.value.copy(balanceConfirmed = false)
            assertEquals(CommandOutcome.NOT_SENT, leader.placeOrder("open", buy).outcome)
            assertEquals(0, writes)
            a.fill(100)
            leader.placeOrder("exit", buy.copy(side = Side.SELL))
            assertEquals(1, writes)
            assertEquals(0, trials)
        }
    }

    @Test fun increaseOfWorkingOrderNeedsACheckButReducingDoesNot() = runBlocking {
        with(Pairing()) {
            a.rest(a.price, 100L)
            change(a)
            leader.changeOrder("inc", "entry", 1, a.price, 200L)
            assertEquals(1, trials)
            assertEquals(1, writes)
            a.rest(a.price, 200L)
            change(a)
            leader.changeOrder("dec", "entry", 1, a.price, 100L)
            assertEquals(1, trials)
            assertEquals(2, writes)
        }
    }

    @Test fun lateBalanceChangeInvalidatesTheWireFence() = runBlocking {
        with(Pairing()) {
            onWrite = { change(b) }
            leader.placeOrder("attempt", buy)
            assertEquals(0, writes)
            assertEquals(0, trials)
            assertEquals(0L, policy.reservations.outstanding(a.key, a.state.value))
        }
    }

    @Test fun trialFailureBlocksGrowthWithoutReusingStaleCash() = runBlocking {
        with(Pairing()) {
            change(b)
            trial = { error("unavailable") }
            assertEquals(CommandOutcome.NOT_SENT, leader.placeOrder("first", buy).outcome)
            assertEquals(0, writes)
            assertEquals(1, trials)
            trial = {}
            leader.placeOrder("second", buy)
            assertEquals(1, writes)
            assertEquals(2, trials)
        }
    }

    @Test fun checkingCashLeavesCancellationAvailableAndPauseInvalidatesTheRequest() = runBlocking {
        withTimeout(5000) {
            with(Pairing()) {
                a.rest(a.price)
                val started = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                change(a)
                trial = { started.complete(Unit); resume.await() }
                val pending = async { leader.placeOrder("growth", buy) }
                started.await()
                assertTrue(leader.cancelOrder("cancel", "entry").accepted)
                view.value = view.value.copy(active = emptySet())
                resume.complete(Unit)
                assertEquals(CommandOutcome.NOT_SENT, pending.await().outcome)
                assertEquals(0, writes)
                assertEquals(1, trials)
            }
        }
    }
}
