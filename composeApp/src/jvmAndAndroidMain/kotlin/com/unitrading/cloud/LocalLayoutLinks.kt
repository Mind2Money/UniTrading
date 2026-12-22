package com.unitrading.cloud

import com.unitrading.app.ChartPreferences
import com.unitrading.app.SnapshotStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class LocalLink(val title: String, val revision: String, val flags: Int = 0, val automatic: Boolean = false)

/** Local only. A broker id is not part of a tab's identity. Never pack this file for sharing. */
internal class LocalLayoutLinks(private val disk: SnapshotStore) {
    companion object {
        const val KEY = "local-layout-links-v1"
        private val json = Json { ignoreUnknownKeys = true }
        private val tab = Regex("main|c[1-9][0-9]{0,13}")
        private val rev = Regex("[a-f0-9]{24}")
    }
    private fun read(): Map<String, Map<String,LocalLink>> =
        disk.read(KEY)?.let { json.decodeFromString<Map<String, Map<String,LocalLink>>>(it) }.orEmpty()

    fun load(user: String): Map<String,LocalLink> {
        if (user.isBlank()) return emptyMap()
        return runCatching {
            val p = disk.read("chart-v1")?.let { json.decodeFromString<ChartPreferences>(it).also(ChartPreferences::validate) }
                ?: return emptyMap()
            val live = p.extraCharts.mapTo(mutableSetOf()) { it.id }
            if (p.workspaceOrder.isEmpty() || "main" in p.workspaceOrder) live.add("main")
            val seen = mutableSetOf<String>()
            read()[user.lowercase()].orEmpty().filter { (id,b) ->
                id in live && tab.matches(id) && b.title.matches(CloudArchive.name) && rev.matches(b.revision) &&
                    b.flags in 0..3 && seen.add(b.title)
            }
        }.getOrDefault(emptyMap())
    }

    fun save(user: String, next: Map<String,LocalLink>) = synchronized(disk) {
        if (user.isBlank()) return@synchronized
        val key = user.lowercase()
        val before = read()
        // A replaced tab must never resume an earlier owner's automatic upload.
        val remaining = before.mapValues { (_, value) -> value - next.keys }.filterValues { it.isNotEmpty() } - key
        val result = if (next.isEmpty()) remaining else remaining + (key to next)
        if (result != before) disk.write(KEY, json.encodeToString(result))
    }

    fun replace(user: String, id: String, expected: LocalLink, next: LocalLink): Boolean = synchronized(disk) {
        val current = load(user)
        if (current[id] != expected) return@synchronized false
        save(user,current + (id to next))
        true
    }

    fun forget(id: String) = synchronized(disk) {
        val before = read()
        val after = before.mapValues { (_, v) -> v - id }.filterValues { it.isNotEmpty() }
        if (before != after) disk.write(KEY, json.encodeToString(after))
    }
}
