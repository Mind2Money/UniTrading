package com.unitrading.app

import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.pine.DEFAULT_PINE_SOURCE
import com.unitrading.chart.pine.MAX_PINE_SOURCE_LENGTH
import com.unitrading.chart.pine.MAX_LOCAL_LIBRARY_SOURCE
import com.unitrading.chart.pine.PineException
import com.unitrading.chart.pine.PineScript
import com.unitrading.chart.pine.pineBundledLibraries
import com.unitrading.chart.pine.pineCompileCache
import com.unitrading.chart.pine.pineInputError
import com.unitrading.chart.pine.pineLibraryPath
import com.unitrading.chart.pine.stagePineLibraries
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
    // Older shelves store native favorites alongside saved Pine sources and libraries.
    val favorites: Set<IndicatorKind> = emptySet(),
    val scripts: List<SavedPineIndicator> = emptyList(),
    val pineLibraries: Map<String, String> = emptyMap(),
    val bundledPineFavorites: Set<String> = emptySet(),
)

internal data class PineSourceFailure(val message: String, val retryable: Boolean = false)

internal fun newIndicatorId(): String = Random.nextLong().toULong().toString(16)

/** Saved scripts and favorites are shared by charts on this device. Instances and inputs belong to each chart. */
internal class IndicatorLibrary(
    private val store: SnapshotStore,
    private val packedSource: suspend (String) -> String? = PineLibraryPack()::source,
) {
    private val indicatorPack = PineIndicatorPack()
    val shelf = IndicatorShelf(store)
    private val mutex = Mutex()
    private val current = MutableStateFlow(try {
        store.read("indicator-library-v1")?.let { Json.decodeFromString<IndicatorLibrarySettings>(it) } ?: IndicatorLibrarySettings()
    } catch (_: Exception) {
        IndicatorLibrarySettings()
    })
    val settings = current.asStateFlow()

    suspend fun toggleVolumeFavorite(): Boolean = change {
        val kind = IndicatorKind.VOLUME
        it.copy(favorites = if (kind in it.favorites) it.favorites - kind else it.favorites + kind)
    }

    suspend fun toggleFavorite(scriptId: String): Boolean = change { settings ->
        settings.copy(scripts = settings.scripts.map { if (it.id == scriptId) it.copy(favorite = !it.favorite) else it })
    }

    suspend fun deleteSavedPine(scriptId: String): Boolean = change { settings ->
        settings.copy(scripts = settings.scripts.filterNot { it.id == scriptId })
    }

    /** Save an imported script without changing the active chart or bypassing dependency validation. */
    suspend fun savePine(source: String): String? = mutex.withLock {
        if (source.isBlank()) return@withLock "请输入 Pine 源码。"
        if (source.startsWith(com.unitrading.chart.pine.LICENSED_PINE)) return@withLock "授权指标只能从社区使用。"
        if (source.length > MAX_PINE_SOURCE_LENGTH) return@withLock "Pine 源码最多 $MAX_PINE_SOURCE_LENGTH 个字符。"
        val settings = current.value
        val (script, libraries) = try { prepare(source, settings.pineLibraries) }
            catch (error: PineException) { return@withLock error.message ?: "Pine 编译失败。" }
        val scripts = if (settings.scripts.any { it.source == source }) settings.scripts
            else listOf(SavedPineIndicator(newIndicatorId(), script.title, source)) + settings.scripts
        if (save(settings.copy(scripts = scripts, pineLibraries = libraries))) null else "Pine 源码保存失败，请重试。"
    }

    suspend fun describeScript(id: String, origin: String, title: String? = null): Boolean {
        val label = title?.trim()
        if (label != null && (label.length !in 1..192 || label.any { it.isISOControl() })) return false
        if (current.value.scripts.none { it.id == id }) return false
        if (label != null && !change { s ->
                s.copy(scripts = s.scripts.map { if (it.id == id) it.copy(title = label) else it })
            }) return false
        return shelf.rememberOrigin(id, origin)
    }

    suspend fun removePineLibrary(path: String, chart: List<IndicatorConfig>): String? = mutex.withLock {
        val settings = current.value
        if (path !in settings.pineLibraries) return@withLock "该依赖库已移除。"
        val sources = settings.scripts.map { it.source } + chart.mapNotNull { it.pineSource } +
            (settings.pineLibraries - path).values
        val pathPattern = path.split('/').joinToString("""\s*/\s*""") { Regex.escape(it) }
        val pattern = Regex("""(?m)^\s*import\s+$pathPattern(?:\s|$)""")
        if (withContext(Dispatchers.Default) { sources.any { pattern.containsMatchIn(it) } })
            return@withLock "仍有指标或依赖库引用 $path，无法移除。"
        if (save(settings.copy(pineLibraries = settings.pineLibraries - path))) null else "依赖库移除失败，请重试。"
    }

    suspend fun bundledPineIndicators(): List<PineIndicatorPack.Entry> = indicatorPack.entries()

    suspend fun toggleBundledPineFavorite(id: String): Boolean = change { settings ->
        val favorites = settings.bundledPineFavorites
        settings.copy(bundledPineFavorites = if (id in favorites) favorites - id else favorites + id)
    }

    suspend fun bundledPineSource(entry: PineIndicatorPack.Entry): String = indicatorPack.source(entry)

    suspend fun addBundledPine(chart: IndicatorController, entry: PineIndicatorPack.Entry,
        inputs: Map<String, String> = emptyMap()): String? {
        val source = try { bundledPineSource(entry) } catch (error: PineException) { return error.message }
        return addPine(chart, source, inputs, saveToLibrary = false)
    }

    suspend fun installPineLibrary(importPath: String, source: String): String? {
        val path = pineLibraryPath(importPath) ?: return "请输入作者/库名/版本，例如 MyName/Signals/1。"
        if (source.isBlank()) return "请输入 Pine 库源码。"
        if (source.length > MAX_PINE_SOURCE_LENGTH) return "Pine 源码最多 $MAX_PINE_SOURCE_LENGTH 个字符。"
        if (path in pineBundledLibraries) return "库 $path 已随应用提供。"
        return mutex.withLock {
            val settings = current.value
            val previous = settings.pineLibraries[path]
            if (previous == source) return@withLock null
            if (previous != null) return@withLock "库 $path 已保存。请为修改后的源码使用新的版本号。"
            val (_, libraries) = try {
                val probe = "//@version=6\nindicator(\"Pine library\")\nimport $path as localLibrary\n"
                prepare(probe, settings.pineLibraries + (path to source))
            } catch (error: PineException) {
                return@withLock error.message
            }
            if (save(settings.copy(pineLibraries = libraries))) null else "Pine 库保存失败，请重试。"
        }
    }

    suspend fun addPine(chart: IndicatorController, source: String, inputs: Map<String, String> = emptyMap()): String? =
        addPine(chart, source, inputs, saveToLibrary = !source.startsWith(com.unitrading.chart.pine.LICENSED_PINE))

    private suspend fun addPine(chart: IndicatorController, source: String, inputs: Map<String, String>, saveToLibrary: Boolean): String? {
        if (source.isBlank()) return "请输入 Pine 源码。"
        if (source.length > MAX_PINE_SOURCE_LENGTH) return "Pine 源码最多 $MAX_PINE_SOURCE_LENGTH 个字符。"
        return chart.addPine(source, inputs) {
            mutex.withLock {
                val settings = current.value
                val (script, libraries) = try {
                    prepare(source, settings.pineLibraries)
                } catch (error: PineException) {
                    return@withLock error.message ?: "Pine 编译失败。"
                }
                pineInputError(script, inputs)?.let { return@withLock it }
                val scripts = if (!saveToLibrary || settings.scripts.any { it.source == source }) settings.scripts
                    else listOf(SavedPineIndicator(newIndicatorId(), script.title, source)) + settings.scripts
                if (save(settings.copy(scripts = scripts, pineLibraries = libraries))) null
                    else "Pine 源码保存失败，请重试。"
            }
        }
    }

    /** Resolve drafts without publishing any registry changes while the user is typing. */
    suspend fun compileDraft(source: String, installed: Map<String, String>): PineScript =
        prepare(source, installed + current.value.pineLibraries).first

    /** Prepare the whole candidate stack before storing any newly resolved library versions. */
    suspend fun validatePine(scripts: List<IndicatorConfig>, installed: Map<String, String> = emptyMap()): PineSourceFailure? =
        mutex.withLock {
            val previous = current.value
            var libraries = installed + previous.pineLibraries
            try {
                for (config in scripts) {
                    val (script, resolved) = prepare(config.pineSource ?: DEFAULT_PINE_SOURCE, libraries)
                    pineInputError(script, config.pineInputs)?.let { return@withLock PineSourceFailure(it) }
                    libraries = resolved
                }
            } catch (error: PineException) {
                return@withLock PineSourceFailure(error.message ?: "Pine 编译失败。")
            }
            if (save(previous.copy(pineLibraries = libraries))) null
            else PineSourceFailure("Pine 库保存失败，请重试。", retryable = true)
        }

    private suspend fun prepare(source: String, installed: Map<String, String>): Pair<PineScript, Map<String, String>> =
        withContext(Dispatchers.Default) {
            val additions = stagePineLibraries(source, installed, packedSource)
            val libraries = if (additions.isEmpty()) installed else installed + additions
            if (libraries.values.sumOf { it.length } > MAX_LOCAL_LIBRARY_SOURCE)
                throw PineException("本地 Pine 库源码总量超过限制", 1)
            pineCompileCache.compile(source, libraries) to libraries
        }

    private suspend fun change(edit: (IndicatorLibrarySettings) -> IndicatorLibrarySettings): Boolean =
        mutex.withLock { save(edit(current.value)) }

    private suspend fun save(next: IndicatorLibrarySettings): Boolean {
        if (next == current.value) return true
        return withContext(NonCancellable) {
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
