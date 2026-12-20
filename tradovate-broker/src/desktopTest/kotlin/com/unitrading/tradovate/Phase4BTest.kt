package com.unitrading.tradovate

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class Phase4BTest {
    private fun FeeFixture.bound(id: Long, timestamp: Long = 1798589000000L) =
        JsonObject(row(id) + mapOf("id" to JsonPrimitive(id + 990), "fillId" to JsonPrimitive(id),
            "orderId" to JsonPrimitive(id), "accountId" to JsonPrimitive(100), "timestamp" to JsonPrimitive(timestamp)))

    @Test fun explicitLegacyLinksSkipDepsAndRevisionsArePerFill() = runTest {
        val f = FeeFixture(this, 4, verifiedHost = null)
        try {
            f.fake.snapshot = JsonObject(f.fake.snapshot + ("fillFees" to JsonArray((1L..4L).map { f.bound(it) })))
            f.connect(); f.settle()
            assertTrue(f.sent.isEmpty())
            val initial = f.fees()
            assertEquals((1L..4L).associateWith(f::expectedFee), initial)
            repeat(100) { f.fake.account.entity("fillFee", f.bound(1)) }
            f.priceRevision = 5
            f.fake.account.entity("fillFee", f.bound(2, 1798589000001L))
            f.fake.account.entity("fillFee", f.bound(2, 1798589000000L))
            f.settle()
            assertTrue(f.sent.isEmpty())
            assertEquals(initial + (2L to f.expectedFee(2)), f.fees())
            assertEquals(initial.getValue(1)!! + f.expectedFee(2), f.trades().single { it.id == "pair-1" }.feesMicros)
            f.fake.account.entity("fillFee", jsonBalance("""{"id":991,"commission":0.5,"timestamp":1798589000002}"""))
            f.settle()
            assertEquals(listOf(1L), f.sent.single().ids)
        } finally { f.stop() }
    }

    @Test fun ambiguousPartialNonUsdAndConflictingLinksCannotSeedAmounts() = runTest {
        val f = FeeFixture(this, 6, verifiedHost = null)
        try {
            val first = f.bound(1)
            val rows = listOf(first, JsonObject(f.bound(2) + ("id" to first.getValue("id"))),
                JsonObject(f.bound(3) - "commission"), JsonObject(f.bound(4) + ("accountId" to JsonPrimitive(101))),
                JsonObject(f.bound(5) + ("commissionCurrencyId" to JsonPrimitive(234))), f.bound(6, 1))
            f.fake.snapshot = JsonObject(f.fake.snapshot + ("fillFees" to JsonArray(rows)))
            f.connect(); f.settle()
            assertEquals((1L..6L).toList(), f.sent.flatMap { it.ids }.sorted())
            assertEquals((1L..6L).associateWith(f::expectedFee), f.fees())
            assertTrue(f.sent.all { it.path.startsWith("fillFee/deps?") })
        } finally { f.stop() }
    }

    @Test fun incompleteItemsWithOrphanCurrencyCannotPublishAPartialSum() = runTest {
        val f = FeeFixture(this, 4)
        try {
            f.respond = { ids -> JsonArray(ids.map { if (it == 1L) JsonObject(f.row(it) - "brokerageFee") else f.row(it) }) }
            f.connect(); f.settle()
            assertNull(f.fees()[1])
            assertNull(f.trades().single { it.id == "pair-1" }.netPnlMicros)
            assertEquals(f.expectedFee(2), f.fees()[2])
            assertEquals(1, f.sent.size)
        } finally { f.stop() }
    }

    @Test fun accountIsolatedEchoesPastWindowKeepConfirmedFinancials() = runTest {
        val f = BalanceFixture(this, 5)
        try {
            f.broker.connect(); f.finishStartup(); f.clear()
            val unaffected = f.storedValues(101)
            for (type in listOf("position", "cashBalance", "fill")) {
                f.change(100, type); f.settle()
                val v = f.versions.getValue(100)
                val event = when (type) {
                    "fill" -> f.fill(100, v)
                    "position" -> f.position(100, 1 + v % 2)
                    else -> f.cash(100)
                }
                val confirmed = f.storedValues(100)
                assertEquals(f.financial(100), confirmed)
                assertEquals(100L, f.sent.single().id)
                f.clear()
                repeat(10) {
                    f.fake.account.entity(type, event)
                    advanceTimeBy(2_100); runCurrent()
                }
                f.settle()
                assertTrue(f.sent.isEmpty(), type)
                assertEquals(confirmed, f.storedValues(100))
                assertEquals(unaffected, f.storedValues(101))
            }
        } finally { f.stop() }
    }

    @Test fun changedPriceStampDeletionRecreationAndSparsePatchesRemainEffective() = runTest {
        val f = BalanceFixture(this, 2)
        try {
            f.broker.connect(); f.finishStartup(); f.clear()
            val raw = f.fill(100, 3)
            val changed = JsonObject(raw + ("price" to JsonPrimitive(5501)))
            val newer = JsonObject(changed + ("timestamp" to JsonPrimitive("2026-10-28T12:36:00Z")))
            for (row in listOf(raw, changed, newer, null, newer, JsonObject(mapOf("id" to newer.getValue("id"))))) {
                if (row == null) f.deleted("fill", raw.long("id")!!) else f.fake.account.entity("fill", row)
                f.settle()
                assertEquals(100L, f.sent.single().id)
                f.clear()
            }
        } finally { f.stop() }
    }

    @Test fun identicalEchoInFlightSharesButNewStateNeedsAnotherRead() = runTest {
        val f = BalanceFixture(this, 2)
        try {
            f.broker.connect(); f.finishStartup(); f.clear()
            f.change(100, "fill")
            advanceTimeBy(2001); runCurrent()
            assertEquals(1, f.active)
            f.fake.account.entity("fill", f.fill(100, 1)); f.settle()
            assertEquals(1, f.sent.size)
            f.change(100, "fill"); advanceTimeBy(2001); runCurrent()
            assertEquals(1, f.active)
            f.change(100, "position"); f.settle()
            assertEquals(List(3) { 100L }, f.sent.map { it.id })
            assertEquals(f.financial(100), f.storedValues(100))
        } finally { f.stop() }
    }
}
