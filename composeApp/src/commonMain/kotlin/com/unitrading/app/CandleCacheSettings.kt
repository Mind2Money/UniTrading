package com.unitrading.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

/** Device-wide cache limit and controls for persisted chart data, never account credentials. */
class CandleCacheSettings(private val store: SnapshotStore, val minimum: Int) {
    internal val cacheStore = SnapshotCandleCacheStore(store)
    val size = MutableStateFlow(try { store.read(KEY)?.toIntOrNull()?.coerceIn(minimum, MAXIMUM) ?: minimum } catch (_: Exception) { minimum })
    val error = MutableStateFlow<String?>(null)
    val symbols = MutableStateFlow<List<String>>(emptyList())

    suspend fun setSize(value: Int): Boolean {
        if (value !in minimum..MAXIMUM) { error.value = "请输入 $minimum 至 $MAXIMUM 之间的数量。"; return false }
        return try {
            withContext(Dispatchers.Default) { store.write(KEY, value.toString()) }
            size.value = value
            error.value = null
            true
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error.value = "缓存设置保存失败，请重试。"; false }
    }

    suspend fun refresh() {
        try { symbols.value = cacheStore.keys().mapNotNull(::symbolForCacheKey).distinct().sorted(); error.value = null }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error.value = "无法读取缓存列表，请重试。" }
    }

    /** Null removes all chart candles; a set removes the listed symbols for both sessions and all periods. */
    suspend fun clear(selection: Set<String>?): Boolean = try {
        cacheStore.deleteWhere { key -> symbolForCacheKey(key)?.let { selection == null || it in selection } == true }
        refresh()
        true
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { error.value = "部分缓存无法删除，请重试。"; false }

    companion object {
        const val KEY = "candle-cache-settings-v1"
        const val MAXIMUM = 500_000
    }
}

/** CandleCache keys end in a UTF-8 symbol encoded as hex, followed by the timeframe id. */
internal fun symbolForCacheKey(key: String): String? {
    if (!key.startsWith("candles-v1-")) return null
    val pieces = key.split('-')
    if (pieces.size < 4) return null
    val hex = pieces[pieces.lastIndex - 1]
    if (hex.isEmpty() || hex.length % 2 != 0 || !hex.all { it in '0'..'9' || it in 'a'..'f' }) return null
    return try { ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }.decodeToString(throwOnInvalidSequence = true) }
    catch (_: Exception) { null }
}
