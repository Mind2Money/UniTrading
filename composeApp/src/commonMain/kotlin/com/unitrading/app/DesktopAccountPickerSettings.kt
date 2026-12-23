package com.unitrading.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Login IDs are stable across alias edits. Never key quick access by display name or by child ID. */
@Serializable
internal data class DesktopPickerSettings(
    val pinned: List<String> = emptyList(),
    val recent: List<String> = emptyList(),
    val hideReadOnly: Boolean = true,
) {
    fun ranked(logins: List<String>) = (pinned + recent + logins).distinct().filter { it in logins }
    fun shortcuts(logins: List<String>, active: String, browsing: String): List<String> {
        if (logins.size <= 4) return logins
        val order = ranked(logins)
        val required = setOf(active, browsing).intersect(logins.toSet())
        val visible = required + order.filterNot { it in required }.take(3 - required.size)
        return order.filter { it in visible }
    }
}

/** Local UI preferences. They are deliberately excluded from cloud alias payloads. */
internal class DesktopPickerPreferences(private val store: SnapshotStore) {
    private val key = "desktop-account-picker-v1"
    private val state = MutableStateFlow(runCatching {
        store.read(key)?.let { Json.decodeFromString<DesktopPickerSettings>(it) }
    }.getOrNull() ?: DesktopPickerSettings())
    val settings = state.asStateFlow()
    private val mutex = Mutex()
    suspend fun pin(id: String) = update { it.copy(pinned = if (id in it.pinned) it.pinned - id else listOf(id) + it.pinned) }
    suspend fun visit(id: String) = update { it.copy(recent = (listOf(id) + (it.recent - id)).take(12)) }
    suspend fun hideReadOnly(hide: Boolean) = update { it.copy(hideReadOnly = hide) }
    private suspend fun update(change: (DesktopPickerSettings) -> DesktopPickerSettings): Boolean = mutex.withLock {
        val next = change(state.value)
        if (next == state.value) return@withLock true
        try {
            withContext(Dispatchers.Default) { store.write(key, Json.encodeToString(next)) }
            state.value = next
            true
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { false }
    }
}
