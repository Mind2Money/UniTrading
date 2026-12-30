package com.unitrading.broker.marketdata

import com.unitrading.broker.*
import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.*

internal actual fun platformTapeArchive(route: String): TapeArchive? {
    val local = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
    val app = if (local != null) File(local, "UniTrading") else File(System.getProperty("user.home"), ".unitrading")
    return DesktopTapeArchive(File(app, "cache/order-flow"), route)
}

/** An atomic initial image and independent, checksummed append frames. The header
 * binds every frame to the resolved contract, price scale, route and calendar. */
internal class DesktopTapeArchive(private val root: File, private val route: String) : TapeArchive {
    private companion object {
        const val MAGIC = 0x55544631 // UTF1
        const val KEEP_MS = 30L * 86_400_000
        const val MAX_FRAME = 16_384
        const val MAX_BYTES = 2_000_000
        val lock = Any()
        val names = Regex("utof1_([0-9]+)_[a-f0-9]{64}\\.ticks(?:\\.[a-f0-9-]+\\.tmp)?")
    }
    private val writer by lazy { UUID.randomUUID() }
    private var committed = 0L
    private var lastPurge = 0L

    override suspend fun purge(now: Long) = withContext(Dispatchers.IO) {
        if (now - lastPurge < 3_600_000L) return@withContext
        lastPurge = now
        for (file in root.listFiles() ?: return@withContext) {
            val name = names.matchEntire(file.name) ?: continue
            val open = name.groupValues[1].toLongOrNull() ?: continue
            if (file.isFile && (open <= now - KEEP_MS || file.name.endsWith(".tmp") && file.lastModified() < now - 86_400_000L))
                file.delete()
        }
    }

    private fun id(key: TradeContract, intervals: List<CmeElectronicSession>): ByteArray {
        val spec = key.instrument
        val data = ByteArrayOutputStream()
        DataOutputStream(data).use { out ->
            out.writeUTF(route)
            out.writeUTF(key.session.provider.name)
            out.writeUTF(spec.symbol)
            out.writeInt(spec.priceDecimals)
            out.writeLong(spec.tickSize)
            intervals.forEach { out.writeLong(it.openMs); out.writeLong(it.closeMs) }
        }
        return MessageDigest.getInstance("SHA-256").digest(data.toByteArray())
    }
    private fun path(key: TradeContract, identity: ByteArray): File {
        val name = identity.joinToString("") { (it.toInt() and 255).toString(16).padStart(2,'0') }
        return File(root, "utof1_${key.tradingDay.openMs}_$name.ticks")
    }
    private fun header(file: RandomAccessFile, identity: ByteArray): UUID {
        file.seek(0)
        require(file.readInt() == MAGIC && ByteArray(identity.size).also(file::readFully).contentEquals(identity))
        return UUID(file.readLong(),file.readLong())
    }

    override suspend fun restore(key: TradeContract, intervals: List<CmeElectronicSession>, now: Long): TradeWindow? =
        withContext(Dispatchers.IO) {
            purge(now)
            if (!key.tradingDay.contains(now) || intervals.dayBounds() != key.tradingDay) return@withContext null
            val identity = id(key, intervals)
            val file = path(key, identity)
            if (!file.isFile) return@withContext null
            val window = TradeWindow(key, null, intervals)
            RandomAccessFile(file, "r").use { input ->
                val length = synchronized(lock) { header(input, identity); input.length() }
                while (input.filePointer < length) {
                    ensureActive()
                    val size = input.readInt()
                    require(size in 1..MAX_BYTES && input.filePointer + size <= length)
                    val bytes = ByteArray(size).also(input::readFully)
                    val rows = decode(bytes)
                    val batch = window.accept(rows, TapeStatus.SUBSCRIBING)
                    require(batch != null && !batch.gap && batch.added.size == rows.size && window.throughMs <= now)
                }
            }
            window.reopenDiskTail()
        }

    override suspend fun save(key: TradeContract, intervals: List<CmeElectronicSession>, rows: List<TapePrint>, first: Boolean) =
        withContext(Dispatchers.IO) {
            if (rows.isEmpty()) return@withContext
            purge(rows.last().trade.timeMs)
            val identity = id(key, intervals)
            val file = path(key, identity)
            if (first) {
                Files.createDirectories(root.toPath())
                val tmp = File(root, "${file.name}.$writer.tmp")
                try {
                    RandomAccessFile(tmp, "rw").use { out ->
                        out.setLength(0)
                        out.writeInt(MAGIC)
                        out.write(identity)
                        out.writeLong(writer.mostSignificantBits)
                        out.writeLong(writer.leastSignificantBits)
                        for (at in rows.indices step MAX_FRAME) {
                            ensureActive()
                            val bytes = encode(rows, at)
                            out.writeInt(bytes.size)
                            out.write(bytes)
                        }
                        committed = out.length()
                        out.fd.sync()
                    }
                    synchronized(lock) {
                        Files.move(tmp.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
                    }
                } finally { tmp.delete() }
            } else {
                for (at in rows.indices step MAX_FRAME) {
                    ensureActive()
                    val bytes = encode(rows, at)
                    synchronized(lock) {
                        // A superseded stream flushing its last batch cannot extend a new snapshot.
                        require(file.isFile && committed > 0)
                        RandomAccessFile(file, "rw").use { out ->
                            require(header(out, identity) == writer && out.length() == committed)
                            out.seek(committed)
                            out.writeInt(bytes.size)
                            out.write(bytes)
                            committed = out.filePointer
                        }
                    }
                }
            }
            Unit
        }

    private fun DataOutputStream.signed(value: Long) {
        var n = (value shl 1) xor (value shr 63)
        while (n ushr 7 != 0L) { writeByte((n.toInt() and 127) or 128); n = n ushr 7 }
        writeByte(n.toInt())
    }
    private fun DataInputStream.signed(): Long {
        var value = 0L
        for (shift in 0..63 step 7) {
            val b = readUnsignedByte()
            require(shift < 63 || b <= 1)
            value = value or ((b and 127).toLong() shl shift)
            if (b < 128) return (value ushr 1) xor -(value and 1L)
        }
        error("Corrupt tick integer")
    }

    // Encode differences, not decimal strings. Preserve unknown sides, provenance,
    // same-time multiplicity, microseconds and optional venue identifiers/quotes.
    private fun encode(rows: List<TapePrint>, start: Int): ByteArray {
        val buffer = ByteArrayOutputStream()
        var lastTime = 0L
        var lastPrice = 0L
        var lastId = 0L
        DataOutputStream(BufferedOutputStream(GZIPOutputStream(buffer, 8192))).use { out ->
            val n = minOf(MAX_FRAME, rows.size - start)
            out.writeInt(n)
            for (i in start until start + n) {
                val t = rows[i].trade
                val side = when (t.aggressor) { Side.BUY -> 1; Side.SELL -> 2; null -> 0 }
                var flags = if (t.directionSource == DirectionSource.BID_ASK_INFERRED) side or 4 else side
                if (t.timeUs != null) flags = flags or 8
                if (t.tradeId != null) flags = flags or 16
                if (t.bid != null) flags = flags or 32
                if (t.ask != null) flags = flags or 64
                out.writeByte(flags)
                out.signed(t.timeMs - lastTime)
                out.signed(t.price - lastPrice)
                out.signed(t.size)
                t.timeUs?.let { out.signed(it - t.timeMs * 1000) }
                t.tradeId?.let { out.signed(it - lastId); lastId = it }
                t.bid?.let { out.signed(it - t.price) }
                t.ask?.let { out.signed(it - t.price) }
                lastTime = t.timeMs
                lastPrice = t.price
            }
        }
        return buffer.toByteArray().also { require(it.size in 1..MAX_BYTES) }
    }
    private fun decode(bytes: ByteArray): List<MarketTrade> {
        var time = 0L
        var price = 0L
        var lastId = 0L
        DataInputStream(BufferedInputStream(GZIPInputStream(bytes.inputStream(),8192))).use { input ->
            val count = input.readInt()
            require(count in 1..MAX_FRAME)
            val rows = List(count) {
                val flags = input.readUnsignedByte()
                require(flags < 128 && flags and 3 != 3)
                val side = when (flags and 3) { 1 -> Side.BUY; 2 -> Side.SELL; else -> null }
                val origin = when {
                    flags and 4 != 0 -> DirectionSource.BID_ASK_INFERRED
                    side != null -> DirectionSource.NATIVE
                    else -> DirectionSource.UNKNOWN
                }
                time += input.signed()
                price += input.signed()
                val size = input.signed()
                val us = if (flags and 8 != 0) time * 1000 + input.signed() else null
                val id = if (flags and 16 != 0) (lastId + input.signed()).also { lastId = it } else null
                val bid = if (flags and 32 != 0) price + input.signed() else null
                val ask = if (flags and 64 != 0) price + input.signed() else null
                MarketTrade(time, price, size, side, id, bid, ask, origin, us)
            }
            require(input.read() == -1) // force GZIP CRC / size verification
            return rows
        }
    }
}
