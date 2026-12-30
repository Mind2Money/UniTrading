package com.unitrading.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

enum class CandleCacheProvider(val label: String) { TRADOVATE("Tradovate"), RITHMIC("Rithmic") }

internal fun candleCacheProviderForBroker(id: String): CandleCacheProvider? = when {
    id.startsWith("tradovate-") -> CandleCacheProvider.TRADOVATE
    id.startsWith("rithmic-") -> CandleCacheProvider.RITHMIC
    else -> null
}

internal fun candleCacheProviderForKey(key: String): CandleCacheProvider? = when {
    key.startsWith("candles-v1-rithmic-") || key.startsWith("candles-v1-rth-chi0830-1515-v1-rithmic-") ||
        key.startsWith("range-candles-v1-rithmic-") -> CandleCacheProvider.RITHMIC
    key.startsWith("candles-v1-v2-") || key.startsWith("candles-v1-rth-chi0830-1515-v1-") ||
        key.startsWith("candles-v1-tradovate-") || key.startsWith("range-candles-v1-tradovate-") -> CandleCacheProvider.TRADOVATE
    else -> null
}

/** Device-wide cache limit and controls for persisted chart data, never account credentials. */
class CandleCacheSettings(private val store: SnapshotStore, val minimum: Int, val maximum: Int = if (minimum >= 50_000) 100_000 else 50_000) {
    internal val cacheStore = SnapshotCandleCacheStore(store)
    private fun limit(key: String) = MutableStateFlow(try {
        store.read(key)?.toIntOrNull()?.coerceIn(minimum, maximum) ?: minimum
    } catch (_: Exception) { minimum })
    val size = limit(KEY)
    private val rithmicSize by lazy { limit(RITHMIC_KEY) }
    fun sizeFor(provider: CandleCacheProvider) = if (provider == CandleCacheProvider.RITHMIC) rithmicSize else size
    val error = MutableStateFlow<String?>(null)
    val usage = MutableStateFlow<Map<String, Long>>(emptyMap())

    // Separate results prevent a slow disk scan for the previous tab from changing this tab's selection.
    private val providerUsage = CandleCacheProvider.entries.associateWith { MutableStateFlow<Map<String, Long>>(emptyMap()) }
    fun usageFor(provider: CandleCacheProvider) = providerUsage.getValue(provider)

    suspend fun setSize(value: Int, provider: CandleCacheProvider = CandleCacheProvider.TRADOVATE): Boolean {
        if (value !in minimum..maximum) { error.value = "请输入 $minimum 至 $maximum 之间的数量。"; return false }
        return try {
            withContext(Dispatchers.Default) { store.write(if (provider == CandleCacheProvider.RITHMIC) RITHMIC_KEY else KEY, value.toString()) }
            sizeFor(provider).value = value
            error.value = null
            true
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error.value = "缓存设置保存失败，请重试。"; false }
    }

    suspend fun refresh(provider: CandleCacheProvider? = null) {
        try {
            val result = withContext(Dispatchers.Default) {
                val totals = mutableMapOf<String, Long>()
                for ((key, bytes) in cacheStore.sizes { symbolForCacheKey(it) != null && (provider == null || candleCacheProviderForKey(it) == provider) }) {
                    val symbol = symbolForCacheKey(key) ?: continue
                    totals[symbol] = (totals[symbol] ?: 0L) + bytes
                }
                totals.toList().sortedBy { it.first }.toMap()
            }
            usage.value = result
            if (provider != null) usageFor(provider).value = result
            error.value = null
        }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error.value = "无法读取缓存列表，请重试。" }
    }

    /** Null removes all chart candles; a set removes the listed symbols for both sessions and all periods. */
    suspend fun clear(selection: Set<String>?, provider: CandleCacheProvider? = null): Boolean = try {
        cacheStore.deleteCharts(selection, provider)
        refresh(provider)
        true
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { error.value = "部分缓存无法删除，请重试。"; false }

    companion object {
        const val KEY = "candle-cache-settings-v1"
        private const val RITHMIC_KEY = "rithmic-candle-cache-settings-v1"
    }
}

/** CandleCache keys end in a UTF-8 symbol encoded as hex, followed by the timeframe id. */
internal fun symbolForCacheKey(key: String): String? {
    if (!key.startsWith("candles-v1-") && !key.startsWith("range-candles-v1-")) return null
    val pieces = key.split('-')
    if (pieces.size < 4) return null
    val hex = pieces[pieces.lastIndex - 1]
    if (hex.isEmpty() || hex.length % 2 != 0 || !hex.all { it in '0'..'9' || it in 'a'..'f' }) return null
    return try { ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }.decodeToString(throwOnInvalidSequence = true) }
    catch (_: Exception) { null }
}
