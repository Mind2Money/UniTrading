package com.unitrading.tradovate

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class FeeReadSafetyTest {
    private suspend fun TestScope.checkFixture(n: Int = 101, verified: String? = TradovateEnvironment.DEMO.host,
        block: suspend FeeFixture.() -> Unit) {
        val f = FeeFixture(this, n, verifiedHost = verified)
        try { f.block() } finally { f.stop(); ApiDiagnostics.disable() }
    }

    @Test fun explicitHostOnlyAndLegacyMasterIdBinding() = runTest {
        for (host in listOf(null, TradovateEnvironment.LIVE.host, "*.tradovateapi.com")) checkFixture(2, host) {
            respond = { ids -> JsonArray(listOf(JsonObject(row(ids.single()) + ("id" to JsonPrimitive(990 + ids.single()))))) }
            connect(); settle()
            assertEquals(listOf("fillFee/deps?masterid=1", "fillFee/deps?masterid=2"), sent.map { it.path })
            assertEquals(1400003L, trades().single().feesMicros)
        }
    }

    @Test fun mismatchedUnexpectedDuplicateOrMissingKeysCannotPolluteTheCache() = runTest {
        for (mode in listOf("legacy", "foreign", "duplicate", "absent", "decimal", "wrongFill", "wrongAccount")) {
            checkFixture {
                respond = { ids ->
                    val rows = ids.map(::row).toMutableList()
                    rows[0] = when (mode) {
                        "legacy" -> row(991)
                        "foreign" -> row(51)
                        "duplicate" -> rows[1]
                        "absent" -> JsonObject(rows[0] - "id")
                        "decimal" -> JsonObject(rows[0] + ("id" to JsonPrimitive(1.5)))
                        "wrongFill" -> JsonObject(rows[0] + ("fillId" to JsonPrimitive(2)))
                        "wrongAccount" -> JsonObject(rows[0] + ("accountId" to JsonPrimitive(999)))
                        else -> error("unknown scenario")
                    }
                    JsonArray(rows)
                }
                connect(); settle()
                assertEquals(1, sent.size, mode)
                assertTrue(fees().isEmpty(), mode)
                assertTrue(trades().all { it.netPnlMicros == null }, mode)
            }
        }
    }

    @Test fun missingZeroNonUsdOverflowAndCorrections() = runTest {
        checkFixture(10) {
            respond = {
                JsonArray(listOf(row(2), row(3), row(4), row(6), row(8), row(10),
                    buildJsonObject { put("id", 5); put("commission", 0) },
                    JsonObject(row(7) + ("commissionCurrencyId" to JsonPrimitive(2))),
                    JsonObject(row(9) + ("commission" to Json.parseToJsonElement("9223372036854.775807")))))
            }
            connect(); settle()
            assertNull(fees()[1])
            assertEquals(0L, fees()[5])
            assertNull(fees()[7])
            assertNull(fees()[9])
            assertEquals(2, trades().count { it.netPnlMicros != null })
            assertEquals(expectedFee(6), trades().single { it.id == "pair-3" }.feesMicros)
            respond = { complete(it) }
            priceRevision++
            invalidate()
            broker.resynchronize() // all fixture amounts, including the missing and invalid ones, changed
            settle()
            assertTrue(trades().all { it.netPnlMicros != null })
            assertEquals(expectedFee(1), fees()[1])
            assertEquals(2, sent.size)
        }
    }

    @Test fun unauthorizedInactiveAndUnpairedFillsAreExcluded() = runTest {
        checkFixture(8) {
            fun change(key: String, id: Int, field: String, value: JsonPrimitive) {
                val list = fake.snapshot.getValue(key).jsonArray.map {
                    if (it.jsonObject.long("id") == id.toLong()) JsonObject(it.jsonObject + (field to value)) else it
                }
                fake.snapshot = JsonObject(fake.snapshot + (key to JsonArray(list)))
            }
            change("orders", 1, "accountId", JsonPrimitive(999))
            change("orders", 2, "accountId", JsonPrimitive(999))
            change("fills", 3, "active", JsonPrimitive(false))
            change("fillPairs", 3, "active", JsonPrimitive(false))
            connect(); settle()
            assertEquals(listOf(4L, 7L, 8L), sent.single().ids)
            assertEquals("pair-4", trades().single().id)
        }
    }

    @Test fun diagnosticsShowOnlyTheCanonicalRouteAndDontChangeAmounts() = runTest {
        for (enabled in listOf(false, true)) checkFixture {
            if (enabled) ApiDiagnostics.install(ApiMeter({ currentTime }, backgroundScope) {})
            connect(); settle()
            assertEquals(3, sent.size)
            assertEquals((1L..101L).sumOf(::expectedFee), trades().sumOf { it.feesMicros!! })
            val report = ApiDiagnostics.summary()
            if (!enabled) assertEquals("disabled", report)
            else {
                assertContains(report, "fillFee/items sent=3/3/3")
                assertContains(report, "TRADE_HISTORY/-=3")
                assertFalse("ids=" in report || "synthetic-fee" in report)
            }
        }
    }

    @Test fun terminalStatusesAndUnsupportedRouteNeverFanOut() = runTest {
        for (status in listOf(401, 403, 423, 404, 405, 501)) checkFixture {
            ApiDiagnostics.install(ApiMeter({ currentTime }, backgroundScope) {})
            respond = { throw TradovateRemoteException(status, "private-error") }
            connect(); settle()
            invalidate(); settle()
            assertEquals(1, sent.size)
            assertTrue(sent.single().path.startsWith("fillFee/items?ids="))
            assertTrue(fees().isEmpty())
            assertTrue(trades().all { it.netPnlMicros == null })
            val report = ApiDiagnostics.summary()
            assertContains(report, if (status in setOf(401, 403, 423)) "HTTP_$status" else "UNSUPPORTED")
            assertFalse("private-error" in report)
        }
    }

    @Test fun mock429SurvivesRevisionSyncAndReconnectInBothModes() = runTest {
        for (host in listOf(null, TradovateEnvironment.DEMO.host)) checkFixture(52, host) {
            ApiDiagnostics.install(ApiMeter({ currentTime }, backgroundScope) {})
            var failure = 0L
            respond = {
                failure = currentTime
                invalidate()
                yield()
                throw TradovateRemoteException(429, "private-error")
            }
            connect(); settle()
            assertEquals(1, sent.size)
            assertTrue(fees().isEmpty())
            val log = ApiDiagnostics.recentLimits()
            assertContains(log, "HTTP_429")
            assertContains(log, if (host == null) "fillFee/deps" else "fillFee/items")
            assertFalse("private-error" in log || "?ids=" in log)
            respond = { complete(it) }
            repeat(10) { invalidate() }
            settle()
            val beforeSync = broker.apiUsage.value.total
            assertEquals(NOT_SENT, assertFailsWith<TradovateRemoteException> { broker.resynchronize() }.status)
            settle()
            assertEquals(beforeSync, broker.apiUsage.value.total)
            assertTrue(broker.apiUsage.value.cooldownMs > 0)
            advanceTimeBy(failure + 3_599_999 - currentTime)
            invalidate(); settle()
            assertEquals(1, sent.size)
            assertNull(fees()[1L])
            advanceTimeBy(1)
            assertEquals(1, sent.size)
            invalidate(); settle()
            assertEquals(if (host == null) 53 else 3, sent.size)
            assertTrue(trades().all { it.netPnlMicros != null })
            replaceSockets(); advanceTimeBy(3000); settle()
            assertTrue(trades().all { it.netPnlMicros != null })
        }
    }

    @Test fun penaltyIsPerEndpointNotPerQueryAndHonorsFractionalSeconds() = runTest {
        for (mode in listOf("ticket", "time", "captcha", "noDuration")) checkFixture(52) {
            ApiDiagnostics.install(ApiMeter({ currentTime }, backgroundScope) {})
            var failure = 0L
            respond = {
                failure = currentTime
                buildJsonObject {
                    if (mode != "time") put("p-ticket", "private-ticket")
                    if (mode != "noDuration") put("p-time", 3.25)
                    if (mode == "captcha") put("p-captcha", true)
                    put("errorText", "private-details")
                }
            }
            connect(); settle()
            assertEquals(1, sent.size)
            val log = ApiDiagnostics.recentLimits()
            assertContains(log, "REST_PENALTY")
            assertFalse("private-ticket" in log || "private-details" in log)
            respond = { complete(it) }
            fake.account.entity("fillPair", buildJsonObject { put("id", 1); put("active", false) })
            settle()
            val wait = if (mode in setOf("captcha", "noDuration")) 3_600_000L else 3250L
            advanceTimeBy(failure + wait - 1 - currentTime)
            fake.account.entity("fillFee", row(3)); settle() // first pair is inactive
            assertEquals(1, sent.size)
            advanceTimeBy(1)
            assertEquals(1, sent.size)
            fake.account.entity("fillFee", row(3)); settle() // first pair is inactive
            assertEquals(2, sent.size)
            assertEquals((3L..52L).toList(), sent.last().ids)
        }
    }

    @Test fun transientFailuresDontCacheUnknownAsZeroOrSpin() = runTest {
        for (mode in listOf("timeout", "cancelTimeout", "network", "business", "server")) checkFixture {
            respond = {
                when (mode) {
                    "timeout" -> throw java.net.SocketTimeoutException()
                    "cancelTimeout" -> withTimeout(5) { awaitCancellation() }
                    "network" -> throw TradovateRemoteException(0, "connection")
                    "business" -> buildJsonObject { put("errorText", "invalid") }
                    else -> throw TradovateRemoteException(503, "unavailable")
                }
            }
            connect(); settle()
            assertTrue(fees().isEmpty())
            assertTrue(trades().all { it.netPnlMicros == null })
            repeat(20) { invalidate() }
            settle()
            advanceTimeBy(60_000)
            assertEquals(1, sent.size)
            respond = { complete(it) }
            invalidate(); settle()
            assertEquals(4, sent.size)
            assertTrue(trades().all { it.netPnlMicros != null })
        }
    }

    @Test fun staleResultsCannotCommitDuringResyncOrConcurrentInvalidations() = runTest {
        for (mode in listOf("sync", "burst", "disconnect")) checkFixture {
            val gate = CompletableDeferred<Unit>()
            var active = 0
            respond = { ids ->
                assertEquals(1, ++active)
                val rows = complete(ids)
                if (sent.size == 1) gate.await()
                active--
                rows
            }
            connect()
            advanceTimeBy(500)
            assertEquals(1, sent.size)
            priceRevision++
            when (mode) {
                "sync" -> broker.resynchronize()
                "burst" -> {
                    List(20) { launch { invalidate() } }.joinAll()
                    broker.resynchronize() // priceRevision also changed all unannounced rows
                }
                else -> fake.account.queue.close()
            }
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertTrue(fees().isEmpty())
            settle()
            if (mode == "disconnect") {
                assertEquals(1, sent.size)
                assertTrue(fees().isEmpty())
            } else {
                assertEquals(4, sent.size)
                assertEquals((1L..101L).associateWith { expectedFee(it) }, fees())
            }
        }
    }

    @Test fun activeHistoryWorkerYieldsToFlattenAndRestartsAtNormalPace() = runTest {
        checkFixture(121) {
            fun position(size: Int) = buildJsonObject {
                put("id", 990); put("accountId", 100); put("contractId", 200); put("netPos", size)
                put("netPrice", 5500); put("timestamp", "2026-10-28T12:35:00Z")
            }
            fake.snapshot = JsonObject(fake.snapshot + ("positions" to JsonArray(listOf(position(1)))))
            val gate = CompletableDeferred<Unit>()
            respond = { ids -> gate.await(); complete(ids) }
            val writesSeen = mutableListOf<String>()
            writes = { path, _ ->
                writesSeen += path
                assertEquals(1, sent.size)
                fake.account.entity("fillFee", buildJsonObject { put("id", 121); put("commission", 1) })
                delay(200)
                fake.account.entity("position", position(0))
                buildJsonObject { put("orderId", 820) }
            }
            connect(); advanceTimeBy(500)
            assertEquals(1, sent.size)
            val session = broker.openSession("100")
            broker.confirmedFlatten("100", { true }) { execution ->
                val held = session.state.value.positions.single()
                execution.expectedSide = held.side
                gate.complete(Unit)
                assertTrue(session.closePosition("test-close", held.id).accepted)
                runCurrent()
                assertTrue(session.state.value.positions.isEmpty())
                assertEquals(1, sent.size)
            }
            settle()
            assertEquals(listOf("order/liquidateposition"), writesSeen)
            assertEquals(3, sent.size)
            assertTrue(sent.zipWithNext().all { (a, b) -> b.at - a.at >= 100 })
            assertEquals(121, fees().size)
        }
    }

    @Test fun revokedOwnershipAbortsPendingOrInFlightBatches() = runTest {
        for (pending in listOf(false, true)) checkFixture(100) {
            val gate = CompletableDeferred<Unit>()
            respond = { ids -> gate.await(); complete(ids) }
            connect()
            advanceTimeBy(500)
            assertEquals(1, sent.size)
            val order = if (pending) 51L else 1L
            fake.account.entity("order", buildJsonObject {
                put("id", order); put("accountId", 999); put("contractId", 200); put("ordStatus", "Filled")
            })
            runCurrent()
            gate.complete(Unit)
            settle()
            assertEquals(2, sent.size)
            assertTrue(sent.drop(1).all { order !in it.ids })
            assertNull(fees()[order])
            assertEquals((1L..100L).filterNot { it == order }.associateWith(::expectedFee), fees())
            assertTrue(trades().none { it.id == "pair-${(order + 1) / 2}" })
        }
    }

    @Test fun middleThrottleRetainsOnlyCompletedBatches() = runTest {
        checkFixture(120) {
            respond = {
                if (sent.size == 2) throw TradovateRemoteException(429, "mock")
                complete(it)
            }
            connect(); settle()
            assertEquals(2, sent.size)
            assertEquals((1L..50L).associateWith { expectedFee(it) }, fees())
            fake.account.entity("fillPair", fake.snapshot.getValue("fillPairs").jsonArray.first().jsonObject)
            settle()
            assertEquals(2, sent.size)
            assertEquals(25, trades().count { it.netPnlMicros != null })
        }
    }
}
