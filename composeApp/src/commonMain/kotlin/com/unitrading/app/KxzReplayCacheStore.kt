package com.unitrading.app

import com.unitrading.broker.Candle
import com.unitrading.broker.CandleCacheSnapshot
import com.unitrading.broker.CandleCacheStore
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.lowerBound
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Instant

internal interface ReplayCacheFiles {
    fun keys(): List<String>
    fun size(key: String): Long?
    fun read(key: String): ByteArray?
    fun write(key: String, value: ByteArray)
    fun delete(key: String)
}

internal interface KxzCompression {
    fun compress(bytes: ByteArray): ByteArray
    fun decompress(bytes: ByteArray, size: Int): ByteArray
}

/** Read old snapshots in place and remove each original only after a successful atomic KXZ write. */
internal class KxzReplayCacheStore(
    private val legacy: SnapshotStore, private val files: ReplayCacheFiles, compression: KxzCompression,
) : SnapshotStore by legacy {
    private val codec = KxzReplayCacheCodec(compression)

    override fun keys() = (files.keys() + legacy.keys()).distinct()
    override fun sizeBytes(key: String) = files.size(key) ?: legacy.sizeBytes(key)
    override fun delete(key: String) {
        files.delete(key)
        legacy.delete(key)
    }

    val candles: CandleCacheStore = object : CandleCacheStore {
        private fun name(key: String) = REPLAY_PREFIX + key
        override suspend fun read(key: String): String? = legacy.read(name(key))
        override suspend fun write(key: String, value: String) = writeSnapshot(key, Json.decodeFromString(value))

        override suspend fun readSnapshot(key: String, priceDecimals: Int?): CandleCacheSnapshot? {
            val name = name(key)
            val current = recover { files.read(name)?.let { codec.decode(key, it) } }
            if (current != null) return current
            val old = super.readSnapshot(key, priceDecimals)?.takeIf { it.version == 1 } ?: return null
            val snapshot = old.copy(priceDecimals = old.priceDecimals ?: priceDecimals)
            recover { writeSnapshot(key, snapshot) }
            return snapshot
        }

        override suspend fun writeSnapshot(key: String, value: CandleCacheSnapshot) {
            val name = name(key)
            files.write(name, codec.encode(key, value))
            recover { legacy.delete(name) }
        }

        override suspend fun updateSnapshot(key: String, transform: (CandleCacheSnapshot?) -> CandleCacheSnapshot?) {
            transform(readSnapshot(key))?.let { writeSnapshot(key, it) }
        }
    }

    suspend fun migrateLegacy() {
        val prefix = "${REPLAY_PREFIX}candles-v1-"
        for (name in legacy.keys()) {
            if (name.startsWith(prefix) && files.size(name) == null) candles.readSnapshot(name.removePrefix(REPLAY_PREFIX))
        }
    }

    private inline fun <T> recover(action: () -> T): T? = try { action() }
    catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { null }
}

private const val CACHE_FORMAT = "UniTrading replay cache"
private const val CACHE_COLUMNS = 8
private const val EXTRA_COLUMNS = 3
private const val MAX_BLOCK_BARS = 44_640
private const val INDEX_BYTES = 41
private val cacheMagic = "UTKXZ002".encodeToByteArray()

@Serializable
private data class ReplayCacheMetadata(
    @SerialName("Symbol") val symbol: String,
    @SerialName("Period") val period: String,
    @SerialName("CacheSeries") val series: String,
    @SerialName("PriceDecimals") val priceDecimals: Int,
    @SerialName("Coverage") val coverage: List<CandleHistorySpan>?,
    @SerialName("Source") val source: String = CACHE_FORMAT,
    @SerialName("TimeZone") val zone: String = "UTC",
    @SerialName("Columns") val columns: List<String> = listOf("DateTime", "Symbol", "Open", "High", "Low", "Close", "Volume", "VolumePresent", "Milliseconds"),
    @SerialName("DateColumn") val dateColumn: Int = 1,
    @SerialName("ClockColumn") val clockColumn: Int = 0,
    @SerialName("SymbolColumn") val symbolColumn: Int = 2,
    @SerialName("PriceColumns") val priceColumns: List<Int> = listOf(3, 4, 5, 6),
    @SerialName("ExtraColumns") val extraColumns: List<Int> = listOf(7, 8, 9),
    @SerialName("IncExtra") val incExtra: Int = 0,
    @SerialName("TotalExtra") val totalExtra: Int = 0,
    @SerialName("Delimiter") val delimiter: String = ",",
    @SerialName("DateOnly") val dateOnly: Boolean = false,
)

/** Standard KXZ v2 header, byte-shuffled bar columns and independent XZ frames. Coverage is cache metadata. */
private class KxzReplayCacheCodec(private val compression: KxzCompression) {
    private val json = Json { encodeDefaults = true }

    private data class Block(val month: Int, val rows: Int, val first: Long, val last: Long, val payload: ByteArray)

    fun encode(key: String, snapshot: CandleCacheSnapshot): ByteArray {
        require(snapshot.version == 1)
        val decimals = snapshot.priceDecimals?.coerceIn(0, 8) ?: 0
        val period = when (val id = key.substringAfterLast('-')) {
            "1" -> "1min"
            "1440" -> "1day"
            else -> if (id.endsWith('s')) id else "${id}min"
        }
        val schema = ReplayCacheMetadata(requireNotNull(symbolForCacheKey(key)), period, key, decimals, snapshot.coverage)
        val meta = json.encodeToString(schema).encodeToByteArray()
        val bars = snapshot.candles
        val blocks = mutableListOf<Block>()
        var start = 0
        while (start < bars.size) {
            val first = bars[start].timeMs
            val date = Instant.fromEpochMilliseconds(first).toLocalDateTime(TimeZone.UTC).date
            val month = LocalDate(date.year, date.month, 1)
            val nextMonth = month.plus(1, DateTimeUnit.MONTH).atStartOfDayIn(TimeZone.UTC).toEpochMilliseconds()
            val end = minOf(lowerBound(bars, nextMonth), start + MAX_BLOCK_BARS)
            require(end > start)
            val group = bars.subList(start, end)
            blocks += Block(date.year * 100 + date.month.ordinal + 1, group.size, first / 1_000,
                group.last().timeMs / 1_000, encodeBlock(group))
            start = end
        }
        val dataOffset = cacheMagic.size + 16 + meta.size
        val indexOffset = dataOffset.toLong() + blocks.sumOf { it.payload.size.toLong() }
        val size = indexOffset + INDEX_BYTES.toLong() * blocks.size
        require(size <= Int.MAX_VALUE)
        val output = CacheBuffer(ByteArray(size.toInt()))
        output.put(cacheMagic)
        output.putLong(indexOffset)
        output.putInt(blocks.size)
        output.putInt(meta.size)
        output.put(meta)
        blocks.forEach { output.put(it.payload) }
        var offset = dataOffset.toLong()
        val scale = (1..decimals).fold(1) { n, _ -> n * 10 }
        for (block in blocks) {
            output.putInt(block.month)
            output.putInt(block.rows)
            output.putLong(block.first)
            output.putLong(block.last)
            output.putLong(offset)
            output.putInt(block.payload.size)
            output.putInt(scale)
            output.putByte(8)
            offset += block.payload.size
        }
        return output.data
    }

    private fun encodeBlock(bars: List<Candle>): ByteArray {
        val raw = ByteArray(EXTRA_COLUMNS + CACHE_COLUMNS * bars.size * 8)
        raw.fill(1, 0, EXTRA_COLUMNS)
        val words = KxzWords(raw, bars.size, 8, EXTRA_COLUMNS)
        var previousSecond = bars.first().timeMs / 1_000
        var previousClose = 0L
        for ((row, bar) in bars.withIndex()) {
            val second = bar.timeMs / 1_000
            require(bar.open > 0 && bar.low > 0 && bar.close > 0 &&
                bar.high >= maxOf(bar.open, bar.close) && bar.low <= minOf(bar.open, bar.close))
            words[row, 0] = second - previousSecond
            words[row, 1] = toKxzZigzag(bar.open - previousClose)
            words[row, 2] = bar.high - maxOf(bar.open, bar.close)
            words[row, 3] = minOf(bar.open, bar.close) - bar.low
            words[row, 4] = toKxzZigzag(bar.close - bar.open)
            words[row, 5] = bar.volume ?: 0
            words[row, 6] = if (bar.volume != null) 1 else 0
            words[row, 7] = bar.timeMs % 1_000
            previousSecond = second
            previousClose = bar.close
        }
        return compression.compress(raw)
    }

    fun decode(key: String, payload: ByteArray): CandleCacheSnapshot {
        val input = CacheBuffer(payload)
        require(input.take(cacheMagic.size).contentEquals(cacheMagic))
        val index = input.getLong()
        val count = input.getInt()
        val metaSize = input.getInt()
        require(count in 0..120_000 && metaSize > 0 && index == payload.size - INDEX_BYTES.toLong() * count)
        require(metaSize <= index - input.position)
        val meta = json.decodeFromString<ReplayCacheMetadata>(input.take(metaSize).decodeToString())
        require(meta.series == key && meta.source == CACHE_FORMAT && meta.priceDecimals in 0..8)
        var nextOffset = input.position
        input.position = index.toInt()
        val result = ArrayList<Candle>()
        val scale = (1..meta.priceDecimals).fold(1) { n, _ -> n * 10 }
        repeat(count) {
            val month = input.getInt()
            val rows = input.getInt()
            val first = input.getLong()
            val last = input.getLong()
            val offset = input.getLong()
            val length = input.getInt()
            require(month in 197001..999912 && month % 100 in 1..12 && rows in 1..MAX_BLOCK_BARS)
            require(first in 0..(Long.MAX_VALUE / 1000 - 1) && last >= first && last - first < 2_678_400)
            require(input.getInt() == scale && input.getByte() == 8 && offset == nextOffset.toLong() && length in 1..(index.toInt() - nextOffset))
            val size = EXTRA_COLUMNS + CACHE_COLUMNS * rows * 8
            val raw = compression.decompress(payload.copyOfRange(nextOffset, nextOffset + length), size)
            decodeBlock(result, raw, rows, first, last)
            nextOffset += length
        }
        require(nextOffset.toLong() == index)
        return CandleCacheSnapshot(candles = result, coverage = meta.coverage, priceDecimals = meta.priceDecimals)
    }

    private fun decodeBlock(result: MutableList<Candle>, raw: ByteArray, rows: Int, first: Long, last: Long) {
        val words = KxzWords(raw, rows, 8, EXTRA_COLUMNS)
        var stamp = first
        var previousClose = 0L
        for (row in 0 until rows) {
            val diff = words[row, 0]
            require(diff in 0..(last - stamp) && (row != 0 || diff == 0L))
            stamp += diff
            val millis = words[row, 7]
            require(millis in 0..999 && stamp in 0..(Long.MAX_VALUE / 1_000 - 1))
            val time = stamp * 1_000 + millis
            require(result.lastOrNull()?.let { time > it.timeMs } != false)
            val open = previousClose + fromKxzZigzag(words[row, 1])
            val close = open + fromKxzZigzag(words[row, 4])
            val high = maxOf(open, close) + words[row, 2]
            val low = minOf(open, close) - words[row, 3]
            val volume = words[row, 5]
            val present = words[row, 6]
            require(low > 0 && open >= low && close >= low && high >= maxOf(open, close) && volume >= 0 && present in 0..1)
            result.add(Candle(time, open, high, low, close, volume.takeIf { present == 1L }))
            previousClose = close
        }
        require(stamp == last)
    }
}

internal class KxzWords(private val data: ByteArray, private val rows: Int, private val width: Int, private val extras: Int) {
    operator fun get(row: Int, column: Int): Long {
        val start = extras + column * rows * width + row
        var word = 0L
        for (byte in 0 until width) word = word or ((data[start + byte * rows].toLong() and 255) shl (8 * byte))
        return word
    }

    operator fun set(row: Int, column: Int, value: Long) {
        val start = extras + column * rows * width + row
        for (byte in 0 until width) data[start + byte * rows] = (value ushr (8 * byte)).toByte()
    }
}

internal fun fromKxzZigzag(word: Long): Long = (word ushr 1) xor -(word and 1)
private fun toKxzZigzag(word: Long): Long = (word shl 1) xor (word shr 63)

private class CacheBuffer(val data: ByteArray, var position: Int = 0) {
    fun put(bytes: ByteArray) {
        bytes.copyInto(data, position)
        position += bytes.size
    }
    fun putByte(value: Int) { data[position++] = value.toByte() }
    fun putInt(value: Int) { repeat(4) { putByte(value ushr (8 * it)) } }
    fun putLong(value: Long) { repeat(8) { putByte((value ushr (8 * it)).toInt()) } }
    fun take(count: Int) = data.copyOfRange(position, position + count).also { position += count }
    fun getByte(): Int = data[position++].toInt() and 255
    fun getInt(): Int = (0..3).fold(0) { value, byte -> value or (getByte() shl (8 * byte)) }
    fun getLong(): Long = (0..7).fold(0L) { value, byte -> value or (getByte().toLong() shl (8 * byte)) }
}
