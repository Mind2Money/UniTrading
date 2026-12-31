package com.unitrading.app

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class CopyPreferences(
    val eventLimit: Int = 5000,
    val sound: Boolean = true,
    val notifyFills: Boolean = false,
    val desktopAlerts: Boolean = true,
) {
    init { require(eventLimit in listOf(1000, 5000, 20000)) }
}

internal val eventClock: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS")
internal fun Long.localCopyTime(): String =
    Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault()).format(eventClock)

@Serializable
internal enum class CopyEventKind { INFO, FILL, SKIP, REVIEW, DISCONNECT, INTENT }

@Serializable
internal data class CopyEvent(
    val at: Long, val message: String, val kind: CopyEventKind = CopyEventKind.INFO,
    val group: String? = null, val account: CopyAccount? = null, val symbol: String? = null,
    val receipt: CopyReceipt? = null, val masterFill: String? = receipt?.masterFill,
    val legacy: Boolean = false,
    val leader: CopyAccount? = null,
    val channel: String? = null,
    val action: CopyOperation? = receipt?.action,
    val sources: List<String> = receipt?.sources.orEmpty(),
    val reason: CopySkip? = null,
) {
    val line get() = if (legacy) message else "${at.localCopyTime()}  $message"
    val issue get() = kind == CopyEventKind.SKIP || kind == CopyEventKind.REVIEW || kind == CopyEventKind.DISCONNECT
    fun matches(search: String, onlyIssues: Boolean): Boolean {
        if (onlyIssues && !issue) return false
        if (search.isBlank()) return true
        val fields = listOfNotNull(line, group, account?.account, account?.broker, symbol, masterFill,
            receipt?.childFill, receipt?.orderId, channel, action?.name, reason?.name, sources.joinToString(" ")).joinToString(" ")
        return search.trim().split(' ').all { fields.contains(it, ignoreCase = true) }
    }
}

internal fun legacyCopyEvent(line: String, now: Long): CopyEvent {
    val at = runCatching { LocalDateTime.parse(line.substringBefore("  "), eventClock)
        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrDefault(now)
    return CopyEvent(at, line, legacy = true)
}

@Serializable
internal data class CopyWriteTrace(val requestId: String, val event: CopyEvent)

internal const val COPY_PREVIEW_LIMIT = 250

/** Producers never touch disk. There is a single IO consumer. Only the head and tail
 * pages change on a normal flush. SnapshotStore replaces a page atomically. */
internal class CopyJournal(private val store: SnapshotStore) {
    private val prefix = "desktop-copy-events-v2-"
    private val pageSize = 128
    private var pages = sortedMapOf<Long, List<CopyEvent>>()
    private var persisted = emptyMap<Long, List<CopyEvent>>()
    private val pending = ArrayDeque<CopyEvent>()
    private var loaded = false
    private var ownsArchive = false
    private var changed = false
    private var nextPage = 1L
    private var lastSweep = 0L
    var snapshot: List<CopyEvent> = emptyList()
        private set

    fun add(event: CopyEvent) = synchronized(pending) {
        if (pending.size == 20000) pending.removeFirst()
        pending.addLast(event)
    }

    /** Read just the newest page for the first frame. Full history loads on IO. */
    fun latest(now: Long = System.currentTimeMillis()): List<CopyEvent> {
        val last = store.keys().asSequence().filter { it.startsWith(prefix) }
            .mapNotNull { it.removePrefix(prefix).toLongOrNull() }.maxOrNull() ?: return emptyList()
        return Json.decodeFromString<List<CopyEvent>>(store.read("$prefix$last") ?: return emptyList())
            .asReversed().filter { it.at >= cutoff(now) }
    }

    /** One consumer at a time. A failed flush has already moved pending events
     * into the dirty pages. Retrying must never reload over those changes. */
    fun sync(locked: Boolean, legacy: List<String>, limit: Int): Boolean {
        val reload = !loaded || locked && !ownsArchive
        if (reload) {
            load(legacy, limit)
            loaded = true
            ownsArchive = locked
        }
        if (locked) flush(limit)
        return reload
    }

    /** Include anything queued while the archive was loading on the IO dispatcher. */
    fun preview(): List<String> {
        val fresh = synchronized(pending) { pending.takeLast(COPY_PREVIEW_LIMIT).asReversed() }
        return (fresh + snapshot.take(COPY_PREVIEW_LIMIT - fresh.size)).map { it.line }
    }

    private fun cutoff(now: Long) = now - 30L * 86_400_000L

    fun load(legacy: List<String>, limit: Int, now: Long = System.currentTimeMillis()) {
        val rows = sortedMapOf<Long, List<CopyEvent>>()
        for (key in store.keys().filter { it.startsWith(prefix) }) {
            val id = key.removePrefix(prefix).toLongOrNull() ?: continue
            val raw = store.read(key) ?: continue
            rows[id] = Json.decodeFromString<List<CopyEvent>>(raw)
        }
        pages = rows
        nextPage = (rows.lastKeyOrNull() ?: 0L) + 1
        persisted = rows.toMap()
        // One-time import of inline v1 events. Do not invent a date in the displayed text.
        if (rows.isEmpty()) append(legacy.asReversed().map { legacyCopyEvent(it, now) })
        changed = true
        prune(limit, now)
    }

    private fun java.util.SortedMap<Long, *>.lastKeyOrNull() = if (isEmpty()) null else lastKey()

    private fun append(batch: List<CopyEvent>) {
        if (batch.isEmpty()) return
        val last = pages.lastKeyOrNull()
        val previous = last?.let { pages.getValue(it) }.orEmpty()
        val n = minOf(batch.size, pageSize - previous.size)
        if (last != null && n > 0) pages[last] = previous + batch.take(n)
        batch.drop(if (last == null) 0 else n).chunked(pageSize).forEach { pages[nextPage++] = it }
        changed = true
    }

    private fun prune(limit: Int, now: Long) {
        var remaining = limit
        val cutoff = cutoff(now)
        for (id in pages.keys.toList().asReversed()) {
            val old = pages.getValue(id)
            val events = old.filter { it.at >= cutoff }.takeLast(remaining)
            remaining -= events.size
            if (events.size == old.size) continue
            if (events.isEmpty()) pages.remove(id) else pages[id] = events
            changed = true
        }
        if (changed) snapshot = pages.values.flatten().asReversed()
        lastSweep = now
    }

    fun flush(limit: Int, now: Long = System.currentTimeMillis()) {
        append(synchronized(pending) { pending.toList().also { pending.clear() } })
        if (changed || now - lastSweep >= 60_000L || snapshot.size > limit) prune(limit, now)
        if (!changed) return
        for ((id, events) in pages) if (persisted[id] !== events)
            store.write("$prefix$id", Json.encodeToString(events))
        for (id in persisted.keys - pages.keys) store.delete("$prefix$id")
        persisted = pages.toMap()
        changed = false
    }
}

internal data class CopyStats(val mean: Long?, val p95: Long?, val max: Long?, val skipped: Int, val samples: Int)

internal fun List<CopyEvent>.copyStats(): CopyStats {
    val times = filter { it.receipt != null && it.action != CopyOperation.REPAIR }
        .distinctBy { listOf(it.group, it.account, it.symbol, it.masterFill, it.receipt?.orderId, it.receipt?.childFill) }
        .mapNotNull { it.receipt?.takeIf { r -> r.cumulative == r.requested }?.latencyMs }.sorted()
    val p95 = times.getOrNull((times.size * 95 + 99) / 100 - 1)
    return CopyStats(if (times.isEmpty()) null else times.average().toLong(), p95, times.lastOrNull(),
        count { it.kind == CopyEventKind.SKIP }, times.size)
}
