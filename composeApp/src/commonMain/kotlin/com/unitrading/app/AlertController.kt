package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.chart.drawing.Drawing
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.random.Random
import kotlin.time.Clock

internal fun alertId() = Random.nextLong().toString(16) + Random.nextLong().toString(16)
internal fun alertNow() = Clock.System.now().toEpochMilliseconds()

@Serializable
internal data class AlertRecord(val id: String, val ruleId: String, val title: String, val message: String,
    val time: Long, val results: Map<AlertChannel, String>)

@Serializable
internal data class AlertBook(val rules: List<AlertRule> = emptyList(), val history: List<AlertRecord> = emptyList())

private const val ALERTS_KEY = "local-alerts-v1"
private val alertJson = Json { ignoreUnknownKeys = true }
private data class ChartDemand(val feed: BrokerPlugin, val symbols: Set<String>)
private data class Delivery(val event: AlertEnvelope, val tone: AlertTone)
private data class Cursor(val contract: String, val drawing: Drawing?, val fallback: Boolean,
    val evaluator: AlertEvaluator = AlertEvaluator())

/** One controller per terminal, never per workspace. Only this object writes the union of watchQuotes subscriptions. */
internal class AlertController(
    private val store: SnapshotStore,
    val platform: AlertPlatform?,
    private val drawingLookup: (DrawingTarget) -> Drawing?,
    private val clock: () -> Long = ::alertNow,
    private val post: AlertPost? = null,
) {
    private val writes = Mutex()
    private val vaultLock = Mutex()
    private val demand = MutableStateFlow<ChartDemand?>(null)
    private val cursors = mutableMapOf<String, Cursor>()
    private var activeFeeds = emptyList<BrokerPlugin>()
    private val queues = AlertChannel.entries.associateWith { Channel<Delivery>(16) }
    private var unreadable = false
    val storageError = MutableStateFlow<String?>(null)
    private val state = MutableStateFlow(try {
        val saved = store.read(ALERTS_KEY)?.let { alertJson.decodeFromString<AlertBook>(it) } ?: AlertBook()
        require(saved.rules.all { it.validation() == null } && saved.rules.distinctBy { it.id }.size == saved.rules.size)
        saved.copy(history = saved.history.map { event -> event.copy(results = event.results.mapValues {
            if (it.value == "待发送") "发送中断" else it.value
        }) })
    } catch (_: Exception) {
        unreadable = true
        storageError.value = "无法读取警报，已保留原文件"
        AlertBook()
    })
    val book = state.asStateFlow()
    val popup = MutableStateFlow<AlertEnvelope?>(null)
    val status = MutableStateFlow<Map<String, String>>(emptyMap())
    private var http: AlertHttp? = null
    private fun httpClient(): AlertPost = post ?: http ?: AlertHttp().also { http = it }

    fun chartQuotes(feed: BrokerPlugin, symbols: Set<String>) { demand.value = ChartDemand(feed, symbols) }
    fun clearChartQuotes(feed: BrokerPlugin) { if (demand.value?.feed === feed) demand.value = null }

    private suspend fun update(transform: (AlertBook) -> AlertBook): Boolean = writes.withLock {
        if (unreadable) return false
        val next = transform(state.value)
        if (next == state.value) return true
        withContext(NonCancellable) {
            try {
                withContext(Dispatchers.IO) { store.write(ALERTS_KEY, alertJson.encodeToString(next)) }
                state.value = next
                storageError.value = null
                true
            } catch (_: Exception) {
                storageError.value = "警报保存失败，请检查本机存储"
                false
            }
        }
    }

    suspend fun save(rule: AlertRule): Boolean {
        if (rule.validation() != null) return false
        return update { data ->
            data.copy(rules = listOf(rule) + data.rules.filterNot { it.id == rule.id })
        }.also { if (it) rearm(rule.id) }
    }

    suspend fun toggle(id: String) = update { data ->
        data.copy(rules = data.rules.map { rule ->
            if (rule.id != id) rule else if (rule.enabled) rule.copy(enabled = false)
            else rule.copy(enabled = true, firedAt = null, firedBar = null)
        })
    }.also { if (it) rearm(id) }

    // Adding a second rule to an existing subscription produces no subscription event.
    // Seed only the new rule so its first live crossing counts and the others keep their baselines.
    private suspend fun rearm(id: String) {
        reset(id)
        val rule = state.value.rules.firstOrNull { it.id == id && it.active(clock()) } ?: return
        val feed = activeFeeds.firstOrNull { it.descriptor.id == rule.feed } ?: return
        inspect(feed, feed.market.value, onlyId = id)
    }

    suspend fun delete(id: String) = update { data -> data.copy(rules = data.rules.filterNot { it.id == id }) }
        .also { if (it) reset(id) }

    suspend fun clearHistory() = update { it.copy(history = emptyList()) }

    private fun reset(id: String) {
        cursors.remove(id)
        status.value = status.value - id
    }

    suspend fun loadDestinations(): AlertDestinations = vaultLock.withLock {
        platform?.vault?.read()?.let { alertJson.decodeFromString<AlertDestinations>(it) } ?: AlertDestinations()
    }
    suspend fun setDestinations(value: AlertDestinations?): Boolean = vaultLock.withLock {
        val vault = platform?.vault ?: return false
        try {
            if (value == null) vault.clear() else vault.write(alertJson.encodeToString(value))
            true
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { false }
    }

    private suspend fun attempt(operation: suspend () -> Boolean): String = try {
        if (withTimeoutOrNull(25_000) { operation() } == true) "已发送" else "发送失败"
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { "发送失败" } // An HTTP exception can contain a bot token or a secret webhook URL.

    suspend fun test(channel: AlertChannel, addresses: AlertDestinations): String = attempt {
        val event = AlertEnvelope(alertId(), "UniTrading", "警报渠道测试 · Test notification", "TEST", clock(), "0", "TEST", 60, true)
        deliverAlert(channel, addresses, event, platform, ::httpClient)
    }

    private suspend fun result(id: String, channel: AlertChannel, value: String) {
        update { data -> data.copy(history = data.history.map {
            if (it.id == id) it.copy(results = it.results + (channel to value)) else it
        }) }
    }

    private suspend fun dispatch(channel: AlertChannel, player: TradeSoundPlayer) {
        for ((event, tone) in queues.getValue(channel)) {
            val outcome = attempt {
                when (channel) {
                    AlertChannel.POPUP -> { popup.value = event; true }
                    AlertChannel.SOUND -> { player.play(tone.path); true }
                    else -> deliverAlert(channel, if (channel.remote) loadDestinations() else AlertDestinations(), event,
                        platform, ::httpClient)
                }
            }
            result(event.id, channel, outcome)
        }
    }

    private suspend fun fire(rule: AlertRule, sample: AlertSample) {
        val message = rule.message(sample)
        val event = AlertEnvelope(alertId(), rule.name, message, rule.symbol, sample.time,
            formatFixed(sample.price, rule.decimals), rule.condition.name, rule.frame.seconds)
        val record = AlertRecord(event.id, rule.id, rule.name, message, sample.time, rule.channels.associateWith { "待发送" })
        // Commit one-shot consumption and the journal entry together, before any irreversible delivery.
        var consumed = false
        val saved = update { data ->
            if (rule !in data.rules || !rule.active(clock())) return@update data
            consumed = true
            data.copy(rules = data.rules.map {
                if (it.id == rule.id) it.copy(enabled = rule.frequency != AlertFrequency.ONCE,
                    firedAt = sample.time, firedBar = sample.bar) else it
            }, history = (listOf(record) + data.history).take(100))
        }
        if (!saved || !consumed) return
        if (rule.frequency == AlertFrequency.ONCE) reset(rule.id)
        rule.channels.forEach { channel ->
            if (queues.getValue(channel).trySend(Delivery(event, rule.tone)).isFailure) result(event.id, channel, "发送队列已满")
        }
    }

    private fun availability(id: String, label: String) {
        if (status.value[id] != label) status.value = status.value + (id to label)
        if (label != "监控中") cursors.remove(id)
    }

    internal suspend fun inspect(feed: BrokerPlugin, market: MarketSnapshot, event: QuoteEvent? = null, onlyId: String? = null) {
        val now = clock()
        val specs = feed.catalog.value.instruments
        for (rule in state.value.rules) {
            if (onlyId != null && rule.id != onlyId) continue
            if (rule.feed != feed.descriptor.id || !rule.active(now)) continue
            val spec = specs.firstOrNull { it.symbol == rule.symbol }
            val key = spec?.executionSymbol
            if (event != null && event.symbol != key) continue
            val quote = if (event != null) event.quote else key?.let(market.quotes::get)
            val price = quote?.let(rule.source::of)
            if (!market.connected || spec == null || key == null || price == null ||
                spec.priceDecimals != rule.decimals || spec.tickSize != rule.tick) {
                availability(rule.id, "等待行情")
                continue
            }
            val trade = rule.source == AlertPrice.LAST || rule.source == AlertPrice.AUTO && quote.lastTrade != null
            if (event != null && !event.snapshot && !(if (trade) event.trade else event.book)) continue
            if (event?.snapshot == true) cursors.remove(rule.id)
            val drawing = rule.drawing?.let(drawingLookup)
            if (rule.drawing != null && (drawing == null || drawing.tool != rule.drawing.tool || !drawing.canAlert())) {
                availability(rule.id, "绘图不存在或不可用")
                continue
            }
            val period = rule.frame.millis
            val time = event?.timeMs ?: quote.timeMs
            val bucket = time.floorDiv(period) * period
            val bounds = if (drawing == null) AlertBounds(rule.price.toDouble(), rule.upper?.toDouble() ?: rule.price.toDouble())
                else drawing.alertBounds(bucket, rule.frame, feed.history(rule.symbol, rule.frame), rule.extend)
            if (bounds == null) { availability(rule.id, "等待进入绘图时间范围"); continue }
            val fallback = rule.source == AlertPrice.AUTO && quote.lastTrade == null
            val previous = cursors[rule.id]
            val cursor = if (previous == null || previous.contract != key || previous.drawing != drawing || previous.fallback != fallback)
                Cursor(key, drawing, fallback).also { cursors[rule.id] = it } else previous
            availability(rule.id, "监控中")
            cursor.evaluator.observe(rule, AlertSample(time, price, bounds, bucket))?.let { fire(rule, it) }
        }
    }

    suspend fun run(registry: BrokerRegistry, player: TradeSoundPlayer): Unit = coroutineScope {
        AlertChannel.entries.forEach { launch { dispatch(it, player) } }
        val jobs = mutableMapOf<BrokerPlugin, Job>()
        val watched = mutableMapOf<BrokerPlugin, Set<String>>()
        val time = flow { while (true) { emit(clock()); delay(5_000) } }
        val requests = combine(state.map { it.rules }.distinctUntilChanged(), time) { rules, now ->
            rules.filter { it.active(now) }.groupBy { it.feed }.mapValues { (_, rows) -> rows.map { it.symbol }.toSet() }
        }.distinctUntilChanged()
        try {
            combine(registry.state, requests, demand) { plugins, rules, chart -> Triple(plugins.map { it.chartFeed }.distinct(), rules, chart) }
                .collect { (feeds, rules, chart) ->
                    activeFeeds = feeds.filter { it.descriptor.id in rules }
                    for (feed in watched.keys.toList()) if (feed !in feeds) {
                        watched.remove(feed)
                        feed.watchQuotes(emptySet())
                    }
                    for (feed in jobs.keys.toList()) if (feed !in feeds || feed.descriptor.id !in rules) {
                        jobs.remove(feed)?.cancel()
                        state.value.rules.filter { it.feed == feed.descriptor.id }.forEach { reset(it.id) }
                    }
                    for (feed in feeds) {
                        val alerts = rules[feed.descriptor.id].orEmpty()
                        val symbols = chart?.takeIf { it.feed === feed }?.symbols.orEmpty() + alerts
                        if (watched[feed].orEmpty() != symbols) {
                            feed.watchQuotes(symbols)
                            watched[feed] = symbols
                        }
                        if (alerts.isNotEmpty() && feed !in jobs) jobs[feed] = launch {
                            val events = feed.quoteEvents
                            if (events == null) feed.market.buffer(128).collect { inspect(feed, it) }
                            else {
                                var previous: Long? = null
                                events.onSubscription { inspect(feed, feed.market.value) }.collect { tick ->
                                    // Re-seed after a disconnect or a gap in the bounded stream. No invented crossing.
                                    if (tick.symbol == null || previous?.let { it + 1 != tick.sequence } == true)
                                        state.value.rules.filter { it.feed == feed.descriptor.id }.forEach { availability(it.id, "等待行情") }
                                    previous = tick.sequence
                                    if (tick.symbol != null) inspect(feed, feed.market.value, tick)
                                }
                            }
                        }
                    }
                }
        } finally {
            watched.keys.forEach { it.watchQuotes(emptySet()) }
            http?.close()
            http = null
            activeFeeds = emptyList()
            cursors.clear()
            status.value = emptyMap()
        }
    }
}
