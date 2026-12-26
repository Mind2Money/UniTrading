package com.unitrading.broker.diagnostics

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlin.time.Clock
import kotlin.time.TimeSource

enum class ApiSource { USER, ACCOUNT, CONNECT, RESYNC, ACCOUNT_EVENT, TRADE_HISTORY, CHART_RETIRE, CHART_CLEANUP, RISK, PRELOAD, REPLAY, INDICATOR, MARKET, GAP, HISTORY, MATCH, CAPACITY, AUTH, OTHER, RISK_CONFIG }
enum class ApiBroker { TRADOVATE, RITHMIC }
enum class ApiPlant { PROBE, ORDER, TICKER, HISTORY, PNL, OTHER }

/** The desktop entry point enables one process-wide journal shared by all brokers and logins. */
object ApiRequestLog {
    private val active = MutableStateFlow<RequestJournal?>(null)
    val journal get() = active.value
    val enabled get() = journal != null
    private val groups = MutableStateFlow(0L)
    fun newGroup() = groups.updateAndGet { it + 1 }

    fun enable() {
        if (!enabled) active.compareAndSet(null, RequestJournal(20_000))
    }
    fun snapshot() = journal?.snapshot() ?: ApiLogSnapshot(0, emptyList())
    fun install(journal: RequestJournal?) { active.value = journal }
}

/** Process totals, independent of journal eviction. A hit may still need a tail refresh. */
data class RithmicCacheStats(
    val lookups: Long = 0, val hits: Long = 0, val projections: Long = 0,
    val historyRequests: Long = 0, val gapRequests: Long = 0,
)
data class ApiLogSnapshot(val total: Long, val requests: List<ApiLogRow>,
                          val rithmicCache: RithmicCacheStats = RithmicCacheStats())
data class ApiLogRow internal constructor(
    val number: Long, val epochMs: Long, val group: Long?, val transport: String,
    val route: String, val source: ApiSource, val chart: String, val retry: Boolean,
    val status: Int? = null, val result: String = "PENDING", val elapsedMs: Long? = null,
    val broker: ApiBroker = ApiBroker.TRADOVATE, val plant: ApiPlant? = null,
    val templateId: Int? = null, val rpCode: Int? = null,
)

/** A producer never waits for an export. Late completions cannot replace a newer slot.
 * Adapters supply only constant labels. No user, symbol, URL, payload or exception field. */
class RequestJournal(capacity: Int, private val wall: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val time: TimeSource = TimeSource.Monotonic) {
    private val serial = MutableStateFlow(0L)
    private val rithmic = MutableStateFlow(RithmicCacheStats())

    fun rithmicChartLookup(hit: Boolean, projected: Boolean) {
        rithmic.update { it.copy(lookups = it.lookups + 1, hits = it.hits + (if (hit) 1 else 0),
            projections = it.projections + (if (projected) 1 else 0)) }
    }

    private val slots = Array(capacity.also { require(it > 0) }) { MutableStateFlow<ApiLogRow?>(null) }
    private val chartLabel = Regex("(M1|OTHER_MINUTES|SECONDS|DAILY|RANGE|TICK|UNKNOWN)/(LIVE|LIVE_HISTORY|HISTORY|GAP|PRELOAD)")
    private val routeLabel = Regex("[A-Za-z][A-Za-z0-9_/]{0,63}")
    private val resultLabel = Regex("[A-Z][A-Z0-9_+]{0,63}")

    fun start(broker: ApiBroker, group: Long?, transport: String, route: String, source: ApiSource,
              chart: String, retry: Boolean, plant: ApiPlant? = null, templateId: Int? = null): (Int, String) -> Unit {
        if (broker == ApiBroker.RITHMIC && (route == "timeBarReplay" || route == "tickBarReplay")) {
            rithmic.update { it.copy(historyRequests = it.historyRequests + 1,
                gapRequests = it.gapRequests + (if (source == ApiSource.GAP) 1 else 0)) }
        }
        val at = time.markNow()
        val id = serial.updateAndGet { it + 1 }
        val row = ApiLogRow(id, wall(), group, if (transport == "WS") "WS" else "REST",
            route.takeIf(routeLabel::matches) ?: "other", source, chart.takeIf(chartLabel::matches).orEmpty(),
            retry, broker = broker, plant = plant, templateId = templateId)
        val slot = slots[((id - 1) % slots.size).toInt()]
        slot.update { if (it == null || it.number < id) row else it }
        return { code, result ->
            slot.compareAndSet(row, row.copy(
                status = code.takeIf { broker == ApiBroker.TRADOVATE && it in 100..599 },
                rpCode = code.takeIf { broker == ApiBroker.RITHMIC && it in 0..9999 },
                result = result.takeIf(resultLabel::matches) ?: "OTHER", elapsedMs = at.elapsedNow().inWholeMilliseconds))
        }
    }

    fun snapshot(): ApiLogSnapshot {
        val end = serial.value
        val rows = slots.mapNotNull { it.value }.filter { it.number <= end }.sortedBy { it.number }
        return ApiLogSnapshot(end, rows, rithmic.value)
    }
}
