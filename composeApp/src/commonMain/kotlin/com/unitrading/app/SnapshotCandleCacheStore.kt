package com.unitrading.app

import com.unitrading.broker.CandleCacheStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Reuse the platform's atomic snapshot storage, outside the UI and socket event threads. */
internal class SnapshotCandleCacheStore(private val store: SnapshotStore) : CandleCacheStore {
    private val mutex = Mutex()
    override suspend fun read(key: String): String? = withContext(Dispatchers.Default) { mutex.withLock { store.read(key) } }
    override suspend fun write(key: String, value: String) = withContext(Dispatchers.Default) { mutex.withLock { store.write(key, value) } }
    override suspend fun update(key: String, transform: (String?) -> String?) {
        withContext(Dispatchers.Default) {
            mutex.withLock { transform(store.read(key))?.let { store.write(key, it) } }
        }
    }
    suspend fun sizes(matches: (String) -> Boolean): List<Pair<String, Long>> = withContext(Dispatchers.Default) {
        mutex.withLock { store.keys().filter(matches).mapNotNull { key -> store.sizeBytes(key)?.let { key to it } } }
    }
    suspend fun deleteWhere(matches: (String) -> Boolean) = withContext(Dispatchers.Default) {
        mutex.withLock { store.keys().filter(matches).forEach(store::delete) }
    }
}
