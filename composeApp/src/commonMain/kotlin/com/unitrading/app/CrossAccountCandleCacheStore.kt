package com.unitrading.app

import com.unitrading.broker.CandleCacheStore

/** Share chart candles only between logins on the same provider and data environment.
 *  Account-specific state such as continuous-contract matching retains its original key. */
internal class CrossAccountCandleCacheStore(
    private val delegate: CandleCacheStore,
    private val accountNamespace: String,
    private val sharedNamespace: String,
) : CandleCacheStore {
    private fun shared(key: String): String {
        if (!key.startsWith("candles-v1-") && !key.startsWith("range-candles-v1-")) return key
        if (key.startsWith("candles-v1-native-dated-v2-")) return key
        return key.replace("-$accountNamespace-", "-$sharedNamespace-")
    }

    override suspend fun read(key: String): String? {
        val target = shared(key)
        val existing = delegate.read(target)
        if (existing != null || target == key) return existing
        // Preserve the current login's old cache after upgrade and make it available to other logins.
        val old = delegate.read(key) ?: return null
        var migrated = old
        delegate.update(target) { current ->
            if (current == null) old else { migrated = current; null }
        }
        return migrated
    }

    override suspend fun write(key: String, value: String) { delegate.write(shared(key), value) }

    override suspend fun update(key: String, transform: (String?) -> String?) {
        val target = shared(key)
        val legacy = if (target != key) delegate.read(key) else null
        delegate.update(target) { current -> transform(current ?: legacy) }
    }

    override suspend fun tail(key: String, limit: Int): String? =
        if (shared(key) == key) delegate.tail(key, limit) else read(key)?.takeLast(limit)

    override suspend fun keys(prefix: String) = delegate.keys(prefix)
    override suspend fun delete(key: String) = delegate.delete(shared(key))

    override suspend fun newSession(): CandleCacheStore =
        CrossAccountCandleCacheStore(delegate.newSession(), accountNamespace, sharedNamespace)
}
