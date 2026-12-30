package com.unitrading.ui

import androidx.compose.runtime.*
import com.unitrading.broker.*
import com.unitrading.chart.chartSessionSource
import com.unitrading.chart.pine.PineSessionFeed
import com.unitrading.chart.pine.pineSessionFeed

/** Each mounted pane owns its requests, even when two panes share a workspace or symbol. */
internal class FlowPineSubscriptions {
    private val panes = mutableStateMapOf<Any, Set<Pair<String, Timeframe>>>()

    val series: List<Pair<PineSessionFeed, Timeframe>>
        get() = panes.values.flatten().map { (id, frame) ->
            (pineSessionFeed(id) ?: PineSessionFeed(id, regular = false)) to frame
        }.distinct()

    fun update(owner: Any, requests: Set<Pair<String, Timeframe>>) {
        if (requests.isEmpty()) panes.remove(owner)
        else if (panes[owner] != requests) panes[owner] = requests
    }
}

/** Broker snapshots are sorted. Never pass yesterday's close or bars ahead of the tape to Pine. */
internal fun flowSessionBars(bars: List<Candle>, day: CmeElectronicSession, clock: Long): List<Candle> {
    if (bars.isEmpty() || clock < day.openMs) return emptyList()
    fun start(time: Long): Int {
        val index = bars.binarySearchBy(time) { it.timeMs }
        return if (index < 0) index.inv() else index
    }
    val first = start(day.openMs)
    val end = start(minOf(clock, day.closeMs - 1) + 1)
    return when {
        first >= end -> emptyList()
        first == 0 && end == bars.size -> bars
        else -> bars.subList(first, end)
    }
}

internal class FlowCrossFeeds(
    val bars: Map<Pair<String, Timeframe>, List<Candle>>,
    val errors: Map<Pair<String, Timeframe>, String>,
    val onRequests: (Set<Pair<String, Timeframe>>) -> Unit,
)

@Composable
internal fun rememberFlowCrossFeeds(
    plugin: BrokerPlugin, subscriptions: FlowPineSubscriptions?, data: FlowView,
): FlowCrossFeeds {
    val owner = remember { Any() }
    var requests by remember { mutableStateOf(emptySet<Pair<String, Timeframe>>()) }
    DisposableEffect(subscriptions, owner) {
        onDispose { subscriptions?.update(owner, emptySet()) }
    }
    LaunchedEffect(subscriptions, requests) { subscriptions?.update(owner, requests) }
    val errors = mutableMapOf<Pair<String, Timeframe>, String>()
    val day = data.frame.contract?.tradingDay
    val clock = data.clock
    val feeds = if (requests.isEmpty() || day == null || clock == null) emptyMap() else {
        val market by plugin.market.collectAsState()
        requests.associateWith { request ->
            val (id, frame) = request
            val feed = pineSessionFeed(id) ?: PineSessionFeed(id, regular = false)
            val bars = key(request) {
                val raw = pineCrossHistory(plugin, feed, frame, market.revision)
                remember(CandleSnapshotKey(raw), day, clock) { flowSessionBars(raw, day, clock) }
            }
            if (bars.isEmpty() && market.connected && plugin is ChartHistoryRecovery) {
                val source = chartSessionSource(feed.symbol, frame, feed.regular)
                plugin.chartHistoryIssue(feed.symbol, source)?.let { errors[request] = "${feed.symbol} · ${it.message}" }
            }
            bars
        }
    }
    return FlowCrossFeeds(feeds, errors) { requests = it }
}
