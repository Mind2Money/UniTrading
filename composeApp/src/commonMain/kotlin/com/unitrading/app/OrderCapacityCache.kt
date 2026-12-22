package com.unitrading.app

import com.unitrading.broker.Side
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class CachedCapacity(val maximum: Long, val message: String? = null)

/**
 * The last order quantity limit the server gave for each account, contract and side. It only fills the order form while
 * a check runs: the broker still validates every order, so a stale limit can never let one through.
 */
class OrderCapacityCache(private val store: SnapshotStore) {
    private val mutex = Mutex()
    private val state = MutableStateFlow(try {
        store.read(KEY)?.let { Json.decodeFromString<Map<String, CachedCapacity>>(it) }.orEmpty()
    } catch (_: Exception) { emptyMap() })
    val entries = state.asStateFlow()

    private var dirty = false

    /** Serialize whole-file writes. A reader observing a successful publication can also reopen that
     * snapshot. A failed write still publishes a session hint and will be retried on the next put. */
    suspend fun put(key: String, value: CachedCapacity): Boolean = mutex.withLock {
        if (!dirty && state.value[key] == value) return@withLock true
        val next = state.value + (key to value)
        // Once started the synchronous write cannot be interrupted. Do not release the mutex
        // (or lose the corresponding in-memory state) while an older writer can still finish.
        withContext(NonCancellable) {
            dirty = try {
                withContext(Dispatchers.Default) { store.write(KEY, Json.encodeToString(next)) }
                false
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { true }
            state.value = next
            !dirty
        }
    }

    /**
     * Search seeds only. Neither an opposite-side hint nor another contract establishes any
     * current limit. Even an exact key in order-capacity-v1 lacks time, price and risk versions.
     */
    fun hint(brokerId: String, accountId: String, symbol: String, side: Side): Long? {
        val known = state.value
        val other = if (side == Side.BUY) Side.SELL else Side.BUY
        return (known[key(brokerId, accountId, symbol, side)] ?: known[key(brokerId, accountId, symbol, other)])?.maximum
            ?: known.filterKeys { it.startsWith("$brokerId/$accountId/") }.values.maxOfOrNull { it.maximum }
    }

    companion object {
        private const val KEY = "order-capacity-v1"
        fun key(brokerId: String, accountId: String, symbol: String, side: Side) = "$brokerId/$accountId/$symbol/$side"
    }
}
