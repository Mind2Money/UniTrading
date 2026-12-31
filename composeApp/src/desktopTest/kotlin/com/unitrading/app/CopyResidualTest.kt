package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.nio.file.Files
import kotlin.test.*

/** Drive the actual controller with two offline sessions, including the order of
 * the two independent streams. Quantity in the model is in hundredths. */
class CopyResidualTest {
    private class Pairing {
        val a = Sandbox(CopyAccount("tdv", "A"), tdv, BrokerEnvironment.REMOTE_DEMO)
        val b = Sandbox(CopyAccount("rith", "B"), rith, BrokerEnvironment.RITHMIC_PAPER)
        val g = CopyGroup("pair", "pair", a.key, followers = listOf(
            CopyFollower(b.key, size = CopySize.RATIO, value = 2.0, maxContracts = 100)))
        val setup = CopyTrialSetup(tdv.symbol, g.members().associateWith { 10 })
        val store = MemorySnapshotStore()
        val path = Files.createTempFile("copy-pair", ".lock")
        val ctrl = CopyController(TradingRuntime(store, listOf(a, b)), store, path)
        val state = ctrl.state
        val key = CopyRouteKey(b.key, "MNQH27")
        val short get() = b.state.value.positions.singleOrNull()?.net
        val exits get() = b.state.value.executions.count { it.orderId == "liquidate" }

        suspend fun enter() {
            state.first { it.accounts.size == 2 }
            ctrl.save(g)
            state.first { g in it.groups }
            ctrl.start(g.id, setup)
            state.first { it.routes.size == 2 && g.id in it.active }
            a.fill(-300, symbol = "MNQH7")
            state.first { short == -600L && it.status[b.key]?.contains("同步 · -6 张") == true }
            a.fill(-100, symbol = "MNQH7")
            state.first { short == -200L && it.status[b.key]?.contains("同步 · -2 张") == true }
        }

        suspend fun disconnect() {
            b.market.value = b.market.value.copy(connected = false, tradingReady = false)
            state.first { b.key in it.disconnects && g.id !in it.active }
        }

        fun reconnect() { b.market.value = b.market.value.copy(connected = true, tradingReady = true) }

        suspend fun delayedExit(positionFirst: Boolean) {
            val before = a.state.value
            val close = Execution("final", "MNQH7", Side.BUY, 100, a.price, 55, "flatten")
            val flat = before.copy(positions = emptyList(), orders = emptyList(), executions = before.executions + close)
            a.state.value = if (positionFirst) flat.copy(executions = before.executions)
                else before.copy(executions = flat.executions)
            state.first { it.routes[key]?.mode != CopyRouteMode.READY }
            assertEquals(-200L, short)
            assertEquals(0, exits)
            a.state.value = flat
            state.first { it.routes[key]?.mode == CopyRouteMode.READY && short == null }
            assertEquals(1, exits)
            assertEquals(2, b.sent.size)
        }
    }

    private fun scenario(block: suspend Pairing.() -> Unit) = runBlocking {
        val test = Pairing()
        try {
            withTimeout(15000) {
                test.enter()
                test.block()
            }
        } catch (timeout: TimeoutCancellationException) {
            fail("${test.state.value.routes} · ${test.state.value.logs.take(3)}")
        } finally {
            test.ctrl.close()
            Files.deleteIfExists(test.path)
        }
    }

    @Test fun lateLeaderFillAfterFlatStillClosesExactlyOnce() = scenario { delayedExit(true) }
    @Test fun lateLeaderPositionAfterFillStillClosesExactlyOnce() = scenario { delayedExit(false) }

    @Test fun reconnectClosesAnUnchangedResidualWithoutRearming() = scenario {
        disconnect()
        a.fill(0, symbol = "MNQH7")
        reconnect()
        b.state.first { it.positions.isEmpty() }
        state.first { it.disconnects.containsKey(b.key) && g.id !in it.active }
        a.fill(-100, symbol = "MNQH7")
        delay(400)
        assertEquals(1, exits)
        assertNull(short)
    }

    @Test fun disconnectBetweenFlatAndItsFillKeepsTheVerifiedCycle() = scenario {
        val before = a.state.value
        val fill = Execution("closing", "MNQH7", Side.BUY, 100, a.price, 55, "flatten")
        val flat = before.copy(positions = emptyList(), orders = emptyList(), executions = before.executions + fill)
        a.state.value = flat.copy(executions = before.executions)
        state.first { it.status[b.key]?.contains("主仓与逐笔成交一致") == true }
        disconnect()
        a.state.value = flat
        reconnect()
        b.state.first { it.positions.isEmpty() }
        assertEquals(1, exits)
        assertFalse(g.id in state.value.active)
    }

    @Test fun explicitPauseWhileOfflineInvalidatesAnyExit() = scenario {
        disconnect()
        ctrl.pause(g.id)
        a.fill(0, symbol = "MNQH7")
        reconnect()
        delay(1800)
        assertEquals(-200L, short)
        assertEquals(0, exits)
    }

    @Test fun explicitFollowerPauseWhileOfflineInvalidatesExit() = scenario {
        disconnect()
        ctrl.setFollowerPaused(g.id, b.key, true)
        state.first { it.groups.single().followers.single().paused }
        a.fill(0, symbol = "MNQH7")
        reconnect()
        delay(1200)
        assertEquals(-200L, short)
        assertEquals(0, exits)
    }

    @Test fun reconnectedFollowerWaitsForMatchingExitFillAndCompleteSnapshot() = scenario {
        disconnect()
        val stale = a.state.value
        a.fill(0, symbol = "MNQH7")
        val flat = a.state.value
        a.state.value = flat.copy(executions = stale.executions)
        reconnect()
        delay(950)
        assertEquals(0, exits)
        b.state.value = b.state.value.copy(holdingsComplete = false)
        a.state.value = flat
        delay(350)
        assertEquals(0, exits)
        b.state.value = b.state.value.copy(holdingsComplete = true)
        b.state.first { it.positions.isEmpty() }
        assertEquals(1, exits)
        assertTrue(g.id !in state.value.active)
    }

    @Test fun unconfirmedExitBlocksOtherCopyPathsUntilVerified() = runBlocking {
        val b = Sandbox(CopyAccount("tdv", "B"), tdv, BrokerEnvironment.REMOTE_DEMO)
        b.fill(200)
        var sent = 0
        val session = object : AccountSession by b {
            override suspend fun closePosition(requestId: String, positionId: String): TradeResult {
                sent++
                return TradeResult(false, "unknown", outcome = CommandOutcome.UNKNOWN)
            }
        }
        val exits = CopyExitBook()
        val position = b.state.value.positions.single()
        assertEquals(CommandOutcome.UNKNOWN, exits.close(b.key, session, "route", position).outcome)
        assertFailsWith<IllegalStateException> { exits.close(b.key, session, "group", position) }
        b.state.value = b.state.value.copy(positions = emptyList(), orders = emptyList())
        assertFailsWith<IllegalArgumentException> { exits.requireSettled(b.key, b.state.value) }
        assertEquals(1, sent)
        val fill = Execution("closing", tdv.symbol, Side.SELL, 200, b.price, 5, "exit")
        b.state.value = b.state.value.copy(executions = b.state.value.executions + fill)
        exits.requireSettled(b.key, b.state.value)
        b.fill(100)
        exits.close(b.key, session, "next", b.state.value.positions.single())
        assertEquals(2, sent)
    }

    @Test fun onlyTheRetainedEntryCanExplainAnImmediateSameSizeReopen() = runBlocking {
        val leader = Sandbox(CopyAccount("tdv", "A"), tdv, BrokerEnvironment.REMOTE_DEMO)
        leader.fill(100)
        leader.rest(leader.price)
        val before = leader.endpoint.frame()
        val exits = CopyExitBook()
        val key = CopyRouteKey(leader.key, tdv.symbol)
        val p = requireNotNull(before.position)
        leader.afterClose = { leader.fill(100, "entry") }
        assertTrue(exits.close(leader.key, leader, "first", p).accepted)
        val after = leader.endpoint.frame()
        val tail = after.fills.last()
        val other = after.copy(fills = after.fills.dropLast(1) + tail.copy(orderId = "external"))
        assertFalse(exits.confirmLeaderExit(key, before, other))
        assertFailsWith<IllegalStateException> { exits.close(leader.key, leader, "stale", p) }
        assertTrue(exits.confirmLeaderExit(key, before, after))
        leader.afterClose = {}
        assertTrue(exits.close(leader.key, leader, "second", requireNotNull(after.position)).accepted)
        assertTrue(leader.endpoint.frame().clean())
    }

    @Test fun cancelledExitRetainsItsMarkerUnlessDefinitelyNotSent() = runBlocking {
        val b = Sandbox(CopyAccount("tdv", "B"), tdv, BrokerEnvironment.REMOTE_DEMO)
        b.fill(200)
        var sent = 0
        val session = object : AccountSession by b {
            override suspend fun closePosition(requestId: String, positionId: String): TradeResult {
                if (++sent == 1) return TradeResult(false, "fenced", outcome = CommandOutcome.NOT_SENT)
                throw CancellationException("lost receipt")
            }
        }
        val exits = CopyExitBook()
        val p = b.state.value.positions.single()
        assertEquals(CommandOutcome.NOT_SENT, exits.close(b.key, session, "stale", p).outcome)
        assertFailsWith<CancellationException> { exits.close(b.key, session, "sent", p) }
        assertFailsWith<IllegalStateException> { exits.close(b.key, session, "attempt", p) }
        assertEquals(2, sent)
    }

    @Test fun replacementWithSameNetDuringDisconnectIsNotOurs() = scenario {
        disconnect()
        a.fill(0, symbol = "MNQH7")
        b.fill(0, "other-exit", symbol = "MNQH27")
        b.fill(-200, "other-open", symbol = "MNQH27")
        reconnect()
        delay(1800)
        assertEquals(-200L, short)
        assertEquals(0, exits)
    }
}
