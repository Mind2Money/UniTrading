package com.unitrading.app

import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json

/** Ordered watch lists are scoped to the broker, not to the currently selected account. */
class MarketWatchPreferences(private val store: SnapshotStore) {
    private val state = MutableStateFlow<Map<String, List<String>>>(try {
        store.read("market-watch-v1")?.let { Json.decodeFromString(it) } ?: emptyMap()
    } catch (_: Exception) { emptyMap() })
    val lists = state.asStateFlow()
    val error = MutableStateFlow<String?>(null)

    fun initialize(broker: String, instruments: List<Instrument>, selected: String) {
        if (broker in state.value || instruments.isEmpty()) return
        val defaults = if (broker.startsWith("tradovate-") || broker.startsWith("rithmic-"))
            listOf("@ES", "@NQ", "@CL", "@GC", "@MES", "@MNQ", "@MCL", "@MGC")
        else instruments.filter { it.isContinuous }.ifEmpty { instruments }.take(6).map { it.symbol }
        update(broker, (listOf(selected).filter { s -> instruments.any { it.symbol == s } } + defaults).distinct())
    }

    fun update(broker: String, symbols: List<String>) {
        state.value = state.value + (broker to symbols.distinct())
        try {
            store.write("market-watch-v1", Json.encodeToString(state.value))
            error.value = null
        } catch (_: Exception) { error.value = "自选保存失败，当前列表仍有效" }
    }
}

/**
 * Read ahead for open-chart symbols first, alternating symbols at each common time interval. The existing
 * watch-list and starred-interval targets follow; an empty openSymbols list preserves their original order.
 */
internal fun historyPreloadSeries(watch: List<String>, symbol: String, timeframe: Timeframe, favorites: List<Timeframe>,
    openSymbols: List<String> = emptyList()): List<Pair<String, Timeframe>> {
    val others = favorites.filter { it != timeframe }.sortedBy { it.seconds }
    // Visit each open symbol once per interval, so a second tab does not wait for every interval of the first.
    val frames = listOf(1, 3, 5, 10, 15, 30, 60).map(Timeframe::ofMinutes)
    val openCharts = frames.flatMap { frame -> openSymbols.filter(String::isNotBlank).distinct().map { it to frame } }
    return (openCharts + watch.map { it to timeframe } + others.filter { symbol in watch }.map { symbol to it } +
        others.flatMap { frame -> watch.map { it to frame } }).distinct()
}
