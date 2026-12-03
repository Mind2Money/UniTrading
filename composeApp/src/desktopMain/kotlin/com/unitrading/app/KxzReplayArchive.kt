package com.unitrading.app

import com.unitrading.broker.CachedCandleHistory
import com.unitrading.broker.Candle
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.pow
import kotlin.math.roundToLong

/** UTKXZ002 from the monthly MATLAB exporter. Each month has its own XZ integrity check. */
internal class KxzReplayArchive(private val directory: File) : ReplayHistoryArchive {
    override suspend fun firstMinute(symbol: String): Long? = firstBar(symbol, "1min", Timeframe.M1)

    override suspend fun firstDaily(symbol: String): Long? = firstBar(symbol, "1day", Timeframe.D1)

    private suspend fun firstBar(symbol: String, period: String, frame: Timeframe): Long? = withContext(Dispatchers.IO) {
        val product = replayArchiveProduct(symbol) ?: return@withContext null
        val file = directory.resolve("${product}_$period.kxz")
        try {
            RandomAccessFile(file, "r").use { input ->
                timestamp(readIndex(input, product, period).second.first().first, frame)
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    override suspend fun read(symbol: String, frame: Timeframe, priceDecimals: Int, range: CandleHistorySpan): ArchivedReplayHistory =
        withContext(Dispatchers.IO) {
            val product = replayArchiveProduct(symbol) ?: return@withContext ArchivedReplayHistory()
            val period = when (frame) {
                Timeframe.M1 -> "1min"
                Timeframe.D1 -> "1day"
                else -> return@withContext ArchivedReplayHistory()
            }
            val file = directory.resolve("${product}_$period.kxz")
            if (!file.isFile) return@withContext ArchivedReplayHistory()
            val candles = ArrayList<Candle>()
            val coverage = ArrayList<CandleHistorySpan>()
            val warnings = mutableListOf<String>()
            try {
                RandomAccessFile(file, "r").use { input ->
                    val (schema, blocks) = readIndex(input, product, period)
                    val incompleteDay = if (frame == Timeframe.D1) unfinishedDailyStamp(product, blocks.last().last) else null
                    val factor = 10.0.pow(priceDecimals)
                    for ((i, block) in blocks.withIndex()) {
                        ensureActive()
                        val monthStart = block.month.atDay(1).atStartOfDay().toEpochSecond(ZoneOffset.UTC)
                        val monthEnd = block.month.plusMonths(1).atDay(1).atStartOfDay().toEpochSecond(ZoneOffset.UTC)
                        val joinsPrevious = blocks.getOrNull(i - 1)?.month == block.month.minusMonths(1)
                        val joinsNext = blocks.getOrNull(i + 1)?.month == block.month.plusMonths(1)
                        val start = timestamp(if (joinsPrevious) monthStart else block.first, frame)
                        val end = when {
                            incompleteDay == block.last -> timestamp(block.last, frame)
                            joinsNext -> timestamp(monthEnd, frame)
                            else -> timestamp(block.last, frame) + frame.millis
                        }
                        val from = maxOf(start, range.start)
                        val until = minOf(end, range.end)
                        if (from >= until) continue
                        try {
                            candles.addAll(decode(input, schema, block, frame, factor, CandleHistorySpan(from, until)))
                            val previous = coverage.lastOrNull()
                            if (previous != null && previous.end == from) {
                                coverage[coverage.lastIndex] = CandleHistorySpan(previous.start, until)
                            } else coverage.add(CandleHistorySpan(from, until))
                        } catch (_: IOException) {
                            warnings.add(block.month.toString())
                        } catch (_: IllegalArgumentException) {
                            warnings.add(block.month.toString())
                        } catch (_: ArithmeticException) {
                            warnings.add(block.month.toString())
                        }
                    }
                }
            } catch (_: IOException) {
                return@withContext ArchivedReplayHistory(warning = "${file.name} 无法读取，缺失区间将通过券商补齐")
            } catch (_: IllegalArgumentException) {
                return@withContext ArchivedReplayHistory(warning = "${file.name} 文件头或月度索引无效，缺失区间将通过券商补齐")
            }
            val warning = warnings.takeIf { it.isNotEmpty() }?.joinToString("、")
                ?.let { "${file.name} 的 $it 无法读取，缺失区间将通过券商补齐" }
            ArchivedReplayHistory(CachedCandleHistory(candles, coverage), warning)
        }

    private data class Schema(val extraCount: Int, val intervalVolume: Int?, val volume: Int?)
    private data class MonthBlock(val month: YearMonth, val rows: Int, val first: Long, val last: Long,
        val offset: Long, val bytes: Int, val scale: Int, val width: Int)

    private fun readIndex(input: RandomAccessFile, product: String, period: String): Pair<Schema, List<MonthBlock>> {
        val header = input.readLittleEndian(24)
        val magic = ByteArray(8).also { header.get(it) }.decodeToString()
        require(magic == "UTKXZ002")
        val indexOffset = header.long
        val count = header.int
        val metaSize = header.int
        require(count in 1..120_000 && metaSize in 1..65_536)
        require(indexOffset == input.length() - 41L * count && indexOffset > 24L + metaSize)
        val meta = Json.parseToJsonElement(ByteArray(metaSize).also { input.readFully(it) }.decodeToString()).jsonObject
        val symbol = meta["Symbol"]?.jsonPrimitive?.content
        require(meta["Period"]?.jsonPrimitive?.content == period && (symbol == "@${product}#C" || symbol == "Q${product}#C"))
        val columns = (meta["Columns"] as? JsonArray)?.map { it.jsonPrimitive.content } ?: errorInvalid()
        val extraPositions = when (val extra = meta["ExtraColumns"]) {
            is JsonArray -> extra.map { it.jsonPrimitive.int }
            null -> errorInvalid()
            else -> listOf(extra.jsonPrimitive.int)
        }
        require(columns.size in 5..40 && extraPositions.distinct().size == extraPositions.size)
        require(extraPositions.all { it in 1..columns.size })
        val inc = meta["IncExtra"]?.jsonPrimitive?.intOrNull?.takeIf { it in 1..extraPositions.size }?.minus(1)
        val volume = extraPositions.indexOfFirst {
            columns[it - 1].lowercase().filter(Char::isLetterOrDigit) in setOf("volume", "vol", "dayvolume", "dailyvolume")
        }.takeIf { it >= 0 }
        val schema = Schema(extraPositions.size, inc, volume)
        var next = input.filePointer
        input.seek(indexOffset)
        val blocks = ArrayList<MonthBlock>(count)
        repeat(count) {
            val row = input.readLittleEndian(41)
            val yearMonth = row.int
            require(yearMonth in 197001..999912 && yearMonth % 100 in 1..12)
            val month = YearMonth.of(yearMonth / 100, yearMonth % 100)
            val block = MonthBlock(month, row.int, row.long, row.long, row.long, row.int, row.int, row.get().toInt())
            val maxRows = if (period == "1day") month.lengthOfMonth() else month.lengthOfMonth() * 1440
            require(block.rows in 1..maxRows && block.width in listOf(4, 8) && block.scale in 0..100_000_000)
            require(block.scale != 0 || block.width == 8)
            val monthStart = month.atDay(1).atStartOfDay().toEpochSecond(ZoneOffset.UTC)
            val monthEnd = month.plusMonths(1).atDay(1).atStartOfDay().toEpochSecond(ZoneOffset.UTC)
            require(block.first in monthStart until monthEnd && block.last in block.first until monthEnd)
            require(blocks.lastOrNull()?.let { it.month < month && it.last < block.first } != false)
            require(block.offset == next && block.bytes in 1..(rawSize(schema, block) + 65_536) && block.bytes <= indexOffset - next)
            next += block.bytes
            blocks.add(block)
        }
        require(next == indexOffset)
        return schema to blocks
    }

    /** The last daily snapshot can be exported while the matching minute series is still in that session. */
    private fun unfinishedDailyStamp(product: String, dailyLast: Long): Long? {
        val minutes = directory.resolve("${product}_1min.kxz")
        if (!minutes.isFile) return null
        val minuteLast = try {
            RandomAccessFile(minutes, "r").use { readIndex(it, product, "1min").second.last().last }
        } catch (_: IOException) { return null }
        catch (_: IllegalArgumentException) { return null }
        val tradeDate = LocalDateTime.ofEpochSecond(dailyLast, 0, ZoneOffset.UTC).toLocalDate()
        val close = tradeDate.atTime(17, 0).toEpochSecond(ZoneOffset.UTC)
        val open = tradeDate.minusDays(1).atTime(18, 0).toEpochSecond(ZoneOffset.UTC)
        return dailyLast.takeIf { minuteLast in open until close }
    }

    private fun decode(input: RandomAccessFile, schema: Schema, block: MonthBlock, frame: Timeframe, factor: Double,
        range: CandleHistorySpan): List<Candle> {
        input.seek(block.offset)
        val compressed = ByteArray(block.bytes).also { input.readFully(it) }
        val raw = JvmKxzCompression.decompress(compressed, rawSize(schema, block))
        val volumeColumn = if (frame == Timeframe.M1) schema.intervalVolume ?: schema.volume else schema.volume
        require(volumeColumn == null || raw[volumeColumn].toInt() in 0..1)
        var previousClose = 0L
        var stamp = block.first
        val result = ArrayList<Candle>()
        val words = KxzWords(raw, block.rows, block.width, schema.extraCount)
        fun fixed(value: Double): Long {
            val scaled = value * factor
            require(scaled.isFinite() && scaled > Long.MIN_VALUE && scaled < Long.MAX_VALUE)
            return scaled.roundToLong()
        }
        val ratio = if (block.scale > 0) factor / block.scale else 0.0
        for (row in 0 until block.rows) {
            val diff = words[row, 0]
            require(if (row == 0) diff == 0L else diff in 1..(block.last - stamp))
            stamp += diff
            require(stamp % frame.seconds == 0L)
            val time = timestamp(stamp, frame)
            val opening = words[row, 1]
            val high = words[row, 2]
            val low = words[row, 3]
            val closing = words[row, 4]
            val o: Long
            val h: Long
            val l: Long
            val c: Long
            if (block.scale == 0) {
                if (time !in range.start until range.end) continue
                o = fixed(Double.fromBits(opening))
                h = fixed(Double.fromBits(high))
                l = fixed(Double.fromBits(low))
                c = fixed(Double.fromBits(closing))
            } else {
                require(high >= 0 && low >= 0)
                val open = Math.addExact(previousClose, fromKxzZigzag(opening))
                val close = Math.addExact(open, fromKxzZigzag(closing))
                previousClose = close
                if (time !in range.start until range.end) continue
                o = (open * ratio).roundToLong()
                h = (Math.addExact(maxOf(open, close), high) * ratio).roundToLong()
                l = (Math.subtractExact(minOf(open, close), low) * ratio).roundToLong()
                c = (close * ratio).roundToLong()
            }
            require(l <= minOf(o, c) && h >= maxOf(o, c))
            require(result.lastOrNull()?.let { time > it.timeMs } != false)
            val volume = volumeColumn?.let { column ->
                val value = words[row, 5 + column]
                if (raw[column].toInt() == 1) value.takeIf { it >= 0 }
                else Double.fromBits(value).takeIf { it.isFinite() && it >= 0 && it < Long.MAX_VALUE }?.roundToLong()
            }
            result.add(Candle(time, o, h, l, c, volume))
        }
        require(stamp == block.last)
        return result
    }

    companion object {
        private val eastern = ZoneId.of("America/New_York")

        private fun rawSize(schema: Schema, block: MonthBlock) =
            schema.extraCount + block.rows * block.width * (5 + schema.extraCount)

        private fun timestamp(wallSeconds: Long, frame: Timeframe): Long {
            if (frame == Timeframe.D1) return wallSeconds * 1000
            // IQFeed minute history is Eastern time and the export labels the interval at its end.
            val boundary = LocalDateTime.ofEpochSecond(wallSeconds, 0, ZoneOffset.UTC).atZone(eastern).toInstant()
            return boundary.toEpochMilli() - frame.millis
        }

        private fun errorInvalid(): Nothing = throw IllegalArgumentException("Invalid KXZ column metadata")
        private fun RandomAccessFile.readLittleEndian(size: Int): ByteBuffer =
            ByteBuffer.wrap(ByteArray(size).also { readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)
    }
}
