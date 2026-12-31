package com.unitrading.app

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock

/** Presentation metadata only. Never persist licensed code, account tokens or community responses. */
@Serializable
internal data class ShelfState(
    val pinned: Set<String> = emptySet(),
    val origins: Map<String, String> = emptyMap(),
    val recent: Map<String, Long> = emptyMap(),
    val savedReferences: Set<Long> = emptySet(),
    val favoriteReferences: Set<Long> = emptySet(),
)

internal class IndicatorShelf(private val store: SnapshotStore) {
    private val key = "indicator-shelf-v1"
    private val lock = Mutex()
    private val data = MutableStateFlow(runCatching {
        store.read(key)?.let { Json.decodeFromString<ShelfState>(it) }
    }.getOrNull() ?: ShelfState())
    val state = data.asStateFlow()

    private suspend fun update(change: (ShelfState) -> ShelfState): Boolean = lock.withLock {
        val value = change(data.value)
        if (value == data.value) return@withLock true
        withContext(NonCancellable) {
            try {
                withContext(Dispatchers.Default) { store.write(key, Json.encodeToString(value)) }
                data.value = value
                true
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { false }
        }
    }

    suspend fun pin(id: String) = update { s ->
        s.copy(pinned = if (id in s.pinned) s.pinned - id else s.pinned + id)
    }
    suspend fun rememberOrigin(id: String, origin: String) = update { s -> s.copy(origins = s.origins + (id to origin)) }
    suspend fun used(id: String) = update { s ->
        s.copy(recent = ((s.recent - id) + (id to Clock.System.now().toEpochMilliseconds())).entries
            .sortedByDescending { it.value }.take(100).associate { it.key to it.value })
    }
    suspend fun favoriteReference(id: Long) = update { s ->
        s.copy(favoriteReferences = if (id in s.favoriteReferences) s.favoriteReferences - id else s.favoriteReferences + id)
    }
    suspend fun saveReference(id: Long, saved: Boolean) = update { s ->
        s.copy(savedReferences = if (saved) s.savedReferences + id else s.savedReferences - id)
    }
    suspend fun forget(id: String) = update { s ->
        s.copy(pinned = s.pinned - "mine-$id", origins = s.origins - id, recent = s.recent - "mine-$id")
    }
}
