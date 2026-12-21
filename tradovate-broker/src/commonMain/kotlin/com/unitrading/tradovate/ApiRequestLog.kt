package com.unitrading.tradovate

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlin.time.Clock
import kotlin.time.TimeSource

/** Only the desktop entry point starts a journal. No account strings, payloads, URLs or exception text. */
object ApiRequestLog {
    private val active = MutableStateFlow<RequestJournal?>(null)
    internal val journal get() = active.value
    internal val enabled get() = journal != null
    private val groups = MutableStateFlow(0L)
    internal fun newGroup() = groups.updateAndGet { it + 1 }

    fun enable() {
        if (!enabled) active.compareAndSet(null, RequestJournal(20_000))
    }
    fun snapshot() = journal?.snapshot() ?: ApiLogSnapshot(0, emptyList())
    internal fun install(journal: RequestJournal?) { active.value = journal }
}

data class ApiLogSnapshot(val total: Long, val requests: List<ApiLogRow>)
data class ApiLogRow internal constructor(
    val number: Long, val epochMs: Long, val group: Long?, val transport: String,
    val route: String, val source: ApiSource, val chart: String, val retry: Boolean,
    val status: Int? = null, val result: String = "PENDING", val elapsedMs: Long? = null
)

/** A producer never waits for an export. Late completions cannot replace a newer slot. */
internal class RequestJournal(capacity: Int, private val wall: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val time: TimeSource = TimeSource.Monotonic) {
    private val serial = MutableStateFlow(0L)
    private val slots = Array(capacity) { MutableStateFlow<ApiLogRow?>(null) }
    private val chartLabel = Regex("(M1|OTHER_MINUTES|SECONDS|DAILY|RANGE|UNKNOWN)/(LIVE|LIVE_HISTORY|HISTORY|GAP|PRELOAD)")

    fun start(tag: Tag, budget: ApiBudget?): (Int, String) -> Unit {
        val at = time.markNow()
        val id = serial.updateAndGet { it + 1 }
        val row = ApiLogRow(id, wall(), budget?.journalGroup, if (tag.route.transport == "WS") "WS" else "REST",
            safeRoute(tag.route.name), tag.source, tag.chart.takeIf { chartLabel.matches(it) }.orEmpty(), tag.retry)
        val slot = slots[((id - 1) % slots.size).toInt()]
        slot.update { if (it == null || it.number < id) row else it }
        return { status, result ->
            slot.compareAndSet(row, row.copy(status = status.takeIf { it in 100..599 },
                result = result, elapsedMs = at.elapsedNow().inWholeMilliseconds))
        }
    }

    fun snapshot(): ApiLogSnapshot {
        val end = serial.value
        val rows = slots.mapNotNull { it.value }.filter { it.number <= end }.sortedBy { it.number }
        return ApiLogSnapshot(end, rows)
    }
}
