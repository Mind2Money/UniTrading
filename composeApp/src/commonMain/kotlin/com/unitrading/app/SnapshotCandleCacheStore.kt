package com.unitrading.app

import com.unitrading.broker.CandleCacheStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Reuse the platform's atomic snapshot storage, outside the UI and socket event threads. */
internal class SnapshotCandleCacheStore(private val store: SnapshotStore) : CandleCacheStore {
    private val mutex = Mutex()
    private var generation = 0L
    private var allClearedAt = 0L
    private val symbolClearedAt = mutableMapOf<String, Long>()
    private val providerClearedAt = mutableMapOf<CandleCacheProvider, Long>()
    private var continuousClearedAt = 0L
    private val continuousSymbolClearedAt = mutableMapOf<String, Long>()
    private val providerSymbolClearedAt = mutableMapOf<Pair<CandleCacheProvider, String>, Long>()

    /** Old connections and their delayed saves cannot recreate a cache after it was cleared. */
    override suspend fun newSession(): CandleCacheStore = mutex.withLock {
        val started = generation
        object : CandleCacheStore {
            override suspend fun read(key: String): String? = this@SnapshotCandleCacheStore.read(key)
            override suspend fun tail(key: String, limit: Int) = this@SnapshotCandleCacheStore.tail(key, limit)
            override suspend fun write(key: String, value: String) = withContext(Dispatchers.Default) {
                mutex.withLock { if (isCurrent(key, started)) store.write(key, value) }
            }
            override suspend fun update(key: String, transform: (String?) -> String?) = withContext(Dispatchers.Default) {
                mutex.withLock { if (isCurrent(key, started)) transform(store.read(key))?.let { store.write(key, it) } }
            }
            override suspend fun keys(prefix: String) = this@SnapshotCandleCacheStore.keys(prefix)
            override suspend fun delete(key: String) = withContext(Dispatchers.Default) {
                mutex.withLock { if (isCurrent(key, started)) store.delete(key) }
            }
            override suspend fun newSession(): CandleCacheStore = this@SnapshotCandleCacheStore.newSession()
        }
    }

    /** Caller holds [mutex]. Non-chart state remains account-specific and is never fenced. */
    private fun isCurrent(key: String, started: Long): Boolean {
        val symbol = symbolForCacheKey(key) ?: return true
        val provider = candleCacheProviderForKey(key)
        val continuous = !isNativeContinuousCacheKey(key) ||
            started >= continuousClearedAt && started >= (continuousSymbolClearedAt[symbol] ?: 0L)
        return continuous && started >= allClearedAt && started >= (symbolClearedAt[symbol] ?: 0L) &&
            (provider == null || started >= (providerClearedAt[provider] ?: 0L) &&
                started >= (providerSymbolClearedAt[provider to symbol] ?: 0L))
    }
    override suspend fun read(key: String): String? = withContext(Dispatchers.Default) {
        if (store.atomicConcurrentReads) store.read(key) else mutex.withLock { store.read(key) }
    }
    override suspend fun tail(key: String, limit: Int): String? = withContext(Dispatchers.Default) {
        if (store.atomicConcurrentReads) store.tail(key, limit) else mutex.withLock { store.tail(key, limit) }
    }
    override suspend fun write(key: String, value: String) = withContext(Dispatchers.Default) { mutex.withLock { store.write(key, value) } }
    override suspend fun update(key: String, transform: (String?) -> String?) {
        withContext(Dispatchers.Default) {
            mutex.withLock { transform(store.read(key))?.let { store.write(key, it) } }
        }
    }
    override suspend fun keys(prefix: String): List<String> = withContext(Dispatchers.Default) {
        mutex.withLock { store.keys().filter { it.startsWith(prefix) } }
    }
    override suspend fun delete(key: String) = withContext(Dispatchers.Default) { mutex.withLock { store.delete(key) } }

    suspend fun deleteContinuous(selection: Set<String>?) = withContext(Dispatchers.Default) {
        mutex.withLock {
            generation++
            if (selection == null) {
                continuousClearedAt = generation
                continuousSymbolClearedAt.clear()
            } else selection.forEach { continuousSymbolClearedAt[it] = generation }
            store.keys().filter { key -> isNativeContinuousCacheKey(key) &&
                (selection == null || symbolForCacheKey(key) in selection) }.forEach(store::delete)
        }
    }
    suspend fun relatedNativeCacheSymbols(selection: Set<String>): Set<String> = withContext(Dispatchers.Default) {
        mutex.withLock {
            val roots = selection.mapNotNull { com.unitrading.broker.nativeFuturesProduct(it) }.toSet()
            val rawNames = store.keys().filter { it.startsWith("candles-v1-native-dated-") }
                .mapNotNull(::symbolForCacheKey).filter { com.unitrading.broker.futuresProductCode(it) in roots }
            selection + rawNames
        }
    }
    suspend fun sizes(matches: (String) -> Boolean): List<Pair<String, Long>> = withContext(Dispatchers.Default) {
        mutex.withLock { store.keys().filter(matches).mapNotNull { key -> store.sizeBytes(key)?.let { key to it } } }
    }
    suspend fun deleteCharts(selection: Set<String>?, provider: CandleCacheProvider? = null) = withContext(Dispatchers.Default) {
        mutex.withLock {
            generation++
            if (provider == null) {
                if (selection == null) { allClearedAt = generation; symbolClearedAt.clear(); providerClearedAt.clear(); providerSymbolClearedAt.clear() }
                else selection.forEach { symbolClearedAt[it] = generation }
            } else if (selection == null) providerClearedAt[provider] = generation
            else selection.forEach { providerSymbolClearedAt[provider to it] = generation }
            store.keys().filter { key -> (provider == null || candleCacheProviderForKey(key) == provider) &&
                symbolForCacheKey(key)?.let { selection == null || it in selection } == true }
                .forEach(store::delete)
        }
    }
}
