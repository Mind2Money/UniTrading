package com.unitrading.chart.drawing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.app.SnapshotStore
import com.unitrading.chart.parseHexColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal enum class CaptionMode { CONTENT, FORMATTED, FULL }

@Serializable
internal data class CaptionTemplate(
    val name: String,
    val text: String,
    val color: String,
    val slot: Int?,
    val gap: Int? = null,
    val size: Int = 14,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val lineColor: String = color,
    val width: Float = 2f,
    val dash: DrawingDash = DrawingDash.SOLID,
    val favorite: Boolean = false,
    val paragraph: DrawingParagraph = DrawingParagraph(),
) {
    fun valid() = name.isNotBlank() && name == name.trim() && name.length <= 48 && name.none { it.isISOControl() } &&
        text.isNotBlank() && text.length <= 1024 && size in 8..72 && width in 1f..8f &&
        (slot == null || slot in 0..8) && (gap == null || gap in 0..36) &&
        parseHexColor(color) != null && parseHexColor(lineColor) != null

    /** Never transfer geometry, links, fill, extensions, trade parameters or account information. */
    fun applyTo(d: Drawing, mode: CaptionMode): Drawing {
        if (!d.tool.hasText || d.locked) return d
        if (mode == CaptionMode.CONTENT) return d.copy(text = text)
        val rectangle = d.tool == DrawingTool.RECTANGLE
        val format = d.style.copy(
            textColor = color, fontSize = size, bold = bold, italic = italic, paragraph = paragraph,
            rayCaptionSlot = if (d.tool.lineCaption) slot else d.style.rayCaptionSlot,
            captionSlot = if (rectangle) slot ?: 4 else d.style.captionSlot,
            captionInset = if (rectangle) gap ?: d.style.captionInset else d.style.captionInset,
        )
        val stroke = mode == CaptionMode.FULL
        val style = if (stroke) format.copy(color = lineColor, width = width, dash = dash) else format
        // Parallel channels draw the two boundaries from their level colours.
        val levels = if (stroke && d.tool == DrawingTool.PARALLEL_CHANNEL) d.levels.map {
            if (it.value == 0.0 || it.value == 1.0) it.copy(color = lineColor) else it
        } else d.levels
        val params = when {
            !d.tool.lineCaption -> d.params
            gap == null -> d.params - CAPTION_GAP
            else -> d.params + (CAPTION_GAP to gap.toDouble())
        }
        return d.copy(text = text, style = style, params = params, levels = levels)
    }

    companion object {
        fun from(d: Drawing): CaptionTemplate {
            val s = d.style
            val rectangle = d.tool == DrawingTool.RECTANGLE
            return CaptionTemplate(d.text.lineSequence().first().trim().take(48), d.text, s.textColor ?: s.color,
                if (rectangle) s.captionSlot else s.rayCaptionSlot,
                if (rectangle) s.captionInset else if (CAPTION_GAP in d.params) d.captionGap else null,
                s.fontSize, s.bold, s.italic, s.color, s.width, s.dash, paragraph = s.paragraph)
        }
    }
}

private val builtInCaptions = listOf(
    CaptionTemplate("PDH", "PDH", "#E44856", 2, favorite = true),
    CaptionTemplate("PDL", "PDL", "#089981", 8, favorite = true),
    CaptionTemplate("EQH", "EQH", "#F18428", 2),
    CaptionTemplate("EQL", "EQL", "#F18428", 8),
    CaptionTemplate("BOS", "BOS", "#2962FF", 1, favorite = true),
    CaptionTemplate("CHoCH", "CHoCH", "#9151D2", 1, favorite = true),
    CaptionTemplate("支撑位", "支撑位", "#089981", 8),
    CaptionTemplate("压力位", "压力位", "#E44856", 2),
)

@Serializable
internal data class CaptionBook(val items: List<CaptionTemplate>) {
    init {
        require(items.size <= 100 && items.all { it.valid() })
        require(items.map { it.name.lowercase() }.distinct().size == items.size)
    }

    fun put(index: Int?, value: CaptionTemplate): CaptionBook =
        CaptionBook(if (index == null) items + value else items.toMutableList().apply { set(index, value) })

    fun move(index: Int, to: Int) = CaptionBook(items.toMutableList().apply { add(to, removeAt(index)) })
    fun remove(index: Int) = CaptionBook(items.toMutableList().apply { removeAt(index) })
}

@Serializable
internal data class LocalCaptions(
    val book: CaptionBook = CaptionBook(builtInCaptions),
    val mode: CaptionMode = CaptionMode.FULL,
)

internal data class AccountCaptions(val epoch: Long, val revision: String, val book: CaptionBook)

/**
 * The private drawing-template endpoint versions a settings record atomically. A dedicated tool
 * namespace keeps the ordered cross-tool list separate from legacy per-tool style presets.
 * Only the caption book occupies the style slot. The other protocol fields must be empty.
 */
private const val CAPTION_TOOL = "TEXT_PRESETS_V1"
private const val CAPTION_LIST = "captions"
private const val LOCAL_KEY = "drawing-text-presets-v1"
private val wire = Json { encodeDefaults = true }

@Serializable
private data class CaptionSettings(
    val style: CaptionBook,
    val levels: List<Double> = emptyList(), val levels2: List<Double> = emptyList(),
    val levels3: List<Double> = emptyList(), val params: Map<String, Double> = emptyMap(),
    val hiddenIntervals: List<String> = emptyList(), val visibility: Map<String, Boolean> = emptyMap(),
    val position: Map<String, Double> = emptyMap(),
)

@Serializable
private data class CaptionRequest(
    val op: String, val name: String, val revision: String, val settings: CaptionSettings?,
    val tool: String = CAPTION_TOOL,
)
@Serializable
private data class CaptionEntry(val name: String, val revision: String, val settings: CaptionSettings)
@Serializable
private data class CaptionPage(val tool: String, val entries: List<CaptionEntry>)

internal class CaptionLibrary(private val store: SnapshotStore) {
    private val lock = Mutex()
    private val accountLock = Mutex()
    var local by mutableStateOf<LocalCaptions?>(null)
        private set
    private var account by mutableStateOf<Pair<AccountDrawingTemplates, AccountCaptions>?>(null)
    private var lastAttempt: Pair<AccountDrawingTemplates, Long>? = null

    fun cloud(api: AccountDrawingTemplates?, epoch: Long?): AccountCaptions? {
        val (owner, saved) = account ?: return null
        return saved.takeIf { owner === api && it.epoch == epoch && owner.session() == epoch }
    }

    /** Restore pinned captions once per sign-in. Reopening drawings must not poll the community. */
    suspend fun restorePins(api: AccountDrawingTemplates, epoch: Long) {
        if (lastAttempt == (api to epoch) || cloud(api, epoch) != null) return
        lastAttempt = api to epoch
        try {
            sync(api, epoch)
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (lastAttempt == (api to epoch)) lastAttempt = null
            throw e
        } catch (_: Exception) {
            // Local controls remain usable offline. The Account tab explicitly refreshes and reports errors.
        }
    }

    private fun read() = store.read(LOCAL_KEY)?.let { wire.decodeFromString<LocalCaptions>(it) } ?: LocalCaptions()

    suspend fun load() = lock.withLock {
        local = withContext(Dispatchers.Default) { read() }
    }

    suspend fun save(expected: LocalCaptions, next: LocalCaptions) = lock.withLock {
        withContext(Dispatchers.Default) {
            if (read() != expected) throw TemplateFailure(409)
            val data = wire.encodeToString(next)
            store.write(LOCAL_KEY, data)
            check(store.read(LOCAL_KEY) == data)
        }
        local = next
    }

    /** A null replacement reads the account. A write requires the revision the editor actually saw. */
    suspend fun sync(api: AccountDrawingTemplates, epoch: Long, expected: AccountCaptions? = null,
                     replacement: CaptionBook? = null) = accountLock.withLock {
        val snapshot = withContext(Dispatchers.Default) {
            val request = if (replacement == null) CaptionRequest("list", "", "", null) else {
                require(expected != null && expected.epoch == epoch)
                val settings = CaptionSettings(replacement)
                if (wire.encodeToString(settings).encodeToByteArray().size > 65536) throw TemplateFailure(413)
                CaptionRequest("save", CAPTION_LIST, expected.revision, settings)
            }
            val bytes = api.exchange(epoch, wire.encodeToString(request).encodeToByteArray())
            val page = wire.decodeFromString<CaptionPage>(bytes.decodeToString(throwOnInvalidSequence = true))
            require(page.tool == CAPTION_TOOL && page.entries.size <= 1)
            val entry = page.entries.singleOrNull()
            if (entry != null) {
                require(entry.name == CAPTION_LIST && entry.revision.matches(Regex("[a-f0-9]{24}")))
                require(entry.settings == CaptionSettings(entry.settings.style))
            }
            if (replacement != null)
                require(entry?.settings?.style == replacement && entry.revision != expected?.revision)
            AccountCaptions(epoch, entry?.revision.orEmpty(), entry?.settings?.style ?: CaptionBook(emptyList()))
        }
        if (api.session() != epoch) throw TemplateFailure(401)
        account = api to snapshot
    }
}
