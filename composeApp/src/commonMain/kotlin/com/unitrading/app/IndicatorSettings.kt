package com.unitrading.app

import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The chart's indicator stack, applied to every instrument and timeframe; saved under `indicators-v1`. */
@Serializable
data class IndicatorSettings(val indicators: List<IndicatorConfig> = emptyList()) {
    fun validate() {
        require(indicators.size <= MAX_INDICATORS) { "最多 $MAX_INDICATORS 个指标" }
        require(indicators.map { it.id }.distinct().size == indicators.size) { "指标 ID 重复" }
        indicators.forEach(IndicatorConfig::validate)
    }
    companion object { const val MAX_INDICATORS = 25 }
}

class IndicatorController internal constructor(private val store: SnapshotStore, internal val pineLibrary: IndicatorLibrary) {
    constructor(store: SnapshotStore) : this(store, IndicatorLibrary(store))

    private val mutex = Mutex()
    private val history = ArrayDeque<IndicatorSettings>()
    private val redoHistory = ArrayDeque<IndicatorSettings>()
    internal var onRecorded: (() -> Unit)? = null
    val canUndo = MutableStateFlow(false)
    val canRedo = MutableStateFlow(false)
    val error = MutableStateFlow<String?>(null)
    val settings = MutableStateFlow(try {
        store.read("indicators-v1")?.let { Json.decodeFromString<IndicatorSettings>(it).also(IndicatorSettings::validate) } ?: IndicatorSettings()
    } catch (_: Exception) {
        error.value = "指标设置无法读取，已清空图表指标。"
        IndicatorSettings()
    })

    // Local presentation preferences stay outside the trading layout, templates and undo history.
    private val pineFolds by lazy {
        runCatching {
            store.read("pine-group-folds-v1")?.let { Json.decodeFromString<Map<String, Set<String>>>(it) }
        }.getOrNull().orEmpty().toMutableMap()
    }

    internal fun pineCollapsedGroups(id: String) = pineFolds[id].orEmpty()

    internal fun savePineGroups(id: String, groups: Set<String>) {
        pineFolds.remove(id)
        if (groups.isNotEmpty()) pineFolds[id] = groups.toList().takeLast(384).toSet()
        while (pineFolds.size > 100) pineFolds.remove(pineFolds.keys.first())
        // A temporary preferences-store failure must not invalidate an indicator draft.
        runCatching { store.write("pine-group-folds-v1", Json.encodeToString(pineFolds)) }
    }

    private var checkedRestore = false

    /** Revalidate saved sources with the registry available, leaving old data editable if it needs a library. */
    internal suspend fun restorePine() = mutex.withLock {
        if (!checkedRestore) {
            val failure = validateSources(settings.value)
            if (failure != null) error.value = failure.message
            checkedRestore = failure == null
        }
    }

    suspend fun apply(value: IndicatorSettings): Boolean = mutex.withLock { save(value) }

    /** A new split starts with its own persisted baseline, never the prior occupant's undo stack.
     * The source has already been validated. Round-trip its snapshot to detach nested Pine inputs. */
    internal suspend fun initializeSplit(source: IndicatorSettings): Boolean = mutex.withLock {
        val copy = withContext(Dispatchers.Default) {
            Json.decodeFromString<IndicatorSettings>(Json.encodeToString(source)).also { it.validate() }
        }
        persist(copy, "分屏指标无法保存，请检查存储后重试。") {
            history.clear()
            redoHistory.clear()
            checkedRestore = false
        }
    }

    /** Change the latest stack so actions from different chart surfaces cannot overwrite each other. */
    internal suspend fun update(installed: Map<String, String> = emptyMap(), onRejectedSource: ((String) -> Unit)? = null,
        edit: (List<IndicatorConfig>) -> List<IndicatorConfig>): Boolean = mutex.withLock {
        val indicators = edit(settings.value.indicators)
        if (!hasSpace(indicators.size)) return@withLock false
        save(IndicatorSettings(indicators), installed, onRejectedSource = onRejectedSource)
    }

    /** Hold the chart slot while the catalogue compiles and commits the source and its exact dependencies. */
    internal suspend fun addPine(source: String, pineInputs: Map<String, String> = emptyMap(), saveSource: suspend () -> String?): String? = mutex.withLock {
        if (!hasSpace(settings.value.indicators.size + 1)) return@withLock error.value
        saveSource()?.let { return@withLock it }
        val config = IndicatorConfig(newIndicatorId(), IndicatorKind.PINE, pineSource = source, pineInputs = pineInputs)
        if (save(IndicatorSettings(settings.value.indicators + config), compiledId = config.id)) null
        else error.value ?: "添加指标失败。"
    }

    private fun hasSpace(size: Int): Boolean {
        if (size <= IndicatorSettings.MAX_INDICATORS) return true
        error.value = "当前图表最多可添加 ${IndicatorSettings.MAX_INDICATORS} 个指标。"
        return false
    }

    private suspend fun validateSources(
        value: IndicatorSettings, before: IndicatorSettings? = null, installed: Map<String, String> = emptyMap(),
        compiledId: String? = null,
    ): PineSourceFailure? {
        val previous = before?.indicators?.associateBy { it.id }.orEmpty()
        val changed = value.indicators.filter {
            if (it.kind != IndicatorKind.PINE || it.id == compiledId) return@filter false
            val existing = previous[it.id]
            existing == null || existing.kind != it.kind ||
                existing.pineSource != it.pineSource || existing.pineInputs != it.pineInputs
        }.distinctBy { it.pineSource to it.pineInputs }
        return if (changed.isEmpty()) null else pineLibrary.validatePine(changed, installed)
    }

    private suspend fun save(
        value: IndicatorSettings, installed: Map<String, String> = emptyMap(), compiledId: String? = null,
        onRejectedSource: ((String) -> Unit)? = null,
    ): Boolean {
        value.validate()
        val before = settings.value
        if (value == before) return true
        val failure = validateSources(value, before, installed, compiledId)
        if (failure != null) {
            error.value = failure.message
            if (!failure.retryable) onRejectedSource?.invoke(failure.message)
            return false
        }
        return persist(value, "指标保存失败，请检查存储后重试。", recorded = true) {
            history.addLast(before)
            if (history.size > 100) history.removeFirst()
            redoHistory.clear()
        }
    }

    suspend fun undo(): Boolean = mutex.withLock {
        val previous = history.lastOrNull() ?: return@withLock false
        restore(previous) {
            redoHistory.addLast(settings.value)
            history.removeLast()
        }
    }

    suspend fun redo(): Boolean = mutex.withLock {
        val next = redoHistory.lastOrNull() ?: return@withLock false
        restore(next) {
            history.addLast(settings.value)
            redoHistory.removeLast()
        }
    }

    private suspend fun restore(value: IndicatorSettings, commit: () -> Unit): Boolean {
        val failure = validateSources(value, settings.value)
        if (failure != null) {
            error.value = failure.message
            return false
        }
        return persist(value, "指标恢复失败，请检查存储后重试。", commit = commit)
    }

    private suspend fun persist(value: IndicatorSettings, failure: String,
        recorded: Boolean = false, commit: () -> Unit): Boolean =
        withContext(NonCancellable) {
            try {
                withContext(Dispatchers.Default) { store.write("indicators-v1", Json.encodeToString(value)) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                error.value = failure
                return@withContext false
            }
            commit()
            settings.value = value
            canUndo.value = history.isNotEmpty()
            canRedo.value = redoHistory.isNotEmpty()
            error.value = null
            if (recorded) onRecorded?.invoke()
            true
        }
}
