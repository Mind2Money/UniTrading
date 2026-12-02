package com.unitrading.app

import com.unitrading.broker.Candle
import com.unitrading.broker.CandleCache
import com.unitrading.broker.CandleCacheStore
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.test.runTest
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KxzReplayArchiveTest {
    @Test fun minuteBlocksUseEasternBarStartAndReadOnlyTheRequestedMonths() = runTest {
        withArchive { folder, archive ->
            writeArchive(folder, "1min", listOf(block(202607, "2026-07-01T18:01:00"), block(202612, "2026-12-02T08:01:00")))
            val july = ms("2026-07-01T22:00:00Z")
            val december = ms("2026-12-02T13:00:00Z")
            assertEquals(july, archive.firstMinute("@MES"))
            assertNull(archive.firstMinute("@NQ"))
            assertNull(archive.firstMinute("MESZ6"))
            val range = CandleHistorySpan(july, december + 120_000)
            val result = archive.read("@MES", Timeframe.M1, 2, range)
            assertEquals(listOf(july, december), result.history.candles.map { it.timeMs })
            assertEquals(Candle(july, 123_25, 123_75, 123_00, 123_50, 17), result.history.candles.first())
            assertEquals(listOf(CandleHistorySpan(july, july + 60_000), CandleHistorySpan(december, december + 60_000)),
                result.history.coverage)
            assertTrue(archive.read("MESZ6", Timeframe.M1, 2, range).history.candles.isEmpty())
        }
    }

    @Test fun corruptMonthDoesNotClaimCoverageAndLaterMonthsStillRead() = runTest {
        withArchive { folder, archive ->
            val january = block(202601, "2026-01-02T18:01:00")
            val february = block(202602, "2026-02-02T18:01:00").let { it.copy(payload = it.payload.apply { this[0] = 0 }) }
            val march = block(202603, "2026-03-02T18:01:00")
            writeArchive(folder, "1min", listOf(january, february, march))
            val result = archive.read("@MES", Timeframe.M1, 2, CandleHistorySpan(ms("2026-01-01T00:00:00Z"), ms("2026-04-01T00:00:00Z")))
            assertEquals(listOf(ms("2026-01-02T23:00:00Z"), ms("2026-03-02T23:00:00Z")), result.history.candles.map { it.timeMs })
            assertEquals(2, result.history.coverage.size)
            assertTrue("2026-02" in assertNotNull(result.warning))
        }
    }

    @Test fun dailyArchiveUsesUtcTradeDatesAndLeavesTheUnfinishedLastDayForTheBroker() = runTest {
        withArchive { folder, archive ->
            writeArchive(folder, "1day", listOf(block(202611, "2026-11-30T00:00:00"), block(202612, "2026-12-02T00:00:00")))
            writeArchive(folder, "1min", listOf(block(202612, "2026-12-02T08:01:00")))
            val start = ms("2026-11-30T00:00:00Z")
            val result = archive.read("@MES", Timeframe.D1, 2, CandleHistorySpan(start, ms("2026-12-03T00:00:00Z")))
            assertEquals(listOf(start), result.history.candles.map { it.timeMs })
            assertEquals(listOf(CandleHistorySpan(start, ms("2026-12-02T00:00:00Z"))), result.history.coverage)
        }
    }

    @Test fun existingReplaySnapshotMigratesAndPreservesBarsCoverageAndNullVolume() = runTest {
        withArchive { folder, _ ->
            val old = MemorySnapshotStore()
            val legacy = object : CandleCacheStore {
                override suspend fun read(key: String) = old.read("replay-$key")
                override suspend fun write(key: String, value: String) = old.write("replay-$key", value)
            }
            val series = "@MES" to Timeframe.M1
            val february = ms("2026-02-28T23:59:00Z")
            val march = ms("2026-03-01T00:00:00Z") + 213
            val rows = listOf(Candle(february, 712_000, 712_025, 711_975, 712_025, null),
                Candle(march, 712_025, 712_050, 712_000, 712_000, 0))
            val now = march + 180_000
            val span = CandleHistorySpan(february - 60_000, march + 60_000)
            CandleCache(legacy, "test").saveRange(series, rows, span, now)
            val key = old.keys().single()
            val store = jvmReplayCache(folder, old) as KxzReplayCacheStore
            val reopened = CandleCache(store.candles, "test", priceDecimals = 2).history(series, now)
            assertEquals(rows, reopened.candles)
            assertEquals(listOf(span), reopened.coverage)
            assertNull(old.read(key))
            val file = folder.resolve("$key.kxz")
            assertTrue(file.isFile)
            assertEquals("UTKXZ002", file.readBytes().copyOfRange(0, 8).decodeToString())
            assertEquals(listOf(key), store.keys())
            assertEquals(reopened, CandleCache((jvmReplayCache(folder, MemorySnapshotStore()) as KxzReplayCacheStore).candles, "test")
                .history(series, now))

            store.delete(key)
            assertTrue(store.keys().isEmpty())
        }
    }

    private suspend fun withArchive(test: suspend (File, KxzReplayArchive) -> Unit) {
        val directory = Files.createTempDirectory("replay-kxz").toFile()
        try { test(directory, KxzReplayArchive(directory)) } finally { directory.deleteRecursively() }
    }

    private data class Block(val month: Int, val stamp: Long, val payload: ByteArray)

    private fun block(month: Int, wall: String): Block {
        // One row with a 0.25 upward close, 0.25 upper/lower wicks and volume 17.
        val raw = le(25).put(1).putInt(0).putInt(12325 * 2).putInt(25).putInt(25).putInt(25 * 2).putInt(17).array()
        val encoded = ByteArrayOutputStream()
        XZOutputStream(encoded, LZMA2Options()).use { it.write(raw) }
        return Block(month, LocalDateTime.parse(wall).toEpochSecond(ZoneOffset.UTC), encoded.toByteArray())
    }

    private fun writeArchive(folder: File, period: String, blocks: List<Block>) {
        val volume = if (period == "1min") "Inc Volume" else "Volume"
        val intervalExtra = if (period == "1min") 1 else 0
        val meta = """{"Period":"$period","Symbol":"@MES#C","Columns":["DateTime","Symbol","Open","High","Low","Close","$volume"],"ExtraColumns":7,"IncExtra":$intervalExtra}""".encodeToByteArray()
        var offset = 24L + meta.size
        val indexOffset = offset + blocks.sumOf { it.payload.size }
        folder.resolve("MES_$period.kxz").outputStream().use { output ->
            output.write(le(24).put("UTKXZ002".encodeToByteArray()).putLong(indexOffset).putInt(blocks.size).putInt(meta.size).array())
            output.write(meta)
            for (block in blocks) output.write(block.payload)
            for (block in blocks) {
                output.write(le(41).putInt(block.month).putInt(1).putLong(block.stamp).putLong(block.stamp)
                    .putLong(offset).putInt(block.payload.size).putInt(100).put(4).array())
                offset += block.payload.size
            }
        }
    }

    private fun le(bytes: Int) = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN)
    private fun ms(value: String) = Instant.parse(value).toEpochMilli()
}
