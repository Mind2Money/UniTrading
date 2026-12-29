package com.unitrading.app

import com.unitrading.broker.AccountSnapshot
import com.unitrading.broker.OrderKind
import com.unitrading.broker.OrderRequest
import com.unitrading.broker.OrderRole
import com.unitrading.broker.PendingOrder
import com.unitrading.broker.Position
import com.unitrading.broker.Side
import kotlin.test.*

class CopyQuotaTest {
    private val leader = CopyAccount("tdv", "a")
    private val child = CopyAccount("rithmic", "b")
    private val leg = CopyFollower(child, maxContracts = COPY_QTY_CEILING)
    private val group = CopyGroup(name = "g", master = leader, followers = listOf(leg))
    private val setup = CopyTrialSetup("NQH7", mapOf(leader to 10, child to 5))
    private val pool = mapOf(
        leader to CopyCapacity(2, "TDV", 1, unit = "Mini"),
        child to CopyCapacity(3, "RMS", 1, unit = "Mini"),
    )

    @Test fun classifyExactProductsAcrossDatedCodes() {
        for (code in listOf("MNQH7", "mnqh27", "MESZ2027", "M2KU7", "SILK7", "M6EM27", "MGCJ7", "MCLF7", "2YYH7", "MYM"))
            assertTrue(isCopyMicro(code), code)
        for (code in listOf("NQH27", "MYSTERYM7", "XMESH7", "MNQ-other", "NNQH7", "ESZ7", "MGCQ7X", "GCQ7"))
            assertFalse(isCopyMicro(code), code)
    }

    @Test fun trialPeersPreserveTheExactExpiryInBothDirections() {
        for ((mini, micro) in listOf(
            "NQH7" to "MNQH7", "ESZ27" to "MESZ27", "RTYU2027" to "M2KU2027",
            "SIK7" to "SILK7", "6EM27" to "M6EM27", "CLG7" to "MCLG7", "EMDH7" to "MMCH7",
        )) {
            assertEquals(micro, copyTrialPeer(mini), mini)
            assertEquals(mini, copyTrialPeer(micro), micro)
        }
        assertEquals("NQH27", copyTrialPeer("mnqh27"))
        for (symbol in listOf("NQ", "@MNQ", "@MNQH7", "MNQH777", "MNQA7", "MNQH7F", "XMESH7",
            "NNQH7", "QOJ7", "QMG7", "E7H7", "2YYH7", "MIRH7", "SIRH7", "6IH7", "")) {
            assertNull(copyTrialPeer(symbol), symbol)
        }
    }

    @Test fun summaryAndOrderTicketUseTheSameWeightAndRawCap() {
        val q = CopyQuota(7, 2200L, rawCapacity = 500L)
        assertEquals(200L, q.remaining(7L, 500L, 100L))
        assertEquals(q.remaining("NQH7", 500L, 100L), q.remaining(7L, 500L, 100L))
        assertEquals(400L, q.remaining(1L, 500L, 100L))
        assertEquals(q.remaining("MNQH7", 500L, 100L), q.remaining(1L, 500L, 100L))
        assertEquals(0L, q.remaining(0L, 0L))
    }

    @Test fun mixedPositionsAndOpenOrdersArePricedSeparatelyForEachAccount() {
        val quotas = assertNotNull(group.quotas(pool, setup))
        fun room(symbol: String, s: AccountSnapshot) = quotas.values.minOf { q ->
            q.remaining(symbol, assertNotNull(q.usage(s)).total)
        }
        val empty = AccountSnapshot("a", 100)
        assertEquals(200L, room("NQH7", empty))
        assertEquals(1500L, room("MNQH7", empty))
        val mini = Position("p", "ESH7", Side.SELL, 100L, 5000L, 1L, marginMicros = 0L)
        val micro = mini.copy(id = "q", symbol = "MNQH7", side = Side.BUY, lotsHundredths = 400L)
        val stop = PendingOrder("sl", OrderRequest("ESH7", Side.BUY, OrderKind.STOP, 100L, 5010L), 0L,
            role = OrderRole.STOP_LOSS, positionId = "p")
        val held = empty.copy(positions = listOf(mini, micro), orders = listOf(stop))
        assertEquals(0L, room("ESM7", held))
        assertEquals(600L, room("MESM7", held))
        val partial = PendingOrder("entry", OrderRequest("MESH7", Side.SELL, OrderKind.LIMIT, 400L, 5000L),
            0L, filledLotsHundredths = 100L)
        val working = held.copy(orders = listOf(stop, partial))
        assertEquals(300L, room("MNQM7", working))
        assertEquals(0L, room("NQM7", working))
        val quota = quotas.getValue(leader)
        assertEquals(0L, quota.remaining("MNQM7", assertNotNull(quota.usage(working)).total + 300L))
        assertNull(quota.usage(working.copy(holdingsComplete = false)))
    }

    @Test fun aMicroTrialAndAnRmsMiniLimitDoNotUseTheSameSourceUnit() {
        val trial = CopyCapacity(23, "TDV", 1, unit = "Micro")
        val raw = assertNotNull(trial.quota("MNQH7", 10))
        assertEquals(2300L, raw.capacity)
        assertEquals(200L, raw.remaining("NQH27", 0L))
        assertEquals(300L, raw.remaining("MNQH27", 2000L))
        val rms = CopyCapacity(4, "RMS", 1, unit = "Mini", productMax = 27)
        assertEquals(2700L, assertNotNull(rms.quota("MNQH27", 10)).capacity)
        assertEquals(2000L, assertNotNull(rms.quota("MNQH27", 5)).capacity)
        assertEquals(3000L, assertNotNull(rms.copy(productMax = 3).quota("NQH27", 10)).capacity)
        assertEquals(2300L, assertNotNull(trial.quota("MNQH7", 5)).capacity)
    }

    @Test fun pausedAndFractionalSizingKeepTheSmallestUnscaledLimit() {
        fun projected(multiple: Double) = assertNotNull(
            group.copy(followers = listOf(leg.copy(size = CopySize.RATIO, value = multiple, paused = true)))
                .quotas(pool, setup)
        ).getValue(child)
        val old = group.copy(followers = listOf(leg.copy(size = CopySize.RATIO, value = 0.1, paused = true)))
        old.validateStored(listOf(old))
        assertTrue(old.needsReview)
        assertFails { old.validate(listOf(old)) }
        assertNull(old.quotas(pool, setup))
        assertEquals(1500L, projected(1.0).capacity)
        assertEquals(1000L, projected(1.5).capacity)
        assertEquals(100L, projected(2.0).remaining("NQH7", 0L))
        assertEquals(700L, projected(2.0).remaining("MNQH7", 0L))
        assertEquals(200L, projected(2.0).remaining("MNQH7", 500L))
    }

    @Test fun legacyCapRemainsAnIndependentCountOfRawContracts() {
        val f = leg.copy(maxContracts = 4, size = CopySize.RATIO, value = 2.0)
        val quota = assertNotNull(group.copy(followers = listOf(f)).quotas(pool, setup)).getValue(child)
        assertEquals(200L, quota.rawCapacity)
        assertEquals(100L, quota.remaining("MNQH7", 500L, 100L))
        assertEquals(0L, quota.remaining("MNQH7", 200L, 200L))
        assertEquals(0L, quota.remaining("NQH7", 500L, 100L))
        assertEquals(200L, quota.remaining("MNQH7", 0L))
    }

    @Test fun invalidRatioOrUnconfirmedCapacityBlocksProjection() {
        assertNull(group.quotas(pool - child, setup))
        assertNull(group.quotas(pool, setup.copy(ratios = setup.ratios - leader)))
        for (ratio in listOf(-1, 0, 101))
            assertNull(group.quotas(pool, setup.copy(ratios = setup.ratios + (child to ratio))))
        val stale = pool.getValue(child)
        for (entry in listOf(stale.copy(valid = false), stale.copy(max = 0), stale.copy(productMax = 0), stale.copy(unit = "unknown")))
            assertNull(group.quotas(pool + (child to entry), setup))
        assertNull(group.copy(followers = listOf(leg.copy(size = CopySize.FIXED))).quotas(pool, setup))
    }
}
