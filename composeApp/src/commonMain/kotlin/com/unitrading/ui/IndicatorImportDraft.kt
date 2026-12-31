package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import com.unitrading.app.*
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.pine.*
import kotlinx.coroutines.*

internal data class ImportSource(
    val text: String = "", val file: String? = null, val failure: String? = null,
    val original: String? = null, val conversion: String? = null,
)

internal data class ImportCheck(
    val title: String = "", val version: Int = 6, val overlay: Boolean = false,
    val inputs: List<PineInputSpec> = emptyList(), val error: String? = null,
    val missing: String? = null, val wrongType: Boolean = false, val duplicateTitle: Boolean = false,
)

private val missingPath = Regex("""[A-Za-z0-9_\-]+/[A-Za-z_][A-Za-z0-9_]*/[0-9]+""")

/** Validation uses the same compiler and dependency resolver as Add, without publishing a draft. */
internal suspend fun inspectImport(source: ImportSource, library: IndicatorLibrary, dependency: Boolean,
                                   entered: String, language: UiLanguage): ImportCheck = withContext(Dispatchers.Default) {
    source.failure?.let { return@withContext ImportCheck(error = it) }
    val text = source.text
    if (text.isBlank()) return@withContext ImportCheck(error = language.render("请输入 Pine 源码。"))
    if (text.length > MAX_PINE_SOURCE_LENGTH) return@withContext ImportCheck(
        error = language.render("Pine 源码最多 $MAX_PINE_SOURCE_LENGTH 个字符。"))
    val installed = library.settings.value.pineLibraries
    try {
        if (text.startsWith(LICENSED_PINE)) {
            return@withContext ImportCheck(error = if (language == UiLanguage.ENGLISH)
                "Open licensed indicators in Community." else "请在社区指标中验证授权并添加。")
        }
        val lexer = PineLexer(text, importingV5 = true)
        val tokens = lexer.lex()
        val type = tokens.indices.firstOrNull { i ->
            tokens[i].kind == Kind.WORD && (tokens[i].text == "indicator" || tokens[i].text == "library" || tokens[i].text == "strategy") &&
                tokens.getOrNull(i + 1)?.isSyntax("(") == true
        }?.let { tokens[it].text }
        if (type == "strategy") return@withContext ImportCheck(error = if (language == UiLanguage.ENGLISH)
            "Choose an indicator instead of a strategy." else "这是策略脚本，请选择指标脚本。")
        if (type != null && dependency != (type == "library")) return@withContext ImportCheck(
            wrongType = true, error = when {
                language == UiLanguage.ENGLISH -> if (dependency) "This is an indicator." else "This is a Pine library."
                dependency -> "这是指标，请切换到「导入指标」。"
                else -> "这是依赖库，请从「Pine 依赖库」导入。"
            })
        if (dependency) {
            val path = pineLibraryPath(entered)
                ?: return@withContext ImportCheck(error = language.render("请输入作者/库名/版本，例如 MyName/Signals/1。"))
            if (path in pineBundledLibraries) return@withContext ImportCheck(error = language.render("库 $path 已随应用提供。"))
            if (path in installed && installed[path] != text) return@withContext ImportCheck(
                error = language.render("库 $path 已保存。请为修改后的源码使用新的版本号。"))
            library.compileDraft("//@version=6\nindicator(\"Pine library\")\nimport $path as localLibrary\n",
                installed + (path to text))
            ImportCheck(path, lexer.version ?: 6)
        } else {
            val ready = if (offersPineV5Import(text)) preparePineV5Import(text).source else text
            val script = library.compileDraft(ready, installed)
            ImportCheck(script.title, lexer.version ?: script.program.version, script.overlay, script.inputs)
        }
    } catch (e: PineException) {
        // Preserve the complete diagnostic. For transitive imports, offer the missing leaf.
        val missing = if (!e.detail.startsWith("未找到 Pine 库 ")) null else
            missingPath.findAll(e.detail.substringBefore('（')).lastOrNull()?.value?.let(::pineLibraryPath)
        ImportCheck(error = language.render(e.message ?: e.detail), missing = missing)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        ImportCheck(error = language.render("Pine 编译失败。"))
    }
}

internal class ImportPrompt(val title: String, val fields: List<PineInputSpec>) {
    val answer = CompletableDeferred<Map<String, String>?>()
}

internal class ImportDraft(val dependency: Boolean, initialPath: String = "", pasteFirst: Boolean = false) {
    var paste by mutableStateOf(pasteFirst)
    var path by mutableStateOf(initialPath)
    val code = TextFieldState()
    private var restored by mutableStateOf(ImportSource())
    var editor: ImportSource
        get() {
            val source = code.text.toString().removePrefix("\uFEFF")
            return if (restored.text == source) restored else ImportSource(source)
        }
        set(value) {
            restored = value
            code.setTextAndPlaceCursorAtEnd(value.text)
        }
    var files by mutableStateOf(emptyList<ImportSource>())
    var apply by mutableStateOf(true)
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var prompt by mutableStateOf<ImportPrompt?>(null)
    val sources get() = if (paste) listOf(editor) else files

    fun receive(items: List<PineImportFile>) {
        if (busy || items.isEmpty()) return
        paste = false
        val rows = items.map { ImportSource(it.text, it.name, it.error) }
        files = if (dependency) rows.take(1) else files + rows
        error = null
    }

    fun edit(text: String) {
        if (busy) return
        if (text.length > MAX_PINE_SOURCE_LENGTH) {
            error = "Pine 源码最多 $MAX_PINE_SOURCE_LENGTH 个字符。"
            return
        }
        editor = ImportSource(text.removePrefix("\uFEFF"))
        error = null
    }

    fun change(index: Int, row: ImportSource) {
        if (paste) editor = row else files = files.toMutableList().also { it[index] = row }
        error = null
    }

    suspend fun convert(index: Int, library: IndicatorLibrary, language: UiLanguage) {
        val row = sources[index]
        val converted = withContext(Dispatchers.Default) { preparePineV5Import(row.text) }
        library.compileDraft(converted.source, library.settings.value.pineLibraries)
        val message = if (converted.nativeV6) language.render("已转换为 Pine v6 并通过编译。请检查后添加到图表。")
            else language.render("已按 Pine v5 兼容模式编译。请复核以下差异后添加到图表。\n" + converted.notes.joinToString("\n"))
        change(index, row.copy(text = converted.source, original = row.text, conversion = message))
    }

    /** Ask about all confirm=true inputs before the first save. A chart anchor can only
     * be bound to one instance at a time, and its picker takes ownership of the chart. */
    suspend fun submit(controller: IndicatorController, library: IndicatorLibrary, language: UiLanguage,
                       onConfirmPine: ((IndicatorConfig, List<PineInputAnchor>) -> Unit)?, saved: (String?) -> Unit) {
        val rows = sources
        if (rows.isEmpty()) return
        if (!dependency && rows.any { offersPineV5Import(it.text) }) {
            error = if (language == UiLanguage.ENGLISH) "Review the v5 conversion first." else "请先检查并转换 v5。"
            return
        }
        val checked = rows.map { inspectImport(it, library, dependency, path, language) }
        checked.firstNotNullOfOrNull { it.error }?.let { error = it; return }
        if (dependency) {
            val destination = checked.single().title
            error = library.installPineLibrary(destination, rows.single().text)
            if (error == null) saved(destination)
            return
        }
        if (apply && rows.size + controller.settings.value.indicators.size > IndicatorSettings.MAX_INDICATORS) {
            val limit = IndicatorSettings.MAX_INDICATORS
            error = if (language == UiLanguage.ENGLISH) "Chart limit: $limit. Uncheck Add to chart to save only."
                else "图表最多可添加 $limit 个指标，请取消勾选后仅导入。"
            return
        }
        val values = mutableMapOf<Int, Map<String, String>>()
        val anchors = mutableMapOf<Int, List<PineInputAnchor>>()
        if (apply) for ((index, script) in checked.withIndex()) {
            val fields = script.inputs.filter { it.confirm && it.kind != PineInputKind.TIME && it.kind != PineInputKind.PRICE }
            if (fields.any { it.enabled(emptyMap()) }) {
                val request = ImportPrompt(script.title, fields)
                prompt = request
                values[index] = try { request.answer.await() ?: return } finally { prompt = null }
            }
            val selected = pineInputAnchors(script.inputs).filter { it.confirm && it.enabled(values[index].orEmpty()) }
            if (selected.isNotEmpty() && onConfirmPine != null) anchors[index] = selected
        }
        if (anchors.size > 1) {
            error = if (language == UiLanguage.ENGLISH) "Save first, then add each indicator that needs a chart point."
                else "多个指标需要在图表上选点。请取消勾选后先导入，再逐个添加。"
            return
        }
        var first: String? = null
        var anchor: IndicatorConfig? = null
        val done = mutableSetOf<Int>()
        // Process a script needing chart interaction last. On a later write failure only
        // the remaining files stay in the queue, so retrying cannot add a chart entry twice.
        for (index in rows.indices.sortedBy { it in anchors }) {
            val source = rows[index].text
            val previous = library.settings.value.scripts
            val before = controller.settings.value.indicators.mapTo(mutableSetOf()) { it.id }
            val failure = if (apply) library.addPine(controller, source, values[index].orEmpty()) else library.savePine(source)
            if (failure != null) {
                error = failure
                return
            }
            done += index
            if (!paste) files = rows.filterIndexed { i, _ -> i !in done }
            val item = library.settings.value.scripts.firstOrNull { it.source == source }
            if (item != null && previous.none { it.id == item.id }) {
                val names = previous.mapTo(mutableSetOf()) { it.title.trim().lowercase() }
                var title = item.title
                var n = 2
                while (title.trim().lowercase() in names) title = "${item.title} (${n++})"
                library.describeScript(item.id, if (paste) "paste" else "file", title.takeIf { it != item.title })
            }
            if (apply && item != null) library.shelf.used("mine-${item.id}")
            if (first == null) first = item?.id
            if (index in anchors) anchor = controller.settings.value.indicators.firstOrNull {
                it.id !in before && it.pineSource == source
            }
        }
        saved(first)
        anchor?.let { onConfirmPine?.invoke(it, anchors.values.single()) }
    }
}
