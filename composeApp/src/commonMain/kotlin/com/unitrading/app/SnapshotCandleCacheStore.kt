package com.unitrading.app

import com.unitrading.tradovate.CandleCacheStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Reuse the platform's atomic snapshot storage, outside the UI and socket event threads. */
internal class SnapshotCandleCacheStore(private val store: SnapshotStore) : CandleCacheStore {
    private val mutex = Mutex()
    override suspend fun read(key: String): String? = withContext(Dispatchers.Default) { mutex.withLock { store.read(key) } }
    override suspend fun write(key: String, value: String) = withContext(Dispatchers.Default) { mutex.withLock { store.write(key, value) } }
    suspend fun keys(): List<String> = withContext(Dispatchers.Default) { mutex.withLock { store.keys() } }
    suspend fun deleteWhere(matches: (String) -> Boolean) = withContext(Dispatchers.Default) {
        mutex.withLock { store.keys().filter(matches).forEach(store::delete) }
    }
}
