package com.unitrading.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import com.unitrading.tradovate.NATIVE_CONTINUOUS_CACHE_PREFIX
import com.unitrading.tradovate.OFFICIAL_INDEX_CACHE_PREFIX
import com.unitrading.tradovate.OFFICIAL_RAW_CACHE_PREFIX

enum class CandleCacheProvider { TRADOVATE, RITHMIC }

internal fun candleCacheProviderForBroker(id: String): CandleCacheProvider? = when {
    id.startsWith("tradovate-") -> CandleCacheProvider.TRADOVATE
    id.startsWith("rithmic-") -> CandleCacheProvider.RITHMIC
    else -> null
}

internal fun isNativeContinuousCacheKey(key: String) = key.startsWith(NATIVE_CONTINUOUS_CACHE_PREFIX)

internal fun candleCacheProviderForKey(key: String): CandleCacheProvider? = when {
    key.startsWith("candles-v1-rithmic-") || key.startsWith("candles-v1-rth-chi0830-1515-v1-rithmic-") ||
        key.startsWith("range-candles-v1-rithmic-") -> CandleCacheProvider.RITHMIC
    isNativeContinuousCacheKey(key) || key.startsWith(OFFICIAL_RAW_CACHE_PREFIX) || key.startsWith(OFFICIAL_INDEX_CACHE_PREFIX) || key.startsWith("candles-v1-v2-") || key.startsWith("candles-v1-rth-chi0830-1515-v1-") ||
        key.startsWith("candles-v1-native-dated-v1-tradovate-") || key.startsWith("candles-v1-native-dated-v2-tradovate-") ||
        key.startsWith("candles-v1-tradovate-") || key.startsWith("range-candles-v1-tradovate-") -> CandleCacheProvider.TRADOVATE
    else -> null
}

/** Device-wide cache limit and controls for persisted chart data, never account credentials. */
class CandleCacheSettings(private val store: SnapshotStore, val minimum: Int, val maximum: Int = if (minimum >= 50_000) 100_000 else 50_000) {
    internal val cacheStore = SnapshotCandleCacheStore(store)
    val size = MutableStateFlow(try { store.read(KEY)?.toIntOrNull()?.coerceIn(minimum, maximum) ?: minimum } catch (_: Exception) { minimum })
    val error = MutableStateFlow<String?>(null)
    val usage = MutableStateFlow<Map<String, Long>>(emptyMap())

    suspend fun setSize(value: Int): Boolean {
        if (value !in minimum..maximum) { error.value = "请输入 $minimum 至 $maximum 之间的数量。"; return false }
        return try {
            withContext(Dispatchers.Default) { store.write(KEY, value.toString()) }
            size.value = value
            error.value = null
            true
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error.value = "缓存设置保存失败，请重试。"; false }
    }

    suspend fun refresh(provider: CandleCacheProvider? = null) {
        try {
            usage.value = withContext(Dispatchers.Default) {
                val totals = mutableMapOf<String, Long>()
                for ((key, bytes) in cacheStore.sizes { symbolForCacheKey(it) != null && (provider == null || candleCacheProviderForKey(it) == provider) }) {
                    val symbol = symbolForCacheKey(key) ?: continue
                    totals[symbol] = (totals[symbol] ?: 0L) + bytes
                }
                totals.toList().sortedBy { it.first }.toMap()
            }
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

    suspend fun clearContinuous(selection: Set<String>?): Boolean = try {
        cacheStore.deleteContinuous(selection)
        refresh(CandleCacheProvider.TRADOVATE)
        true
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { error.value = "连续合约缓存清理失败，请重试。"; false }

    companion object {
        const val KEY = "candle-cache-settings-v1"
    }
}

/** CandleCache keys end in a UTF-8 symbol encoded as hex, followed by the timeframe id. */
internal fun symbolForCacheKey(key: String): String? {
    if (!key.startsWith("candles-v1-") && !key.startsWith("range-candles-v1-") && !isNativeContinuousCacheKey(key)) return null
    val pieces = key.split('-')
    if (pieces.size < 4) return null
    val hex = pieces[pieces.lastIndex - 1]
    if (hex.isEmpty() || hex.length % 2 != 0 || !hex.all { it in '0'..'9' || it in 'a'..'f' }) return null
    return try {
        val symbol = ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            .decodeToString(throwOnInvalidSequence = true)
        if (key.startsWith("candles-v1-native-dated-v1-")) symbol.substringBefore('#') else symbol
    }
    catch (_: Exception) { null }
}
