package com.unitrading.chart.drawing

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal class TemplateFailure(val status: Int) : Exception()

/** This API never receives a Drawing, a workspace snapshot, a share code, or a caller-supplied owner. */
internal class AccountDrawingTemplates(
    val session: () -> Long?,
    private val post: suspend (Long, ByteArray) -> ByteArray,
) {
    @Serializable
    private data class Command(
        val op: String, val tool: String, val name: String = "", val revision: String = "",
        val settings: DrawingDefaults? = null,
    )
    @Serializable
    data class Entry(val name: String, val revision: String, val settings: DrawingDefaults)
    @Serializable
    data class Page(val tool: String, val entries: List<Entry>)

    private val json = Json { encodeDefaults = true }
    private val rev = Regex("[a-f0-9]{24}")
    internal suspend fun exchange(epoch: Long, body: ByteArray): ByteArray {
        if (session() != epoch) throw TemplateFailure(401)
        if (body.size > 128 * 1024) throw TemplateFailure(413)
        val response = post(epoch,body)
        if (session() != epoch) throw TemplateFailure(401)
        require(response.size <= 3 * 1024 * 1024)
        return response
    }

    private suspend fun send(epoch: Long, command: Command): Page = withContext(Dispatchers.Default) {
        val response = exchange(epoch, json.encodeToString(command).encodeToByteArray())
        val page = json.decodeFromString<Page>(response.decodeToString(throwOnInvalidSequence = true))
        require(page.tool == command.tool && page.entries.size <= 100)
        val names = mutableSetOf<String>()
        for (item in page.entries) {
            require(item.name.length in 1..48 && item.name.isNotBlank() && item.name == item.name.trim() &&
                item.name.none { it.isISOControl() } && names.add(item.name.lowercase()) && rev.matches(item.revision))
        }
        if (command.op != "list") {
            val result = page.entries.singleOrNull { it.name == command.name }
            if (command.op == "delete") require(result == null)
            else require(result != null && result.revision != command.revision && result.settings == command.settings)
        }
        page
    }
    suspend fun list(epoch: Long, tool: DrawingTool) = send(epoch,Command("list",tool.name))
    suspend fun edit(epoch: Long, tool: DrawingTool, name: String, expected: String, settings: DrawingDefaults?): Page {
        require(name.length in 1..48 && name.isNotBlank() && name == name.trim() && name.none { it.isISOControl() })
        require(rev.matches(expected) || expected.isEmpty() && settings != null)
        return send(epoch, Command(if (settings == null) "delete" else "save",tool.name,name,expected,settings))
    }
}
