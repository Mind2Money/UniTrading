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
import kotlin.coroutines.CoroutineContext

/** A recovery reminder is written before sending an order which can change an existing protection. */
@Serializable
internal data class ProtectionRecovery(val key: String, val broker: String, val account: String, val symbol: String)

internal class ProtectionRecoveries(private val store: SnapshotStore, private val io: CoroutineContext = Dispatchers.Default) {
    private val lock = Mutex()
    private val loaded = runCatching { store.read(KEY)?.let { Json.decodeFromString<List<ProtectionRecovery>>(it) }.orEmpty() }
    private var saved = loaded.getOrDefault(emptyList())
    private val active = mutableSetOf<String>()
    private val warnings = MutableStateFlow(saved)
    val unread = warnings.asStateFlow()

    private fun publish() { warnings.value = saved.filterNot { it.key in active } }
    private suspend fun save(items: List<ProtectionRecovery>): Boolean = try {
        withContext(io) { store.write(KEY, Json.encodeToString(items)) }
        saved = items
        true
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { false }

    suspend fun begin(item: ProtectionRecovery): Boolean = lock.withLock {
        if (loaded.isFailure || saved.any { it.key == item.key }) return@withLock false
        if (!save(saved + item)) return@withLock false
        active += item.key
        publish()
        true
    }

    /** Leave a durable reminder if the operation fails or if clearing the reminder itself fails. */
    suspend fun finish(item: ProtectionRecovery, successful: Boolean) = lock.withLock {
        if (successful) save(saved.filterNot { it.key == item.key })
        active -= item.key
        publish()
    }

    suspend fun dismiss(item: ProtectionRecovery) = lock.withLock {
        if (item.key !in active) save(saved.filterNot { it.key == item.key })
        publish()
    }

    private companion object { const val KEY = "pending-protection-adjustments-v1" }
}
