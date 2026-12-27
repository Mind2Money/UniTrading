package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Instant

class AnalyticsPrivateCalendarTest {
    private val tdv = BrokerDescriptor("private-login", "Account", "", environment = BrokerEnvironment.REMOTE_DEMO)
    private val account = checkNotNull(calendarAccount(tdv, "private-child", "USD"))
    private val dates = AnalysisDates(true, chicagoZone, CmeTradingCalendars.snapshots.value)
    private fun ms(value: String) = Instant.parse(value).toEpochMilliseconds()

    private fun close(n: Int = 1, at: Long = ms("2026-12-15T16:01:00Z") + n * 1_000L): ClosedTrade {
        val buy = Execution("${10000 + n}", "MNQH7", Side.BUY, 100L, 2100000L, at - 60_000, "${30000 + n}")
        val sell = Execution("${20000 + n}", buy.symbol, Side.SELL, 100L, 2100100L, at, "${40000 + n}")
        return ClosedTrade("pair-$n", "pos-$n", buy.symbol, buy.side, 100L, buy.price, sell.price, buy.timeMs,
            at, 1_500_000L, "private-local-reason", 2_000_000L, 500_000L, true, TradeEvidence(buy, sell, TradeMatch.TDV_PAIR))
    }

    // In-memory simulation of the authenticated transport. It deliberately does not deduplicate
    // writes, so every unnecessary upload is visible to the assertions below.
    private inner class Endpoint(private val pageSize: Int = 128) {
        var window = calendarWindow(ms("2026-12-15T12:00:00Z"))
        var generation = 1L
        var blocked = 0L
        var dropNextAcknowledgement = false
        var failBeforeCommit = false
        var rejectNextBatch = false
        var writes = 0
        val batches = mutableListOf<Int>()
        val pulls = mutableListOf<Long>()
        val revisions = linkedMapOf<CalendarPair, Pair<Long, CalendarClose>>()

        private fun JsonObject.field(name: String) = getValue(name).jsonPrimitive.content

        val exchange: CalendarExchange = { request ->
            val text = request.toString()
            assertTrue(text.encodeToByteArray().size <= 16_384)
            assertFalse(listOf(account.login, account.child, "private-local-reason").any { it in text })
            assertEquals("privateCalendar", request.field("op"))
            assertEquals(account.key, request.field("key"))
            assertEquals("TDV", request.field("channel"))
            assertEquals("USD", request.field("ccy"))
            val clientGeneration = request["generation"]?.jsonPrimitive?.long
            when (request.field("action")) {
                "pull" -> {
                    val after = if (clientGeneration == generation) request.field("after").toLong() else 0L
                    pulls += after
                    val active = revisions.values.filter { it.second.day in window }
                    val changes = active.filter { it.first > after }.sortedBy { it.first }
                    val page = changes.take(pageSize)
                    buildJsonObject {
                        put("ok", true)
                        put("generation", generation)
                        put("first", window.start.toString())
                        put("last", window.endInclusive.toString())
                        put("blockedMs", blocked)
                        put("after", page.lastOrNull()?.first ?: after)
                        put("more", changes.size > page.size)
                        put("rows", JsonArray(page.map { it.second.wire() }))
                        put("days", buildJsonArray {
                            active.groupBy { it.second.day }.forEach { (day, trades) ->
                                val known = trades.mapNotNull { it.second.trade.netPnlMicros }
                                add(buildJsonArray {
                                    add(day.toString()); add(trades.size)
                                    add(JsonPrimitive(known.takeIf { it.isNotEmpty() }?.sum()))
                                    add(trades.size - known.size)
                                })
                            }
                        })
                    }
                }
                "push" -> {
                    check(clientGeneration == generation)
                    val rows = request.getValue("rows").jsonArray
                    assertTrue(rows.size in 1..48)
                    batches += rows.size
                    if (failBeforeCommit) {
                        failBeforeCommit = false
                        error("offline")
                    }
                    val reject = rejectNextBatch
                    rejectNextBatch = false
                    if (!reject) for (row in rows) {
                        val item = CalendarClose.decode(row.jsonArray)
                        assertTrue(item.day in window)
                        assertTrue(item.trade.closedAtMs > blocked)
                        writes++
                        revisions[item.pair] = writes.toLong() to item
                    }
                    if (dropNextAcknowledgement) {
                        dropNextAcknowledgement = false
                        error("lost acknowledgement")
                    }
                    buildJsonObject {
                        put("ok", true); put("generation", generation)
                        put("conflicts", if (reject) rows.size else 0); put("expired", 0)
                    }
                }
                "erase" -> {
                    check(clientGeneration == generation)
                    blocked = ms("2026-12-16T12:00:00Z")
                    revisions.clear()
                    generation++
                    buildJsonObject { put("ok", true); put("generation", generation) }
                }
                else -> error("Unexpected endpoint")
            }
        }
    }

    @Test fun previousAndCurrentMonthsFollowChicagoMidnightInWinterSummerAndLeapYears() {
        fun range(at: String, first: String, last: String) {
            assertEquals(LocalDate.parse(first)..LocalDate.parse(last), calendarWindow(ms(at)))
        }
        range("2027-01-01T05:59:59.999Z", "2026-11-01", "2026-12-31")
        range("2027-01-01T06:00:00Z", "2026-12-01", "2027-01-31")
        range("2027-02-01T06:00:00Z", "2027-01-01", "2027-02-28")
        range("2028-02-01T06:00:00Z", "2028-01-01", "2028-02-29")
        range("2026-07-01T04:59:59.999Z", "2026-05-01", "2026-06-30")
        range("2026-07-01T05:00:00Z", "2026-06-01", "2026-07-31")
    }

    @Test fun aliasesDoNotChangeAccountKeysAndSharedDevicesNeverAdoptOtherOwners() = runTest {
        val other = checkNotNull(calendarAccount(tdv, "other-child", "USD"))
        val renamed = checkNotNull(calendarAccount(tdv.copy(name = "renamed"), account.child, "USD"))
        val live = checkNotNull(calendarAccount(tdv.copy(environment = BrokerEnvironment.LIVE), account.child, "USD"))
        val rithmic = checkNotNull(calendarAccount(tdv.copy(environment = BrokerEnvironment.RITHMIC_PAPER), account.child, "USD"))
        val login = checkNotNull(calendarAccount(tdv.copy(id = "new-login"), account.child, "USD"))
        assertEquals(account.key, renamed.key)
        assertEquals(5, setOf(account.key, live.key, other.key, login.key, rithmic.key).size)
        assertEquals("RITHMIC", rithmic.channel)
        assertNull(calendarAccount(tdv.copy(environment = BrokerEnvironment.LOCAL_DEMO), account.child, "USD"))
        assertNull(calendarAccount(tdv, "", "USD"))
        val store = MemorySnapshotStore()
        val bindings = CalendarBindings(store)
        assertEquals(CalendarLink.ENABLED, bindings.link(account, "Ashley"))
        assertEquals(CalendarLink.PAUSED, bindings.link(renamed, "ashley", false))
        val restarted = CalendarBindings(store)
        assertEquals(CalendarLink.PAUSED, restarted.link(account, "Ashley"))
        assertEquals(CalendarLink.OTHER_OWNER, restarted.link(account, "second", true))
        assertEquals(CalendarLink.ENABLED, restarted.link(other, "second"))
        assertEquals(CalendarLink.ENABLED, restarted.link(account, "ASHLEY", true))
    }

    @Test fun wireKeepsOriginalQuantitiesAndIdsWhileMalformedEvidenceAndAmountsAreRejected() {
        val item = close()
        val legs = checkNotNull(item.evidence)
        val row = item.copy(evidence = legs.copy(first = legs.first.copy(lotsHundredths = 300)))
        val encoded = CalendarClose(dates.close(row).date, row)
        val decoded = CalendarClose.decode(encoded.wire())
        assertEquals(encoded.day, decoded.day)
        assertEquals(row, decoded.trade.copy(reason = row.reason))
        assertFailsWith<IllegalArgumentException> { CalendarClose(encoded.day, row.copy(netPnlMicros = 1)) }
        assertFailsWith<IllegalArgumentException> { CalendarClose(encoded.day, row.copy(lotsHundredths = 200)) }
        assertFailsWith<IllegalArgumentException> { CalendarClose(encoded.day, row.copy(evidence = null)) }
        assertFailsWith<IllegalArgumentException> { CalendarClose.decode(JsonArray(encoded.wire().dropLast(1))) }
    }

    @Test fun twoDevicesRepeatedSyncAndLateFeesNeverDuplicateAClosedTrade() = runTest {
        val server = Endpoint()
        val desktop = CalendarReplica(account)
        val tablet = CalendarReplica(account)
        val settled = close()
        val pending = settled.copy(feesMicros = null, netPnlMicros = null)
        val first = desktop.sync(listOf(pending, pending), dates, server.exchange)
        assertEquals(1, first.trades.size)
        assertNull(first.days.single().net)
        assertEquals(1, first.days.single().pending)
        tablet.sync(listOf(pending), dates, server.exchange)
        assertEquals(1, server.writes)
        tablet.sync(listOf(settled), dates, server.exchange)
        val result = desktop.sync(listOf(pending), dates, server.exchange)
        assertEquals(settled.netPnlMicros, result.trades.single().netPnlMicros)
        assertEquals(settled.feesMicros, result.trades.single().feesMicros)
        assertEquals(CloudSummary(LocalDate(2026,12,15), 1, 1_500_000L, 0), result.days.single())
        assertEquals(0, result.conflicts)
        repeat(10) { desktop.sync(listOf(settled), dates, server.exchange) }
        val different = settled.copy(netPnlMicros = 1_250_000L, feesMicros = 750_000L)
        assertEquals(1, desktop.sync(listOf(different), dates, server.exchange).conflicts)
        assertEquals(2, server.writes)
    }

    @Test fun twoPartialClosesShareAnEntryWithoutBeingCollapsedIntoOne() = runTest {
        val first = close(1)
        val second = close(2)
        val opening = checkNotNull(first.evidence).first.copy(lotsHundredths = 200)
        val split = listOf(first, second).map { row ->
            row.copy(openedAtMs = opening.timeMs, evidence = checkNotNull(row.evidence).copy(first = opening))
        }
        val server = Endpoint()
        val replica = CalendarReplica(account)
        val result = replica.sync(split + split.reversed(), dates, server.exchange)
        assertEquals(2, result.trades.size)
        assertTrue(result.trades.all { it.evidence?.first == opening })
        assertEquals(3_000_000L, result.days.single().net)
        assertEquals(2, server.writes)
        val merged = mergeHistory(split, result.trades)
        assertEquals(0, merged.conflicts)
        assertEquals(2, merged.rows.size)
    }

    @Test fun decemberCmeOvernightSurvivesJanuaryPruneAndOldClientCannotRestoreNovember() = runTest {
        val server = Endpoint()
        val replica = CalendarReplica(account)
        val november = close(1, ms("2026-11-30T21:00:00Z"))
        val december = close(2, ms("2026-11-30T23:01:00Z"))
        val january = close(3, ms("2027-01-04T15:00:00Z"))
        val all = listOf(november, december, january)
        assertEquals(listOf(november.id, december.id), replica.sync(all, dates, server.exchange).trades.map { it.id })
        server.window = calendarWindow(ms("2027-01-01T06:00:00Z"))
        val next = replica.sync(all, dates, server.exchange)
        assertEquals(listOf(december.id, january.id), next.trades.map { it.id })
        assertEquals(setOf(LocalDate(2026,12,1), LocalDate(2027,1,4)), next.days.map { it.day }.toSet())
        assertEquals(3, server.writes)
    }

    @Test fun eraseRequiresCurrentGenerationAndBlocksStaleDeviceUploads() = runTest {
        val server = Endpoint()
        val desktop = CalendarReplica(account)
        val tablet = CalendarReplica(account)
        val old = close()
        desktop.sync(listOf(old), dates, server.exchange)
        tablet.sync(emptyList(), dates, server.exchange)
        val generation = checkNotNull(desktop.generation)
        assertFailsWith<IllegalArgumentException> { desktop.erase(generation + 1, server.exchange) }
        desktop.erase(generation, server.exchange)
        assertNull(desktop.generation)
        assertTrue(tablet.sync(listOf(old), dates, server.exchange).trades.isEmpty())
        assertTrue(desktop.sync(listOf(old), dates, server.exchange).trades.isEmpty())
        val fresh = close(2, ms("2026-12-16T16:00:00Z"))
        assertEquals(fresh.id, tablet.sync(listOf(old, fresh), dates, server.exchange).trades.single().id)
        assertEquals(2, server.writes)
    }

    @Test fun invalidIdentifiersAndCrossChannelRowsNeverPoisonAnEligibleBatch() = runTest {
        val server = Endpoint()
        val replica = CalendarReplica(account)
        val wrong = close(8)
        val result = replica.sync(listOf(close(7), wrong.copy(evidence = checkNotNull(wrong.evidence).copy(
            source = TradeMatch.RITHMIC_FIFO)), close(9).copy(positionId = "合约".repeat(70))), dates, server.exchange)
        assertEquals(2, result.conflicts)
        assertEquals(1, result.trades.size)
        assertEquals(1, server.writes)
        val settled = close(7)
        val original = checkNotNull(settled.evidence)
        val corrupt = settled.copy(evidence = original.copy(first = original.first.copy(orderId = "different")))
        assertEquals(1, replica.sync(listOf(corrupt), dates, server.exchange).conflicts)
        assertEquals(1, server.writes)
    }

    @Test fun pagedReadsAndBoundedMultibyteBatchesOnlySendChanges() = runTest {
        val server = Endpoint(pageSize = 13)
        val rows = (1..151).map { close(it).copy(positionId = "合约".repeat(25), id = "标识".repeat(25) + it) }
        val desktop = CalendarReplica(account)
        val sent = desktop.sync(rows, dates, server.exchange)
        assertEquals(rows.size, sent.trades.size)
        assertEquals(rows.size, server.batches.sum())
        assertTrue(server.batches.size > 4)
        val tablet = CalendarReplica(account)
        server.pulls.clear()
        assertEquals(rows.size, tablet.sync(emptyList(), dates, server.exchange).trades.size)
        assertEquals((0L..150L step 13L).toList(), server.pulls)
        server.pulls.clear()
        tablet.sync(rows, dates, server.exchange)
        assertEquals(listOf(151L), server.pulls)
        assertEquals(151, server.writes)
    }

    @Test fun failuresBeforeAndAfterCommitRecoverWithOneConfirmedWrite() = runTest {
        val server = Endpoint()
        val replica = CalendarReplica(account)
        val rows = listOf(close())
        server.failBeforeCommit = true
        assertFailsWith<IllegalStateException> { replica.sync(rows, dates, server.exchange) }
        assertEquals(0, server.writes)
        server.dropNextAcknowledgement = true
        assertFailsWith<IllegalStateException> { replica.sync(rows, dates, server.exchange) }
        assertEquals(1, server.writes)
        assertEquals(1, replica.sync(rows, dates, server.exchange).trades.size)
        assertEquals(1, server.writes)
        assertEquals(2, server.batches.size)
    }

    @Test fun rejectedAndAmbiguousPairsDoNotLoopAndAnEmptyDeviceCannotDeleteOtherData() = runTest {
        val server = Endpoint()
        val replica = CalendarReplica(account)
        val row = close()
        val duplicate = row.copy(id = "renamed", feesMicros = 750_000, netPnlMicros = 1_250_000L)
        assertEquals(1, replica.sync(listOf(row, duplicate), dates, server.exchange).conflicts)
        assertEquals(1, replica.sync(listOf(row.copy(evidence = null)), dates, server.exchange).conflicts)
        assertTrue(server.batches.isEmpty())
        server.rejectNextBatch = true
        repeat(3) { assertEquals(1, replica.sync(listOf(row), dates, server.exchange).conflicts) }
        assertEquals(1, server.batches.size)
        val another = close(2)
        replica.sync(listOf(another), dates, server.exchange)
        assertEquals(another.id, replica.sync(emptyList(), dates, server.exchange).trades.single().id)
        assertEquals(1, server.writes)
    }
}
