package com.unitrading.app

import com.unitrading.rithmic.RithmicRatioStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** User-specified conversion only. Numeric capacities and broker RMS responses are never persisted here. */
internal class LocalRithmicRatios(private val store: SnapshotStore) : RithmicRatioStore {
    private val key = "rithmic-micro-ratios-v1"
    private fun id(broker: String, account: String) = Json.encodeToString(listOf(broker, account))
    private fun load() = store.read(key)?.let { Json.decodeFromString<Map<String, Int>>(it) }.orEmpty()

    override suspend fun read(brokerId: String, accountId: String) = withContext(Dispatchers.Default) {
        mutex.withLock { load()[id(brokerId, accountId)]?.takeIf { it in 1..100 } }
    }

    override suspend fun write(brokerId: String, accountId: String, ratio: Int?) = withContext(Dispatchers.Default) {
        require(ratio == null || ratio in 1..100)
        mutex.withLock {
            val token = id(brokerId, accountId)
            val next = if (ratio == null) load() - token else load() + (token to ratio)
            store.write(key, Json.encodeToString(next))
        }
    }

    private companion object { val mutex = Mutex() }
}
