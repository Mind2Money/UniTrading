package com.unitrading.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import unitrading.composeapp.generated.resources.Res

/** Only the last stable chapter/step reference is saved. No search queries or account details. */
internal class HelpProgress(private val store: SnapshotStore) {
    private val lock = Mutex()
    private val key = "help-reading-v1"
    suspend fun read(): String? = access { store.read(key) }
    suspend fun save(id: String): Boolean = access {
        store.write(key, id)
        true
    } ?: false

    private suspend fun <T> access(block: () -> T): T? = try {
        lock.withLock { withContext(Dispatchers.Default) { block() } }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null // Read-only portable profiles must still be able to use the manual.
    }
}

@Serializable
internal data class HelpChapter(
    val id: String, val name: String, val hint: String, val title: String, val intro: String,
    val steps: List<HelpStep>,
)

@Serializable
internal data class HelpStep(
    val num: String, val title: String, val blocks: List<HelpBlock>, val keywords: String = "",
    val aliases: List<String> = emptyList(), val related: List<String> = emptyList(),
    val group: String = "",
)

@Serializable
internal data class HelpBlock(
    val text: String = "", val note: Boolean = false, val cells: List<String> = emptyList(),
    val image: Int? = null, val width: Int = 0, val height: Int = 0, val extra: Boolean = false,
)

internal const val HELP_ROOT = "files/help"
internal suspend fun readHelpManual(): HelpManual = withContext(Dispatchers.Default) {
    val data = Res.readBytes("$HELP_ROOT/manual.json")
    HelpManual(Json.decodeFromString<List<HelpChapter>>(data.decodeToString(throwOnInvalidSequence = true)))
}

private fun String.searchKey() = lowercase().filter { it.isLetterOrDigit() }

// The offline guide supports emphasis and local section links only.
internal val helpMarkup = Regex("""\*\*(.+?)\*\*|\[\[(\d{2}-\d{2})\|([^\]]+)]]""")
private fun String.helpText() = helpMarkup.replace(this) { it.groupValues[1] + it.groupValues[3] }

internal class HelpTopic(val chapter: HelpChapter, val index: Int) {
    val step = chapter.steps[index]
    val id = chapter.id + "-" + step.num
    val body = step.blocks.joinToString(" ") { it.text.helpText() + it.cells.joinToString(" ") }
    private val head = step.title.searchKey()
    private val aliases = step.aliases.map { it.searchKey() }
    private val tags = (step.group + " " + step.keywords).searchKey()
    private val summary = (chapter.name + chapter.title + chapter.hint).searchKey()
    private val content = ((if (index == 0) chapter.intro.helpText() else "") + body).searchKey()

    fun rank(q: String) = when {
        q == id.searchKey() || q == head -> 120
        q in aliases -> 115
        q == chapter.id || q == chapter.name.searchKey() -> 110
        q in head -> 100
        q in tags -> 90
        index == 0 && q in summary -> 70
        q in content -> 50
        else -> 0
    }

    fun excerpt(query: String): String {
        val text = body.trim()
        val hit = text.indexOf(query.trim(), ignoreCase = true)
        if (hit < 0) return chapter.hint
        val start = (hit - 11).coerceAtLeast(0)
        return (if (start == 0) "" else "…") + text.drop(start).take(54) +
            (if (text.length > start + 54) "…" else "")
    }
}

internal class HelpManual(val chapters: List<HelpChapter>) {
    val topics = chapters.flatMap { c -> c.steps.indices.map { i -> HelpTopic(c, i) } }
    private val ids = topics.associateBy { it.id }
    init {
        require(topics.isNotEmpty() && ids.size == topics.size)
        require(topics.all { topic -> topic.step.related.all { it != topic.id && it in ids } })
        require(topics.all { topic ->
            val sentences = topic.step.blocks.map { it.text } + topic.chapter.intro
            sentences.all { text -> helpMarkup.findAll(text).all { match ->
                val dest = match.groupValues[2]
                dest.isEmpty() || dest in ids
            } }
        })
        require(chapters.all { c -> c.steps.isNotEmpty() && c.steps.all { s ->
            s.blocks.isNotEmpty() && s.blocks.all { b ->
                b.image == null || (b.image >= 0 && b.width > 0 && b.height > 0)
            }
        } })
    }
    fun find(id: String?) = if (id == null) null else ids[id]

    /** Stable sort preserves chapter order within a rank, including the two steps for 减仓. */
    fun search(query: String): List<HelpTopic> {
        val q = query.searchKey()
        if (q.isEmpty()) return emptyList()
        return topics.mapNotNull { t -> t.rank(q).takeIf { it > 0 }?.let { it to t } }
            .sortedByDescending { it.first }.map { it.second }
    }
}
