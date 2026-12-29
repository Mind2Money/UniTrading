package com.unitrading.cloud

import com.unitrading.broker.*
import com.unitrading.chart.pine.pineCmeSchedule
import com.unitrading.chart.replayStepThrough
import com.unitrading.chart.rithmicIntradayCountdown
import com.unitrading.chart.tradingDayDividerSlots
import com.unitrading.ui.MarketSessionState
import com.unitrading.ui.marketSessionState
import com.unitrading.ui.marketReopening
import com.unitrading.ui.CalendarContext
import com.unitrading.ui.calendarDetails
import com.unitrading.ui.tradingSessionAtOrBefore
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.zip.GZIPOutputStream
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class CmeCalendarSyncTest {
    private val chicago = ZoneId.of("America/Chicago")
    private fun at(value: String) = OffsetDateTime.parse(value).toInstant().toEpochMilli()
    private val metals = "COMEX:SI COMEX:SIL COMEX:GC COMEX:MGC"
    private val other = "CBOT:MYM CBOT:YM CBOT:ZC CBOT:ZN CME:6A CME:6B CME:6C CME:6E CME:6J CME:6N CME:6S " +
        "CME:ES CME:MES CME:NQ CME:MNQ CME:RTY CME:M2K NYMEX:CL NYMEX:MCL NYMEX:QM"

    private fun group(codes: String, minute: Int): String {
        val products = codes.split(' ').joinToString(",") { "\"$it\"" }
        val days = (0L..190L).map { LocalDate.of(2026, 8, 1).plusDays(it) }
            .filter { it.dayOfWeek.value <= 5 && it.toString() !in setOf("2026-11-26", "2026-12-25") }
            .joinToString(",") { date ->
                fun stamp(days: Long, hour: Int, min: Int = 0) =
                    date.minusDays(days).atTime(hour, min).atZone(chicago).toInstant().toEpochMilli()
                val label = date.toString().replace("-", "")
                if (label == "20261127")
                    listOf(label, stamp(2, 17), stamp(1, 12), stamp(1, 17), stamp(0, if (minute == 45) 13 else 12, minute)).joinToString(",", "[", "]")
                else if (label == "20261224")
                    listOf(label, stamp(1, 17), stamp(0, 12, minute)).joinToString(",", "[", "]")
                else listOf(label, stamp(1, 17), stamp(0, 16)).joinToString(",", "[", "]")
            }
        return """{"products":[$products],"days":[$days]}"""
    }
    private fun json() = """{"schema":1,"groups":[${group(metals, 45)},${group(other, 15)}]}"""
    private fun encode(data: String): ByteArray {
        val bytes = data.encodeToByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return ByteArrayOutputStream().apply {
            write((hash + "\n").encodeToByteArray())
            GZIPOutputStream(this).use { it.write(bytes) }
        }.toByteArray()
    }

    private fun fixture(test: suspend (File) -> Unit) = runBlocking {
        val old = CmeTradingCalendars.snapshots.value
        val dir = Files.createTempDirectory("cme-sync").toFile()
        try { test(dir) } finally {
            CmeTradingCalendars.install(old)
            dir.deleteRecursively()
        }
    }

    @Test fun receivesWithoutCommunityAndSurvivesFailedUpdates() = fixture { dir ->
        val payload = encode(json())
        var response = payload
        var revision = ""
        val cache = CmeCalendarCache(dir) { op, session, body ->
            assertEquals("cme-calendar", op)
            assertNull(session)
            assertEquals(revision, body.decodeToString())
            response
        }
        assertFalse(cache.restore())
        assertTrue(cache.refresh())
        val active = CmeTradingCalendars.snapshots.value
        revision = active.revision
        assertEquals(payload.decodeToString(0, 64), revision)
        response = "SAME".encodeToByteArray()
        assertFalse(cache.refresh())
        for (bad in listOf(payload.copyOf(payload.size - 8), payload.copyOf().apply { this[1] = 0 },
            encode(json().replace("COMEX:SI\"", "NYMEX:SI\"")), encode(json().replaceFirst("\"schema\":1", "\"schema\":2")),
            encode(json().replace("CME:MNQ", "CME:NQ")), encode(" ".repeat(6 * 1024 * 1024 + 1)))) {
            response = bad
            assertFails { cache.refresh() }
            assertSame(active, CmeTradingCalendars.snapshots.value)
            assertContentEquals(payload, File(dir, "cme-calendar-v1.bin").readBytes())
        }
        assertTrue(cache.restore())
        assertEquals(revision, CmeTradingCalendars.snapshots.value.revision)
    }

    @Test fun overnightBreakAndBeijingLastSecondAreProductSpecific() = fixture { dir ->
        val payload = encode(json())
        CmeCalendarCache(dir) { _, _, _ -> payload }.refresh()
        val start = at("2026-11-27T07:00:00+08:00")
        val end = at("2026-11-28T03:45:00+08:00")
        val gc = assertNotNull(CmeTradingCalendars.schedule("COMEX:GCZ26"))
        assertSame(gc, CmeTradingCalendars.schedule("@MGC"))
        assertNull(CmeTradingCalendars.schedule("CBOT:GC"))
        assertNull(CmeTradingCalendars.schedule("EURUSD"))
        assertNull(gc.at(start - 1))
        assertEquals(CmeElectronicSession(start, end), gc.at(start))
        assertNotNull(gc.at(end - 1))
        assertNull(gc.at(end))
        assertFalse(gc.permits(end - 60_000L, end + 60_000L))
        assertNull(cmeElectronicSessionAt("CME_MINI:ES1!", end - 1))
        assertEquals("00:01", rithmicIntradayCountdown("GCZ6", Timeframe.H1, false, end - 1_000))
        assertNull(rithmicIntradayCountdown("GCZ6", Timeframe.H1, false, end))
        assertEquals(end - 60_000, replayStepThrough(end - 120_000, Timeframe.H1, Timeframe.M1, "GC", false, true))
        val early = at("2026-11-26T07:05:00+08:00")
        val hours = assertNotNull(pineCmeSchedule("GC"))
        assertEquals("2026-11-27", hours.tradeDateAt(early).toString())
        assertEquals("2026-11-27", hours.tradeDateAt(start).toString())
        assertNull(hours.tradeDateAt(start - 1))
        assertTrue(kotlinx.datetime.LocalDate(2026, 11, 26) in hours.skippedDates)
        val inst = Instrument("@MGC", "Gold", "Micro", 1, tickValueMicrosPerLot = 1000)
        assertEquals(MarketSessionState.CLOSED, marketSessionState(inst, null, true, end, end - 50000))
        assertEquals(MarketSessionState.CLOSED, marketSessionState(inst, Quote(100, 101, end), true, end, end - 50000))
        val times = listOf(early, start, start + 60_000, at("2026-11-30T07:00:00+08:00"))
        val bars = times.map { Candle(it, 10, 11, 9, 10, 1) }
        assertEquals(listOf(3), tradingDayDividerSlots(bars, bars.indices, "GCZ6", false))
        val sample = listOf(start - 60_000, start, start + 60_000, end).map { Candle(it, 10, 11, 9, 10, 1) }
        assertEquals(2L, aggregateCmeElectronicBars(sample, Timeframe.H1, start - 60_000, symbol = "GC").single().volume)
        val old = at("2022-03-14T16:00:00Z")
        assertNull(gc.closed(old))
        assertEquals(cmeElectronicSessionAt(old), cmeElectronicSessionAt("GC", old))
    }

    @Test fun serverHoursWinOnBothFeedsAndOnlyFallBackOutsideCoverage() = fixture { dir ->
        val close = at("2026-12-25T02:15:00+08:00")
        val saturday = at("2026-12-26T20:31:22+08:00")
        val reopen = at("2026-12-28T07:00:00+08:00")
        val instrument = Instrument("@MNQ", "MNQ", "Futures", 2, tickValueMicrosPerLot = 1000,
            isContinuous = true, tradeSymbol = "MNQH7")
        val open = CmeElectronicSession(close - 10_000, reopen + 60_000)
        val broker = MarketSessionCalendar(true, mapOf("MNQH7" to listOf(open)))
        fun state(now: Long, calendar: MarketSessionCalendar?, quote: Quote? = null) =
            marketSessionState(instrument, quote, true, now, now - 60_000, calendar)
        assertEquals(MarketSessionState.DELAYED, state(saturday, broker))
        val packet = encode(json())
        val cache = CmeCalendarCache(dir) { _, _, _ -> packet }
        cache.refresh()
        for (calendar in listOf(null, broker)) {
            assertEquals(MarketSessionState.OPEN, state(close - 1, calendar, Quote(100, 101, close - 1)))
            assertEquals(MarketSessionState.CLOSED, state(close, calendar, Quote(100, 101, close)))
            assertEquals(MarketSessionState.CLOSED, state(saturday, calendar))
            assertEquals(MarketSessionState.CLOSED, state(reopen - 1, calendar))
            assertEquals(MarketSessionState.DELAYED, state(reopen, calendar))
            assertEquals(MarketSessionState.OPEN, state(reopen, calendar, Quote(100, 101, reopen)))
        }
        val conflictingBreak = MarketSessionCalendar(true, mapOf("MNQH7" to listOf(
            CmeElectronicSession(close - 1000, close), CmeElectronicSession(reopen + 60_000, reopen + 120_000))))
        assertEquals(MarketSessionState.DELAYED, state(reopen, conflictingBreak))
        assertEquals(MarketSessionState.DISCONNECTED, state(saturday, broker.copy(ready = false)))
        assertEquals(close, tradingSessionAtOrBefore("@MNQ", saturday, false, listOf(open))!!.closeMs)
        val current = CmeTradingCalendars.snapshots.value
        val original = current.schedule("@MNQ")!!
        val outside = original.days.last().end + 1000
        assertEquals(MarketSessionState.DELAYED, state(outside, MarketSessionCalendar(true, mapOf(
            "MNQH7" to listOf(CmeElectronicSession(outside, outside + 30000))))))
        for (environment in listOf(BrokerEnvironment.LIVE, BrokerEnvironment.RITHMIC_PAPER)) {
            val context = CalendarContext(saturday, environment, if (environment == BrokerEnvironment.LIVE) broker else null)
            assertEquals(reopen, marketReopening(instrument, context, current)?.openMs)
            assertEquals(reopen, marketReopening(instrument, context.copy(timeMs = close), current)?.openMs)
            assertNull(marketReopening(instrument, context.copy(timeMs = reopen), current))
            val breakTime = context.copy(timeMs = at("2026-11-26T13:00:00-06:00"))
            val split = assertNotNull(marketReopening(instrument, breakTime, current))
            assertEquals(at("2026-11-26T17:00:00-06:00"), split.openMs)
            assertEquals(2, assertNotNull(split.day).sessions.size)
            fun details(health: CmeSyncStatus) = calendarDetails(instrument, context, "Asia/Shanghai", current, health, false)
            val lines = details(CmeSyncStatus(confirmedRevision = current.revision, checkedAt = saturday))
            assertTrue(lines.first().startsWith(if (environment == BrokerEnvironment.LIVE) "TDV" else "Rithmic"))
            assertTrue(lines.any { it.contains("服务器已核对") })
            assertTrue(lines.any { it.endsWith("2026-12-24") })
            assertTrue(lines.any { it.endsWith("2026-12-28 07:00") })
            assertTrue(details(CmeSyncStatus(failed = true)).any { it.endsWith("已验证缓存") })
        }
    }
}
