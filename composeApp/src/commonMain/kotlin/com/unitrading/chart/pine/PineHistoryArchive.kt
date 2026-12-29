package com.unitrading.chart.pine

import com.unitrading.app.KxzBuffer
import com.unitrading.app.Sha256
import com.unitrading.app.SnapshotStore
import com.unitrading.broker.Candle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlin.io.encoding.Base64

/**
 * Optional, local, disposable numeric results. A bucket collision is a miss. Files never
 * contain source, argument text, instrument names, account IDs, or interpreter state.
 * Use the platform's atomic local candle store, outside workspace and community sync.
 */
internal class PineHistoryArchive(private val store: SnapshotStore) {
    private val lock = Mutex()

    fun forChart(source: String, libraries: Map<String, String>): Chart? {
        if ("import" !in source && "request" !in source || licensedId(source) != null) return null
        return Chart(source, libraries)
    }

    inner class Chart(private val source: String, private val libraries: Map<String, String>) {
        private val identity by lazy {
            digest {
                field(source)
                for ((path, body) in libraries.entries.sortedBy { it.key }) {
                    field(path)
                    field(body)
                }
            }
        }

        fun series(site: PineTargetSite, signature: PineTargetSignature, candles: List<Candle>,
            windows: List<PineSecurityWindow>, metrics: PineExecutionMetrics?, compute: () -> PineTargetEvaluation,
        ): PineTargetEvaluation {
            if (candles.size !in MIN_ROWS..MAX_PINE_BARS || windows.size != candles.size ||
                !signature.confirmed || signature.alertCalculation || signature.replay ||
                signature.metadataKey != null || site.heikinAshi || site.priceChart != null) return compute()
            val address = digest {
                field(identity)
                for (location in signature.script.program.libraryLocations) {
                    pineBundledLibraries[location.path]?.let { field(location.path); field(it) }
                }
                field(site.scope)
                field(site.symbol)
                field(site.resolution.period)
                field(site.call.toString())
                field(site.intrabars.toString())
                field(signature.instrument.toString())
                field(signature.mainTickerId)
                field(signature.mainPeriod)
                field(signature.regular.toString())
                field(signature.electronic.toString())
                field(signature.foreground.toString())
                field(signature.background.toString())
                for ((key, value) in signature.inputs.entries.sortedBy { it.key }) {
                    field(key)
                    field(value)
                }
            }
            val key = "pine-history-v1-" + (address.take(2).toInt(16) % SLOTS)
            // Include both edges of every session window, including early closes and calendar corrections.
            val data = KxzBuffer(ByteArray(candles.size * 65))
            candles.forEachIndexed { i, c ->
                data.putLong(c.timeMs)
                data.putLong(c.open)
                data.putLong(c.high)
                data.putLong(c.low)
                data.putLong(c.close)
                data.putByte(if (c.volume == null) 0 else 1)
                data.putLong(c.volume ?: 0L)
                data.putLong(windows[i].start)
                data.putLong(windows[i].end)
            }
            val stamp = Sha256.digest(address.encodeToByteArray() + data.data)
            attempt {
                if ((store.sizeBytes(key) ?: return@attempt null) !in 1L..MAX_FILE_BYTES.toLong()) return@attempt null
                val raw = store.read(key) ?: return@attempt null
                if (raw.length > MAX_FILE_BYTES || raw.length < 2 || raw.first() != '"' || raw.last() != '"') return@attempt null
                val bytes = Base64.decode(raw.substring(1, raw.lastIndex))
                if (bytes.size < 65 || !stamp.contentEquals(bytes.copyOfRange(0, 32))) return@attempt null
                val body = bytes.copyOfRange(0, bytes.size - 32)
                if (!Sha256.digest(body).contentEquals(bytes.copyOfRange(body.size, bytes.size))) return@attempt null
                val buffer = KxzBuffer(body, stamp.size)
                val values = List(candles.size) { buffer.readValue() }
                if (buffer.position != body.size) return@attempt null
                metrics?.let { it.historyHits++ }
                PineTargetEvaluation(windows to values)
            }?.let { return it }

            // Never hold a file lock during compilation, evaluation, or a cancellation check.
            val result = compute()
            if (result.series.second.size != candles.size || result.series.first != windows) return result
            attempt {
                val buffer = KxzBuffer(ByteArray(MAX_BODY_BYTES))
                buffer.put(stamp)
                for (value in result.series.second) if (!buffer.writeValue(value)) return@attempt null
                val body = buffer.data.copyOf(buffer.position)
                val payload = Base64.encode(body + Sha256.digest(body))
                store.write(key, "\"$payload\"")
            }
            return result
        }
    }

    private fun <T> attempt(action: () -> T?): T? {
        if (!lock.tryLock()) return null
        return try { action() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null } // Corrupt, missing or read-only cache. The chart remains usable.
        finally { lock.unlock() }
    }

    private companion object {
        const val SLOTS = 128
        const val MIN_ROWS = 128
        const val MAX_FILE_BYTES = 192 * 1024
        const val MAX_BODY_BYTES = MAX_FILE_BYTES / 4 * 3 - 36

        fun StringBuilder.field(s: String) { append(s.length).append(':').append(s) }
        fun digest(build: StringBuilder.() -> Unit) = Sha256.digest(buildString(build).encodeToByteArray()).toHexString()

        fun KxzBuffer.writeValue(value: Any?, tuple: Boolean = true): Boolean {
            if (data.size - position < 9) return false
            when (value) {
                null -> putByte(0)
                is Double -> { putByte(1); putLong(value.toRawBits()) }
                is Boolean -> putByte(if (value) 2 else 3)
                is PineTuple -> {
                    if (!tuple || value.values.size !in 1..32) return false
                    putByte(4)
                    putByte(value.values.size)
                    for (item in value.values) if (!writeValue(item, false)) return false
                }
                else -> return false
            }
            return true
        }

        fun KxzBuffer.readValue(tuple: Boolean = true): Any? = when (getByte()) {
            0 -> null
            1 -> Double.fromBits(getLong())
            2 -> true
            3 -> false
            4 -> {
                val columns = getByte()
                require(tuple && columns in 1..32)
                PineTuple(List(columns) { readValue(false) })
            }
            else -> error("Unknown Pine history value")
        }
    }
}
