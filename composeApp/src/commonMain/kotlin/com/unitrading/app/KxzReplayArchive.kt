package com.unitrading.app

import com.unitrading.broker.CachedCandleHistory
import com.unitrading.broker.Candle
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.time.Instant

internal interface KxzArchiveInput : AutoCloseable {
    val length: Long
    fun read(offset: Long, size: Int): ByteArray
}

internal class KxzArchiveIOException(cause: Throwable? = null) : Exception(cause)

/** UTKXZ002 from the monthly MATLAB exporter. Each month has its own XZ integrity check. */
internal class KxzReplayArchive(
    private val open: (String) -> KxzArchiveInput?,
    private val decompress: (ByteArray, Int) -> ByteArray,
) : ReplayHistoryArchive {
    override suspend fun firstMinute(symbol: String): Long? = firstBar(symbol, "1min", Timeframe.M1)

    override suspend fun firstDaily(symbol: String): Long? = firstBar(symbol, "1day", Timeframe.D1)

    private suspend fun firstBar(symbol: String, period: String, frame: Timeframe): Long? = withContext(Dispatchers.IO) {
        val product = replayArchiveProduct(symbol) ?: return@withContext null
        try {
            open("${product}_$period.kxz")?.use { input ->
                timestamp(readIndex(input, product, period).second.first().first, frame)
            }
        } catch (_: KxzArchiveIOException) {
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
            val fileName = "${product}_$period.kxz"
            val candles = ArrayList<Candle>()
            val coverage = ArrayList<CandleHistorySpan>()
            val warnings = mutableListOf<String>()
            try {
                val file = open(fileName) ?: return@withContext ArchivedReplayHistory()
                file.use { input ->
                    val (schema, blocks) = readIndex(input, product, period)
                    val incompleteDay = if (frame == Timeframe.D1) unfinishedDailyStamp(product, blocks.last().last) else null
                    val factor = 10.0.pow(priceDecimals)
                    for ((i, block) in blocks.withIndex()) {
                        ensureActive()
                        val monthStart = block.month.atStartOfDayIn(TimeZone.UTC).epochSeconds
                        val monthEnd = block.month.plus(1, DateTimeUnit.MONTH).atStartOfDayIn(TimeZone.UTC).epochSeconds
                        val joinsPrevious = blocks.getOrNull(i - 1)?.month == block.month.minus(1, DateTimeUnit.MONTH)
                        val joinsNext = blocks.getOrNull(i + 1)?.month == block.month.plus(1, DateTimeUnit.MONTH)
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
                        } catch (_: KxzArchiveIOException) {
                            warnings.add(block.month.toString().substring(0, 7))
                        } catch (_: IllegalArgumentException) {
                            warnings.add(block.month.toString().substring(0, 7))
                        } catch (_: ArithmeticException) {
                            warnings.add(block.month.toString().substring(0, 7))
                        }
                    }
                }
            } catch (_: KxzArchiveIOException) {
                return@withContext ArchivedReplayHistory(warning = "$fileName 无法读取，缺失区间将通过券商补齐")
            } catch (_: IllegalArgumentException) {
                return@withContext ArchivedReplayHistory(warning = "$fileName 文件头或月度索引无效，缺失区间将通过券商补齐")
            }
            val warning = warnings.takeIf { it.isNotEmpty() }?.joinToString("、")
                ?.let { "$fileName 的 $it 无法读取，缺失区间将通过券商补齐" }
            ArchivedReplayHistory(CachedCandleHistory(candles, coverage), warning)
        }

    private data class Schema(val extraCount: Int, val intervalVolume: Int?, val volume: Int?)
    private data class MonthBlock(val month: LocalDate, val rows: Int, val first: Long, val last: Long,
        val offset: Long, val bytes: Int, val scale: Int, val width: Int)

    private fun readIndex(input: KxzArchiveInput, product: String, period: String): Pair<Schema, List<MonthBlock>> {
        val header = KxzBuffer(input.read(0, 24))
        require(header.take(8).decodeToString() == "UTKXZ002")
        val indexOffset = header.getLong()
        val count = header.getInt()
        val metaSize = header.getInt()
        require(count in 1..120_000 && metaSize in 1..65_536)
        require(indexOffset == input.length - 41L * count && indexOffset > 24L + metaSize)
        val meta = Json.parseToJsonElement(input.read(24, metaSize).decodeToString()).jsonObject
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
        var next = 24L + metaSize
        val index = KxzBuffer(input.read(indexOffset, count * 41))
        val blocks = ArrayList<MonthBlock>(count)
        repeat(count) {
            val yearMonth = index.getInt()
            require(yearMonth in 197001..999912 && yearMonth % 100 in 1..12)
            val month = LocalDate(yearMonth / 100, yearMonth % 100, 1)
            val block = MonthBlock(month, index.getInt(), index.getLong(), index.getLong(), index.getLong(),
                index.getInt(), index.getInt(), index.getByte())
            val monthStart = month.atStartOfDayIn(TimeZone.UTC).epochSeconds
            val monthEnd = month.plus(1, DateTimeUnit.MONTH).atStartOfDayIn(TimeZone.UTC).epochSeconds
            val maxRows = (monthEnd - monthStart) / (if (period == "1day") 86400 else 60)
            require(block.rows in 1..maxRows && block.width in listOf(4, 8) && block.scale in 0..100_000_000)
            require(block.scale != 0 || block.width == 8)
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
        val minuteLast = try {
            open("${product}_1min.kxz")?.use { readIndex(it, product, "1min").second.last().last } ?: return null
        } catch (_: KxzArchiveIOException) { return null }
        catch (_: IllegalArgumentException) { return null }
        val tradeDate = Instant.fromEpochSeconds(dailyLast).toLocalDateTime(TimeZone.UTC).date
        val close = tradeDate.atStartOfDayIn(TimeZone.UTC).epochSeconds + 17 * 3600
        val open = close - 23 * 3600
        return dailyLast.takeIf { minuteLast in open until close }
    }

    private fun decode(input: KxzArchiveInput, schema: Schema, block: MonthBlock, frame: Timeframe, factor: Double,
        range: CandleHistorySpan): List<Candle> {
        val compressed = input.read(block.offset, block.bytes)
        val raw = decompress(compressed, rawSize(schema, block))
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
                val open = addExact(previousClose, fromKxzZigzag(opening))
                val close = addExact(open, fromKxzZigzag(closing))
                previousClose = close
                if (time !in range.start until range.end) continue
                o = (open * ratio).roundToLong()
                h = (addExact(maxOf(open, close), high) * ratio).roundToLong()
                l = (addExact(minOf(open, close), -low) * ratio).roundToLong()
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
        private val eastern = TimeZone.of("America/New_York")

        private fun rawSize(schema: Schema, block: MonthBlock) =
            schema.extraCount + block.rows * block.width * (5 + schema.extraCount)

        private fun timestamp(wallSeconds: Long, frame: Timeframe): Long {
            if (frame == Timeframe.D1) return wallSeconds * 1000
            // IQFeed minute history is Eastern time and the export labels the interval at its end.
            val boundary = Instant.fromEpochSeconds(wallSeconds).toLocalDateTime(TimeZone.UTC).toInstant(eastern)
            return boundary.toEpochMilliseconds() - frame.millis
        }

        private fun errorInvalid(): Nothing = throw IllegalArgumentException("Invalid KXZ column metadata")
        private fun addExact(a: Long, b: Long): Long {
            val sum = a + b
            if (((a xor sum) and (b xor sum)) < 0) throw ArithmeticException("KXZ price overflow")
            return sum
        }
    }
}
