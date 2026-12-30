package com.unitrading.broker.marketdata

import com.unitrading.broker.CmeElectronicSession
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.time.TimeSource

/** One store per quote login, never a store of orders, credentials, positions or balances. */
internal interface TapeArchive {
    suspend fun purge(now: Long)
    suspend fun restore(key: TradeContract, intervals: List<CmeElectronicSession>, now: Long): TradeWindow?
    suspend fun save(key: TradeContract, intervals: List<CmeElectronicSession>, rows: List<TapePrint>, first: Boolean)
}

internal expect fun platformTapeArchive(route: String): TapeArchive?

/** The stream actor is the only sender. Updates are immutable, so compression and file
 * access never hold stream or broker locks. If the disk stalls, stop at a valid prefix. */
internal class TapeRecorder(
    private val store: TapeArchive, private val contract: TradeContract, private val intervals: List<CmeElectronicSession>,
    private val scope: CoroutineScope,
) {
    private val queue = Channel<List<TapePrint>>(128)
    private var started = false
    fun start(rows: List<TapePrint>) {
        if (started || rows.isEmpty()) return
        started = true
        scope.launch(Dispatchers.Default) {
            try {
                store.save(contract, intervals, rows, first = true)
                while (isActive) {
                    val next = queue.receiveCatching().getOrNull() ?: break
                    val pending = ArrayList<TapePrint>()
                    pending.addAll(next)
                    val start = TimeSource.Monotonic.markNow()
                    while (pending.size < TAPE_CAPACITY) {
                        val remaining = 60_000L - start.elapsedNow().inWholeMilliseconds
                        if (remaining <= 0) break
                        val more = withTimeoutOrNull(remaining) { queue.receiveCatching().getOrNull() } ?: break
                        pending.addAll(more)
                    }
                    store.save(contract, intervals, pending, first = false)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* A missing/read-only drive must not interrupt a live ticker. */ }
            finally { queue.cancel() }
        }
    }
    fun append(rows: List<TapePrint>) {
        // A quiet start may finish the history request before the first execution.
        if (!started) start(rows)
        else if (rows.isNotEmpty() && !queue.trySend(rows).isSuccess) close()
    }
    fun close() { queue.close() }
}
