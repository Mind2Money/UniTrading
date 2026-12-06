package com.unitrading.app

import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.pine.MAX_PINE_SOURCE_LENGTH
import com.unitrading.chart.pine.PineException
import com.unitrading.chart.pine.pineCompileCache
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
import kotlin.random.Random

@Serializable
internal data class SavedPineIndicator(val id: String, val title: String, val source: String, val favorite: Boolean = false)

@Serializable
internal data class IndicatorLibrarySettings(
    val favorites: Set<IndicatorKind> = setOf(IndicatorKind.MA, IndicatorKind.EXPMA, IndicatorKind.BOLL,
        IndicatorKind.RSI, IndicatorKind.VOLUME, IndicatorKind.VWAP),
    val scripts: List<SavedPineIndicator> = emptyList(),
)

internal fun newIndicatorId(): String = Random.nextLong().toULong().toString(16)

/** Saved scripts and favorites are shared by charts on this device. Instances and inputs belong to each chart. */
internal class IndicatorLibrary(private val store: SnapshotStore) {
    private val mutex = Mutex()
    private val current = MutableStateFlow(try {
        store.read("indicator-library-v1")?.let { Json.decodeFromString<IndicatorLibrarySettings>(it) } ?: IndicatorLibrarySettings()
    } catch (_: Exception) {
        IndicatorLibrarySettings()
    })
    val settings = current.asStateFlow()

    suspend fun toggleFavorite(kind: IndicatorKind): Boolean = change { settings ->
        settings.copy(favorites = if (kind in settings.favorites) settings.favorites - kind else settings.favorites + kind)
    }

    suspend fun toggleFavorite(scriptId: String): Boolean = change { settings ->
        settings.copy(scripts = settings.scripts.map { if (it.id == scriptId) it.copy(favorite = !it.favorite) else it })
    }

    suspend fun addPine(chart: IndicatorController, source: String): String? {
        if (source.isBlank()) return "请输入 Pine 源码。"
        if (source.length > MAX_PINE_SOURCE_LENGTH) return "Pine 源码最多 $MAX_PINE_SOURCE_LENGTH 个字符。"
        val script = try {
            withContext(Dispatchers.Default) { pineCompileCache.compile(source) }
        } catch (error: PineException) {
            return error.message ?: "Pine 编译失败。"
        }
        // Persist a valid script before adding its chart instance. If the chart fills up in the meantime,
        // the source is still available under saved Pine indicators.
        if (!change { settings ->
            if (settings.scripts.any { it.source == source }) settings
            else settings.copy(scripts = listOf(SavedPineIndicator(newIndicatorId(), script.title, source)) + settings.scripts)
        }) return "Pine 源码保存失败，请重试。"
        return if (chart.update { it + IndicatorConfig(newIndicatorId(), IndicatorKind.PINE, pineSource = source) }) null
            else chart.error.value ?: "添加指标失败。"
    }

    private suspend fun change(edit: (IndicatorLibrarySettings) -> IndicatorLibrarySettings): Boolean = mutex.withLock {
        val next = edit(current.value)
        if (next == current.value) return@withLock true
        withContext(NonCancellable) {
            try {
                withContext(Dispatchers.Default) { store.write("indicator-library-v1", Json.encodeToString(next)) }
                current.value = next
                true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                false
            }
        }
    }
}
