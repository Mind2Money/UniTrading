package com.unitrading.tradovate

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class IncrementalFeeSafetyTest {
    private suspend fun TestScope.fixture(n: Int = 4, items: Boolean = true, diagnostics: Boolean = true,
        block: suspend FeeFixture.() -> Unit) {
        val f = FeeFixture(this, n, organization = !items)
        if (diagnostics) ApiDiagnostics.install(ApiMeter({ currentTime }, backgroundScope) {})
        try { f.block() } finally { f.stop(); ApiDiagnostics.disable() }
    }

    private fun JsonObject.with(key: String, value: Long) = JsonObject(this + (key to JsonPrimitive(value)))
    private fun FeeFixture.timed(id: Long, version: Long) = row(id).with("timestamp", 1770000000000L + version)
    private fun partial(id: Long, version: Long) = buildJsonObject {
        put("id", id); put("commission", 9); put("timestamp", 1770000000000L + version)
    }
    private suspend fun FeeFixture.deleted(type: String, id: Long) {
        fake.account.queue.send("""a[{"e":"props","d":{"entityType":"$type","eventType":"Deleted","entity":{"id":$id}}}]""")
    }

    @Test fun releaseCapabilitiesAreScopedToExactEnvironmentAndHost() {
        val demo = TradovateEnvironment.DEMO
        val live = TradovateEnvironment.LIVE
        val org = TradovateHosts("org.ninjatrader.com", demo.marketHost)
        val config = FeeCapabilities(setOf(FeeHost(demo, demo.host), FeeHost(live, live.host), FeeHost(demo, org.api)))
        assertEquals(FeeEndpoint.ITEMS, config.endpoint(demo, org, null))
        assertEquals(FeeEndpoint.DEPS, config.endpoint(live, org, org.api))
        for (env in TradovateEnvironment.entries) {
            assertEquals(FeeEndpoint.ITEMS, config.endpoint(env, env.defaultHosts, null))
            assertEquals(FeeEndpoint.ITEMS, releaseFeeCapabilities.endpoint(env, env.defaultHosts, null))
            assertEquals(FeeEndpoint.DEPS, releaseFeeCapabilities.endpoint(env, org, env.host))
            assertEquals(FeeEndpoint.ITEMS, releaseFeeCapabilities.endpoint(env, env.defaultHosts, env.host))
        }
        assertEquals(FeeEndpoint.DEPS, releaseFeeCapabilities.endpoint(demo, org, org.api))
        assertEquals(FeeEndpoint.DEPS, config.endpoint(demo, live.defaultHosts, live.host))
        assertEquals(FeeEndpoint.DEPS, config.endpoint(demo, org.copy(api = "host.invalid"), "host.invalid"))
    }

    @Test fun snapshotUsesOnlyUniqueCompleteRawUsdRowsAndPreservesRealZero() = runTest {
        fixture(10) {
            val zero = JsonObject(row(1).mapValues { (key, v) -> if (feeFields.any { it.first == key }) JsonPrimitive(0) else v })
            val snapshot = listOf(zero, row(2), row(3), row(3), row(4).with("commissionCurrencyId", 2),
                row(5).with("otherFee", 2), partial(6, 1), row(7).with("accountId", 888),
                row(8).with("orderId", 2), row(9).with("commission", Long.MAX_VALUE), row(10).with("fillId", 3))
            fake.snapshot = JsonObject(fake.snapshot + ("fillFees" to JsonArray(snapshot)))
            connect(); settle()
            assertEquals((3L..10L).toList(), sent.single().ids)
            assertEquals(0L, fees()[1L])
            assertEquals(expectedFee(2), trades().single { it.id == "pair-1" }.feesMicros)
            assertContains(ApiDiagnostics.summary(), "feeWsApplied=2/2/2")
        }
    }

    @Test fun sparsePushesBeforePairingOnlyReadNewFillsOnDefaultHost() = runTest {
        fixture(n = 38) {
            val snapshot = fake.snapshot
            fun item(key: String, index: Int) = snapshot.getValue(key).jsonArray[index].jsonObject
            fake.snapshot = JsonObject(snapshot + listOf("orders", "fills", "fillPairs").associateWith { JsonArray(emptyList()) })
            connect(); settle()
            assertTrue(sent.isEmpty())
            for (i in 1..38) {
                val sparse = buildJsonObject { put("id", i); put("commission", 0.1) }
                if (i % 3 == 0) fake.account.entity("fillFee", sparse)
                fake.account.entity("order", item("orders", i - 1))
                fake.account.entity("fill", item("fills", i - 1))
                if (i % 3 != 0) fake.account.entity("fillFee", sparse)
                if (i % 2 == 0) fake.account.entity("fillPair", item("fillPairs", i / 2 - 1))
                settle()
                assertEquals(i / 2, sent.size)
                if (i % 2 == 0) assertEquals("fillFee/items?ids=${i - 1},$i", sent.last().path)
            }
            assertEquals((1L..38L).associateWith(::expectedFee), fees())
            assertEquals(19, trades().count { it.netPnlMicros != null })

            val before = fees()
            sent.clear()
            priceRevision++
            val metadata = metadataJob()
            repeat(10) { fake.account.entity("fillFee", partial(7, 1)) }
            settle()
            assertSame(metadata, metadataJob(), "A fee-only correction must not trigger contract hydration")
            assertEquals(listOf(7L), sent.single().ids)
            assertEquals(before + (7L to expectedFee(7)), fees())
        }
    }

    @Test fun staggeredPairsShareOneShortWindowAndUseTheLatestAmounts() = runTest {
        fixture(n = 8) {
            val pairs = fake.snapshot.getValue("fillPairs").jsonArray
            fake.snapshot = JsonObject(fake.snapshot - "fillPairs")
            connect(); settle()
            advanceTimeBy(2_000)
            for ((index, pair) in pairs.withIndex()) {
                fake.account.entity("fillPair", pair.jsonObject)
                advanceTimeBy(5)
                fake.account.entity("fillFee", partial(2L * index + 1, 1))
                runCurrent()
                assertTrue(sent.isEmpty())
            }
            advanceTimeBy(16)
            runCurrent()
            assertEquals((1L..8L).toList(), sent.single().ids)
            settle()
            assertEquals(1, sent.size)
            assertEquals((1L..8L).associateWith(::expectedFee), fees())
            assertEquals(4, trades().count { it.netPnlMicros != null })
        }
    }

    @Test fun legacyIdsRequireRestEvidenceAndAreClearedOnSyncAndDeletion() = runTest {
        fixture(items = false) {
            fun legacy(id: Long, rev: Long) = timed(id, rev).with("id", id + 990)
            fake.snapshot = JsonObject(fake.snapshot + ("fillFees" to JsonArray(listOf(legacy(1, 1)))))
            respond = { JsonArray(listOf(legacy(it.single(), 1))) }
            connect(); settle()
            assertEquals(4, sent.size)
            priceRevision++
            fake.account.entity("fillFee", legacy(1, 2)); settle()
            assertEquals(4, sent.size)
            assertEquals(expectedFee(1), fees()[1])
            fake.account.entity("fillFee", partial(992, 3))
            respond = { JsonArray(listOf(legacy(it.single(), 3))) }
            settle()
            assertEquals(listOf(2L), sent.last().ids)
            assertEquals(expectedFee(1) + expectedFee(2), trades().single { it.id == "pair-1" }.feesMicros)
            deleted("fillFee", 991); settle()
            assertNull(fees()[1])
            assertNull(trades().single { it.id == "pair-1" }.netPnlMicros)
            assertEquals(5, sent.size)
            respond = { JsonArray(listOf(timed(it.single(), 4).with("id", it.single() + 9000))) }
            broker.resynchronize(); settle()
            sent.clear()
            fake.account.entity("fillFee", partial(991, 5)); settle()
            assertEquals(4, sent.size)
            assertEquals(expectedFee(1), fees()[1])
        }
    }

    @Test fun conflictingRecordIdsAreNeverUsedAsReverseKeys() = runTest {
        fixture(items = false) {
            respond = { JsonArray(listOf(timed(it.single(), 1).with("id", 991))) }
            connect(); settle()
            assertContains(ApiDiagnostics.summary(), "feeReadState=INVALID_MAPPING")
            fake.account.entity("fillFee", timed(3, 2).with("id", 991).with("commission", 100)); settle()
            assertEquals(8, sent.size)
            assertEquals((1L..4L).associateWith(::expectedFee), fees())
        }
    }

    @Test fun mergedPartialAndUnknownFieldsCannotBecomeACompleteAmount() = runTest {
        fixture {
            fake.snapshot = JsonObject(fake.snapshot + ("fillFees" to JsonArray(listOf(timed(1, 1)))))
            connect(); settle()
            val gate = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            respond = { started.complete(Unit); gate.await(); JsonArray(listOf(timed(1, 2))) }
            fake.account.entity("fillFee", partial(1, 2))
            withTimeout(3 * 300L) { started.await() }
            assertNull(fees()[1])
            assertNull(trades().first { it.id == "pair-1" }.netPnlMicros)
            assertContains(ApiDiagnostics.summary(), "feeInFlightIds=1")
            gate.complete(Unit); settle()
            assertEquals(expectedFee(1), fees()[1])
            respond = { JsonArray(listOf(timed(1, 3))) }
            fake.account.entity("fillFee", timed(1, 3).with("newFee", 3)); settle()
            assertEquals(listOf(1L, 1L), sent.drop(1).flatMap { it.ids })
            assertEquals(expectedFee(1), fees()[1])
        }
    }

    @Test fun newerWsWinsOverLateRestButOtherBatchMembersCommit() = runTest {
        for (enabled in listOf(true, false)) fixture(diagnostics = enabled) {
            respond = { ids -> JsonArray(ids.map { timed(it, 1) }) }
            connect(); settle()
            val gate = CompletableDeferred<Unit>()
            val captured = CompletableDeferred<Unit>()
            respond = { ids ->
                val old = JsonArray(ids.map { timed(it, 2) })
                captured.complete(Unit)
                gate.await()
                old
            }
            fake.account.entity("fillFee", partial(1, 2))
            fake.account.entity("fillFee", partial(2, 2))
            withTimeout(3 * 300L) { captured.await() }
            priceRevision++
            val fresh = timed(1, 3)
            fake.account.entity("fillFee", fresh)
            fake.account.entity("fillFee", timed(1, 2).with("commission", 55))
            fake.account.entity("fillFee", fresh)
            runCurrent()
            assertEquals(expectedFee(1), fees()[1])
            gate.complete(Unit); settle()
            assertEquals(2, sent.size)
            assertEquals(700002L, fees()[2])
            assertEquals(1400004L, trades().single { it.id == "pair-1" }.feesMicros)
            assertEquals(3599996L, trades().single { it.id == "pair-1" }.netPnlMicros)
            if (enabled) {
                val report = ApiDiagnostics.summary()
                assertContains(report, "feeStaleResponses=2/2/2")
                assertContains(report, "feeWsDuplicate=1/1/1")
                assertContains(report, "feeMode=ITEMS feeBatchSize=50 feeReadState=ACTIVE feePendingIds=0 feeInFlightIds=0")
                assertFalse("tradovateapi.com" in report || "synthetic-fee" in report)
            } else assertEquals("disabled", ApiDiagnostics.summary())
        }
    }

    @Test fun deletedFeeFillAndPairCannotRestoreOldAmounts() = runTest {
        fixture {
            connect(); settle()
            deleted("fillFee", 1); settle()
            assertEquals(1, sent.size)
            assertNull(fees()[1])
            assertNull(trades().single { it.id == "pair-1" }.netPnlMicros)
            fake.account.entity("fillFee", row(1)); settle()
            assertEquals(listOf(1L), sent.last().ids)
            deleted("fill", 2); settle()
            assertFalse(2L in fees())
            assertEquals(listOf("pair-2"), trades().map { it.id })
            deleted("fillPair", 2); settle()
            assertTrue(trades().isEmpty())
            assertEquals(2, sent.size)
        }
    }

    @Test fun multiLegAllocationSurvivesIncrementalCorrection() = runTest {
        fixture(3) {
            connect(); settle()
            priceRevision = 2
            fake.account.entity("fillFee", partial(1, 1)); settle()
            assertEquals(listOf(1L), sent.last().ids)
            val fee = expectedFee(1)
            val first = fee / 2 + 700002L
            val second = fee - fee / 2 + 700003L
            for ((id, expected) in mapOf("pair-1" to first, "pair-2" to second)) {
                val trade = trades().single { it.id == id }
                assertEquals(expected, trade.feesMicros)
                assertEquals(5000000L - expected, trade.netPnlMicros)
            }
        }
    }

    @Test fun throttleStillAllowsCompleteWsButNeverRestOrFallback() = runTest {
        for (items in listOf(false, true)) fixture(items = items) {
            respond = { ids -> JsonArray(ids.map { timed(it, 1) }) }
            connect(); settle()
            sent.clear()
            respond = { throw TradovateRemoteException(429, "mock") }
            fake.account.entity("fillFee", partial(2, 2)); settle()
            assertEquals(1, sent.size)
            sent.clear()
            repeat(100) {
                fake.account.entity("fillFee", partial(2, 3L + it))
                advanceTimeBy(40)
            }
            priceRevision++
            fake.account.entity("fillFee", timed(3, 2)); settle()
            assertEquals(expectedFee(3), fees()[3])
            assertNull(fees()[2])
            assertNull(trades().single { it.id == "pair-1" }.netPnlMicros)
            assertEquals(3599992L, trades().single { it.id == "pair-2" }.netPnlMicros)
            val report = ApiDiagnostics.summary()
            assertContains(report, "feeReadState=RATE_LIMITED")
            assertContains(report, "feePendingIds=1 feeInFlightIds=0")
            assertFalse("feeSkippedDuringCooldown=0/0/0" in report)
            val beforeSync = broker.apiUsage.value.total
            assertEquals(NOT_SENT, assertFailsWith<TradovateRemoteException> { broker.resynchronize() }.status)
            settle()
            assertEquals(beforeSync, broker.apiUsage.value.total)
            assertTrue(sent.isEmpty())
        }
    }

    @Test fun countersExpireAndGaugesAreCurrent() = runTest {
        val meter = ApiMeter({ currentTime }, backgroundScope) {}
        val key = Any()
        meter.feeGauge(key, FeeGauge(FeeEndpoint.DEPS, "RATE_LIMITED", 4, 1, 100))
        meter.feeCount(FeeMetric.CacheHit, 3)
        assertContains(meter.summary(), "feeReadState=RATE_LIMITED")
        advanceTimeBy(59999)
        assertContains(meter.summary(), "feeCacheHit=3/3/3")
        advanceTimeBy(1)
        assertContains(meter.summary(), "feeCacheHit=0/3/3")
        assertContains(meter.summary(), "feeReadState=ACTIVE")
        advanceTimeBy(3540000)
        assertContains(meter.summary(), "feeCacheHit=0/0/3")
        meter.feeGauge(key, null)
        assertFalse("feeSlot=" in meter.summary())
        meter.close()
    }

    @Test fun continuousUpdatesMakeProgressAndConvergeWithoutMultipleWorkers() = runTest {
        fixture {
            var active = 0
            respond = { ids ->
                assertEquals(1, ++active)
                delay(20)
                active--
                complete(ids)
            }
            connect(); settle()
            sent.clear()
            repeat(100) {
                priceRevision++
                fake.account.entity("fillFee", partial(1, it.toLong()))
                advanceTimeBy(8)
            }
            assertTrue(sent.isNotEmpty())
            settle()
            assertTrue(sent.size in 1..10)
            assertTrue(sent.all { it.ids == listOf(1L) })
            assertEquals(expectedFee(1), fees()[1])
            assertEquals(700002L, fees()[2])
        }
    }

    @Test fun accountClosureRetiresCachedAmountsAndReopenRevalidates() = runTest {
        fixture {
            connect(); settle()
            fun status(closed: Boolean) = buildJsonObject { put("id", 100); put("closed", closed) }
            fake.account.entity("account", status(true)); settle()
            assertTrue(fees().isEmpty())
            fake.account.entity("fillFee", timed(1, 10)); settle()
            assertTrue(fees().isEmpty())
            assertEquals(1, sent.size)
            priceRevision++
            fake.account.entity("account", status(false)); settle()
            assertEquals(2, sent.size)
            assertEquals((1L..4L).associateWith(::expectedFee), fees())
        }
    }

    @Test fun unannouncedGlobalRepricingRequiresFullSync() = runTest {
        fixture(100) {
            connect(); settle()
            sent.clear()
            val old = fees()
            priceRevision++
            invalidate(); settle()
            assertEquals(listOf(1L), sent.single().ids)
            assertEquals(old + (1L to expectedFee(1)), fees())
            // The wire never announced rows 2..100. Demonstrate the discrepancy, then require full recovery.
            assertNotEquals(expectedFee(2), fees()[2])
            sent.clear()
            broker.resynchronize(); settle()
            assertEquals((1L..100L).toList(), sent.flatMap { it.ids })
            assertEquals((1L..100L).associateWith(::expectedFee), fees())
            for (trade in trades()) {
                val sell = trade.id.substringAfter('-').toLong() * 2
                val amount = expectedFee(sell - 1) + expectedFee(sell)
                assertEquals(amount, trade.feesMicros)
                assertEquals(5000000L - amount, trade.netPnlMicros)
            }
        }
    }

    @Test fun concurrentUnversionedCorrectionsDoNotInvalidateOtherFlightMembers() = runTest {
        fixture(101) {
            val gate = CompletableDeferred<Unit>()
            var latest = false
            respond = { ids ->
                val result = JsonArray(ids.map { if (it == 1L && latest) row(it).with("commission", 1) else row(it) })
                if (sent.size == 1) gate.await()
                result
            }
            connect(); advanceTimeBy(500)
            latest = true
            List(20) { launch { invalidate() } }.joinAll()
            runCurrent()
            gate.complete(Unit)
            settle()
            assertEquals(4, sent.size)
            assertEquals(2, sent.count { 1L in it.ids })
            assertEquals((2L..101L).toList(), sent.flatMap { it.ids }.filterNot { it == 1L })
            assertEquals(1600000L, fees()[1])
            assertEquals(2699998L, trades().single { it.id == "pair-1" }.netPnlMicros)
        }
    }

    @Test fun staleRestWithOlderVersionLeavesAnUnknownFeeUntilNewEvidence() = runTest {
        fixture {
            respond = { ids -> JsonArray(ids.map { timed(it, 2) }) }
            connect(); settle()
            fake.account.entity("fillFee", partial(1, 3)); settle()
            assertEquals(2, sent.size)
            assertNull(fees()[1])
            assertNull(trades().single { it.id == "pair-1" }.netPnlMicros)
            respond = { ids -> JsonArray(ids.map { timed(it, 4) }) }
            fake.account.entity("fillFee", partial(1, 4)); settle()
            assertEquals(expectedFee(1), fees()[1])
        }
    }

    @Test fun statusAndOwnershipMismatchRemainSanitized() = runTest {
        for (status in listOf(401, 403, 423, 0)) fixture {
            respond = {
                if (status == 0) JsonArray(listOf(row(991)))
                else throw TradovateRemoteException(status, "mock-secret")
            }
            connect(); settle()
            val report = ApiDiagnostics.summary()
            val state = when (status) {
                0 -> "INVALID_MAPPING"
                423 -> "LOCKED"
                else -> "PERMISSION_DENIED"
            }
            assertContains(report, "feeReadState=$state")
            assertFalse("mock-secret" in report)
            assertTrue(fees().isEmpty())
        }
    }
}
