package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.tradovate.TradovateBroker
import com.unitrading.chart.drawing.Drawing
import com.unitrading.chart.pine.MAX_SECURITY_FRAMES
import com.unitrading.chart.pine.PineSecurityPending
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.random.Random
import kotlin.time.Clock

internal fun alertId() = Random.nextLong().toString(16) + Random.nextLong().toString(16)
internal fun alertNow() = Clock.System.now().toEpochMilliseconds()

@Serializable
internal data class AlertRecord(val id: String, val ruleId: String, val title: String, val message: String,
    val time: Long, val results: Map<AlertChannel, String>,
    val feed: String? = null, val symbol: String? = null, val price: Long? = null, val decimals: Int? = null,
    val contract: String? = null, val attempts: Map<AlertChannel, Int> = emptyMap())

@Serializable
internal data class AlertBook(val rules: List<AlertRule> = emptyList(), val history: List<AlertRecord> = emptyList(),
    val templates: List<AlertPreset> = emptyList(),
    val archivedRules: List<JsonObject> = emptyList(), val archivedTemplates: List<JsonObject> = emptyList(),
    // Presentation only. Rule equality, trigger cursors, subscriptions and templates never change on a visibility toggle.
    val hiddenChartIds: Set<String> = emptySet(),
)

internal const val MAX_ALERT_RULES = 30

internal fun AlertBook.atLimitFor(id: String) =
    rules.size >= MAX_ALERT_RULES && rules.none { it.id == id }

private const val ALERTS_KEY = "local-alerts-v1"
private val alertJson = Json { ignoreUnknownKeys = true }
// Keep the original objects out of the live model. Ignoring unknown fields alone would
// turn an old group into a live alert on its first condition. Removed FVG modes also need
// separating before enum decoding, otherwise they make the entire book unreadable.
private fun readAlertBook(text: String): AlertBook {
    val root = alertJson.parseToJsonElement(text).jsonObject
    val fields = root.toMutableMap()
    fun separate(key: String, archive: String) {
        val rows = root[key]?.jsonArray ?: return
        val (legacy, single) = rows.partition { row ->
            val rule = if (key == "templates") row.jsonObject.getValue("rule") else row
            val extra = rule.jsonObject["additional"]
            val mode = (rule.jsonObject["signal"] as? JsonObject)?.get("mode")?.jsonPrimitive?.contentOrNull
            mode == "GAP_ENTER" || mode == "GAP_FILL" || extra != null && (extra !is JsonArray || extra.isNotEmpty())
        }
        if (legacy.isNotEmpty()) {
            fields[key] = JsonArray(single)
            fields[archive] = JsonArray(root[archive]?.jsonArray.orEmpty() + legacy)
        }
    }
    separate("rules", "archivedRules")
    separate("templates", "archivedTemplates")
    return alertJson.decodeFromJsonElement<AlertBook>(JsonObject(fields))
}

private data class ChartDemand(val feed: BrokerPlugin, val symbols: Set<String>)
private typealias AlertSeries = Pair<String, Timeframe>
private data class SeriesDemand(val feed: BrokerPlugin, val series: List<AlertSeries>, val extended: Set<AlertSeries>,
    val contract: String?, val pine: Set<AlertSeries> = emptySet(), val nativeAlerts: Set<AlertSeries> = emptySet())
private data class AlertDemand(val symbols: Set<String>, val series: Set<AlertSeries>)
private fun BrokerPlugin.quotesOnline(market: MarketSnapshot = this.market.value) =
    market.connected && quoteConnection?.value != false
private data class Delivery(val event: AlertEnvelope, val tone: AlertTone, val created: Long, val settings: Long,
    val attempt: Int = 1)
private const val DELIVERY_WINDOW = 60_000L
private const val MAX_PENDING = 16
private fun AlertBook.interruptPending() = copy(history = history.map { event ->
    event.copy(results = event.results.mapValues {
        if (it.value == "待发送" || it.value == "等待重试") "发送中断" else it.value
    })
})
private class Cursor(val contract: String, val drawing: Drawing?, val fallback: Boolean,
    val restoredThrough: Long?, val quotes: AlertQuoteClock = AlertQuoteClock(),
    val evaluator: AlertEvaluator = AlertEvaluator(), var monitor: RuleMonitor = RuleMonitor(),
    val evaluation: Mutex = Mutex(), var warming: Boolean = false)

/** One terminal-wide owner of chart and alert subscriptions, independent of individual chart lifetimes. */
internal class AlertController(
    private val store: SnapshotStore,
    val platform: AlertPlatform?,
    private val drawingLookup: (DrawingTarget) -> Drawing?,
    private val clock: () -> Long = ::alertNow,
    private val post: AlertPost? = null,
    private val storageDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val writes = Mutex()
    private val vaultLock = Mutex()
    private var settingsVersion = 0L
    private val demand = MutableStateFlow<ChartDemand?>(null)
    private val seriesDemand = MutableStateFlow<SeriesDemand?>(null)
    // A follower can use a login other than the currently visible chart. Desktop only sets
    // this extra quote demand. The chart and alert paths remain the sole subscription owner.
    private val copyDemand = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    private val cursors = mutableMapOf<String, Cursor>()
    private val pineFrames = MutableStateFlow<Map<String, Set<Timeframe>>>(emptyMap())
    private val openWindows = mutableMapOf<String, Long>()
    private var activeFeeds = emptyList<BrokerPlugin>()
    private val queues = AlertChannel.entries.associateWith { Channel<Delivery>(MAX_PENDING) }
    private var unreadable = false
    val storageError = MutableStateFlow<String?>(null)
    private val state = MutableStateFlow(try {
        val saved = store.read(ALERTS_KEY)?.let(::readAlertBook) ?: AlertBook()
        require(saved.rules.all { it.validation() == null } && saved.rules.distinctBy { it.id }.size == saved.rules.size)
        saved.interruptPending()
    } catch (_: Exception) {
        unreadable = true
        storageError.value = "无法读取警报，已保留原文件"
        AlertBook()
    })
    val book = state.asStateFlow()
    val popup = MutableStateFlow<AlertEnvelope?>(null)
    val deliveryFailure = MutableStateFlow<AlertDeliveryFailure?>(null)
    val monitorNotice = MutableStateFlow<MonitorNotice?>(null)
    private val watchdog = AlertWatchdog()
    val status = MutableStateFlow<Map<String, String>>(emptyMap())
    val health = MutableStateFlow<Map<String, AlertHealth>>(emptyMap())
    internal var lastComputations = 0
        private set
    internal var lastReused = 0
        private set
    private var http: AlertHttp? = null
    private fun httpClient(): AlertPost = post ?: http ?: AlertHttp().also { http = it }

    fun setCopyDemand(symbolsByFeedId: Map<String, Set<String>>) {
        copyDemand.value = symbolsByFeedId.mapValues { it.value.toSet() }
    }

    fun chartQuotes(feed: BrokerPlugin, symbols: Set<String>) { demand.value = ChartDemand(feed, symbols) }
    fun clearChartQuotes(feed: BrokerPlugin) { if (demand.value?.feed === feed) demand.value = null }

    fun chartSeries(feed: BrokerPlugin, series: List<AlertSeries>, extended: Set<AlertSeries>, contract: String?) {
        seriesDemand.value = SeriesDemand(feed, series, extended, contract)
    }
    fun chartSeries(feed: BrokerPlugin, series: List<AlertSeries>, extended: Set<AlertSeries>, contract: String?,
        pine: Set<AlertSeries>) {
        seriesDemand.value = SeriesDemand(feed, series, extended, contract, pine)
    }
    fun clearChartSeries(feed: BrokerPlugin) { if (seriesDemand.value?.feed === feed) seriesDemand.value = null }

    private suspend fun update(transform: (AlertBook) -> AlertBook?): Boolean = writes.withLock {
        if (unreadable) return false
        val next = transform(state.value) ?: return false
        if (next == state.value) return true
        withContext(NonCancellable) {
            try {
                withContext(storageDispatcher) { store.write(ALERTS_KEY, alertJson.encodeToString(next)) }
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
            // Check inside the write lock so simultaneous saves cannot take the same last slot.
            if (data.atLimitFor(rule.id)) return@update null
            data.copy(rules = listOf(rule) + data.rules.filterNot { it.id == rule.id })
        }.also { if (it) rearm(rule.id) }
    }

    suspend fun saveTemplate(rule: AlertRule): Boolean {
        if (rule.drawing != null || rule.validation() != null) return false
        val template = AlertPreset(alertId(), rule.fresh().copy(enabled = false))
        return update { it.copy(templates = listOf(template) + it.templates) }
    }

    suspend fun deleteTemplate(id: String) = update { data -> data.copy(templates = data.templates.filterNot { it.id == id }) }

    suspend fun toggleChartVisibility(id: String) = update { book ->
        if (book.rules.none { it.id == id }) return@update null
        val hidden = book.hiddenChartIds
        book.copy(hiddenChartIds = if (id in hidden) hidden - id else hidden + id)
    }

    suspend fun pause(id: String) = update { data ->
        data.copy(rules = data.rules.map { if (it.id == id) it.copy(enabled = false) else it })
    }.also { if (it) reset(id) }

    suspend fun toggle(id: String) = update { data ->
        data.copy(rules = data.rules.map { rule ->
            if (rule.id != id) rule else if (rule.enabled) rule.copy(enabled = false)
            else rule.fresh(rule.id).copy(expires = rule.expires)
        })
    }.also { if (it) rearm(id) }

    // Adding a second rule to an existing subscription produces no subscription event.
    // Seed only the new rule so its first live crossing counts and the others keep their baselines.
    private suspend fun rearm(id: String) {
        reset(id)
        val rule = state.value.rules.firstOrNull { it.id == id && it.active(clock()) } ?: return
        if (!inWindow(rule, clock())) return
        val feed = activeFeeds.firstOrNull { it.descriptor.id == rule.feed } ?: return
        inspect(feed, feed.market.value, onlyId = id)
    }

    /** Compare against the price the gesture started on, so an expired, triggered or edited rule cannot be revived. */
    suspend fun moveLevel(id: String, from: Long, to: Long): Boolean {
        var moved = false
        val saved = update { data ->
            val rule = data.rules.firstOrNull { it.id == id } ?: return@update data
            if (!rule.active(clock()) || rule.drawing != null || rule.signal != null || from == to) return@update data
            val next = when (from) {
                rule.price -> rule.copy(price = to, name = if (rule.name == "${rule.symbol} · ${formatFixed(from, rule.decimals)}")
                    "${rule.symbol} · ${formatFixed(to, rule.decimals)}" else rule.name)
                rule.upper -> rule.copy(upper = to)
                else -> return@update data
            }
            if (next.validation() != null) return@update data
            moved = true
            data.copy(rules = data.rules.map { if (it.id == id) next else it })
        }
        if (saved && moved) rearm(id)
        return saved && moved
    }

    suspend fun delete(id: String) = update { data -> data.copy(rules = data.rules.filterNot { it.id == id }, hiddenChartIds = data.hiddenChartIds - id) }
        .also { if (it) reset(id) }

    suspend fun clearHistory() = update { it.copy(history = emptyList()) }

    private fun reset(id: String) {
        watchdog.forget(id)
        openWindows.remove(id)
        cursors.remove(id)
        if (id in pineFrames.value) pineFrames.value = pineFrames.value - id
        status.value = status.value - id
        health.value = health.value - id
    }

    suspend fun loadDestinations(): AlertDestinations = vaultLock.withLock {
        platform?.vault?.read()?.let { alertJson.decodeFromString<AlertDestinations>(it) } ?: AlertDestinations()
    }
    suspend fun setDestinations(value: AlertDestinations?): Boolean = vaultLock.withLock {
        val vault = platform?.vault ?: return false
        try {
            if (value == null) vault.clear() else vault.write(alertJson.encodeToString(value))
            settingsVersion++
            true
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { false }
    }

    private suspend fun attempt(operation: suspend () -> Boolean): String = try {
        when (withTimeoutOrNull(25_000) { operation() }) {
            true -> "已发送"
            false -> "发送失败"
            null -> "发送结果未知"
        }
    } catch (cancel: CancellationException) { throw cancel }
    catch (retry: RetryAlert) { throw retry }
    catch (_: AlertUnconfirmed) { "发送结果未知" }
    catch (_: Exception) { "发送失败" } // An HTTP exception can contain a bot token or a secret webhook URL.

    suspend fun test(channel: AlertChannel, addresses: AlertDestinations): String = try {
        val event = AlertEnvelope(alertId(), "UniTrading", "警报渠道测试 · Test notification", "TEST", clock(), "0", "TEST", 60, true)
        attempt { deliverAlert(channel, addresses, event, platform, ::httpClient) }
    } catch (_: RetryAlert) { "发送失败" }

    private suspend fun result(item: Delivery, channel: AlertChannel, value: String): Boolean {
        val saved = update { data -> data.copy(history = data.history.map {
            if (it.id == item.event.id) it.copy(results = it.results + (channel to value),
                attempts = it.attempts + (channel to item.attempt)) else it
        }) }
        if (value != "已发送" && value != "等待重试") {
            deliveryFailure.value = AlertDeliveryFailure(item.event.id, item.event.symbol, channel, value)
        }
        return saved
    }

    private suspend fun send(item: Delivery, channel: AlertChannel, player: TradeSoundPlayer): String {
        val (event, tone) = item
        if (channel.remote && clock() - item.created !in 0L until DELIVERY_WINDOW) return "已超过发送时限"
        if (channel.remote && item.settings != settingsVersion) return "渠道设置已更改"
        return attempt {
            when (channel) {
                AlertChannel.POPUP -> { popup.value = event; true }
                AlertChannel.SOUND -> { player.play(tone.path); true }
                else -> {
                    val addresses = if (channel.remote) loadDestinations() else AlertDestinations()
                    if (channel.remote && item.settings != settingsVersion) return@attempt false
                    deliverAlert(channel, addresses, event, platform, ::httpClient)
                }
            }
        }
    }

    // Delayed attempts return to the same serial worker. They neither hold up fresh alerts
    // nor create an unbounded backlog of sleeping jobs during an outage.
    private suspend fun dispatch(channel: AlertChannel, player: TradeSoundPlayer) = coroutineScope {
        val queue = queues.getValue(channel)
        var sleeping = 0
        for (item in queue) {
            if (item.attempt > 1 && book.value.history.none { it.id == item.event.id && it.results[channel] == "等待重试" }) continue
            val outcome = try {
                send(item, channel, player)
            } catch (retry: RetryAlert) {
                val wait = maxOf(if (item.attempt == 1) 2_000L else 8_000L, retry.afterMillis)
                when {
                    !channel.remote || item.attempt >= 3 -> "发送失败"
                    clock() - item.created + wait >= DELIVERY_WINDOW -> "已超过发送时限"
                    sleeping >= MAX_PENDING -> "发送队列已满"
                    else -> {
                        if (!result(item, channel, "等待重试")) continue
                        sleeping++
                        launch {
                            delay(wait)
                            sleeping--
                            if (queue.trySend(item.copy(attempt = item.attempt + 1)).isFailure)
                                result(item, channel, "发送队列已满")
                        }
                        continue
                    }
                }
            }
            result(item, channel, outcome)
        }
    }

    private suspend fun fire(rule: AlertRule, sample: AlertSample, contract: String) {
        val message = rule.message(sample)
        val event = AlertEnvelope(alertId(), rule.name, message, rule.symbol, sample.time,
            formatFixed(sample.price, rule.decimals),
            if (rule.signal?.dynamic == true) "PINE_ALERT" else rule.condition.name, rule.frame.seconds)
        val record = AlertRecord(event.id, rule.id, rule.name, message, sample.time, rule.channels.associateWith { "待发送" },
            rule.feed, rule.symbol, sample.price, rule.decimals, contract)
        val delivery = Delivery(event, rule.tone, clock(), settingsVersion)
        // Commit one-shot consumption and the journal entry together, before any irreversible delivery.
        var consumed = false
        val saved = update { data ->
            val now = clock()
            if (rule !in data.rules || !rule.monitoring(now) || !rule.canFire(sample)) return@update data
            // An indicator computation or a storage lock may straddle the end of its window.
            if (rule.schedule != null && sample.time !in rule.schedule.currentOrNext(now)) return@update data
            consumed = true
            data.copy(rules = data.rules.map {
                if (it.id == rule.id) it.copy(enabled = rule.frequency != AlertFrequency.ONCE,
                    firedAt = sample.time, firedBar = sample.bar, firedOrdinal = sample.ordinal,
                    scriptOnceBar = if (sample.scriptOnce) sample.bar else it.scriptOnceBar) else it
            }, history = (listOf(record) + data.history).take(100))
        }
        if (!saved || !consumed) return
        if (rule.frequency == AlertFrequency.ONCE) reset(rule.id)
        rule.channels.forEach { channel ->
            if (queues.getValue(channel).trySend(delivery).isFailure) result(delivery, channel, "发送队列已满")
        }
    }

    private fun availability(id: String, label: String) {
        if (status.value[id] != label) status.value = status.value + (id to label)
        if (label !in listOf("监控中", "等待指标数据")) cursors.remove(id)
    }

    // Both the timer and the tick path enforce boundaries. The app may sleep through an entire
    // closed period, and other rules may keep the same symbol subscribed while this one is idle.
    private fun inWindow(rule: AlertRule, now: Long): Boolean {
        val window = rule.schedule?.currentOrNext(now) ?: return true
        if (now !in window) {
            if (status.value[rule.id] != OUTSIDE_SCHEDULE) {
                reset(rule.id)
                availability(rule.id, OUTSIDE_SCHEDULE)
            }
            return false
        }
        if (openWindows[rule.id] != window.start) {
            reset(rule.id)
            openWindows[rule.id] = window.start
            availability(rule.id, "等待行情")
        }
        return true
    }

    // Pine resolves timeframe inputs and expressions at runtime. Keep requests with the rule, not
    // the chart. A missing series must warm up silently, even if its first quote arrives much later.
    private suspend fun observeIndicator(rule: AlertRule, cursor: Cursor, spec: Instrument, time: Long,
        price: Long, live: Boolean, ordinal: Long, calculations: AlertCalculations,
        history: (Timeframe) -> List<Candle>): MonitorResult {
        val bars = history(rule.frame)
        val waiting = MonitorResult(emptyList(), false, false)
        var frames = pineFrames.value[rule.id].orEmpty()
        var deliver = live && !cursor.warming
        while (true) {
            val feeds = if (frames.isEmpty()) emptyMap() else frames.associateWith { history(it) }
            if (feeds.values.any { it.isEmpty() }) {
                if (!cursor.warming) cursor.monitor = RuleMonitor()
                cursor.warming = true
                return waiting
            }
            try {
                return withContext(Dispatchers.Default) {
                    cursor.monitor.observe(rule, spec, bars, time, price, deliver, ordinal, calculations, feeds)
                }.also { cursor.warming = !it.ready && rule.signal?.mode == SignalMode.PINE }
            } catch (pending: PineSecurityPending) {
                if (cursors[rule.id] !== cursor) return waiting
                require(pending.symbol == null && frames.size < MAX_SECURITY_FRAMES && pending.frame !in frames)
                frames = frames + pending.frame
                pineFrames.value = pineFrames.value + (rule.id to frames)
                cursor.monitor = RuleMonitor()
                deliver = false
            }
        }
    }

    internal suspend fun inspect(feed: BrokerPlugin, market: MarketSnapshot, event: QuoteEvent? = null, onlyId: String? = null,
        indicators: Boolean? = null) {
        val now = clock()
        val specs = feed.catalog.value.instruments
        val batches = mutableMapOf<AlertSeries, List<Candle>>()
        val calculations = AlertCalculations()
        for (rule in state.value.rules) {
            if (indicators != null && (rule.signal != null) != indicators) continue
            if (onlyId != null && rule.id != onlyId) continue
            if (rule.feed != feed.descriptor.id || !rule.active(now) || !inWindow(rule, now)) continue
            if (!feed.quotesOnline(market)) {
                availability(rule.id, "行情已断开")
                continue
            }
            val spec = specs.firstOrNull { it.symbol == rule.symbol }
            val key = spec?.executionSymbol
            if (event != null && event.symbol != key) continue
            val quote = if (event != null) event.quote else key?.let(market.quotes::get)
            val price = quote?.let(rule.source::of)
            if (spec == null || key == null || price == null ||
                spec.priceDecimals != rule.decimals || spec.tickSize != rule.tick) {
                availability(rule.id, "等待行情")
                continue
            }
            val trade = rule.source == AlertPrice.LAST || rule.source == AlertPrice.AUTO && quote.lastTrade != null
            if (event != null && !event.snapshot && !(if (trade) event.trade else event.book)) continue
            val time = event?.timeMs ?: quote.timeMs
            if (rule.schedule != null && time !in rule.schedule.currentOrNext(now)) continue
            if (event?.snapshot == true) cursors.remove(rule.id)
            val drawing = try {
                rule.drawing?.let(drawingLookup)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
            if (rule.drawing != null && (drawing == null || drawing.tool != rule.drawing.tool || !drawing.canAlert())) {
                availability(rule.id, "绘图不存在或不可用")
                continue
            }
            val period = rule.frame.millis
            val bucket = time.floorDiv(period) * period
            val fallback = rule.source == AlertPrice.AUTO && quote.lastTrade == null
            val previous = cursors[rule.id]
            val oldHealth = health.value[rule.id]
            // An account reconnect can republish its cached book before the first new quote.
            // It must not restore monitoring or act as a baseline across the outage.
            if (previous == null && oldHealth != null && time <= oldHealth.quoteTime) continue
            val current = if (previous == null || previous.contract != key || previous.drawing != drawing || previous.fallback != fallback)
                Cursor(key, drawing, fallback, rule.firedAt).also { cursors[rule.id] = it } else previous
            // History-only revisions, including older chart pages, cannot advance a rule.
            val ordinal = current.quotes.accept(time, price, event?.sequence)
            if (ordinal == null) {
                if (oldHealth != null && event != null) health.value = health.value +
                    (rule.id to oldHealth.copy(ignored = oldHealth.ignored + 1))
                continue
            }
            // Preserve the quote clock, but never infer a crossing across a silent period.
            val cursor = if (previous === current && oldHealth?.silent(now) == true)
                Cursor(key, drawing, fallback, rule.firedAt, current.quotes).also { cursors[rule.id] = it } else current
            val live = previous === cursor && event?.snapshot != true && cursor.restoredThrough?.let { time > it } != false
            val latest = AlertHealth(time, now, oldHealth?.calculated, ignored = oldHealth?.ignored ?: 0)
            if (rule.signal != null) {
                val result = try {
                    cursor.evaluation.withLock {
                        observeIndicator(rule, cursor, spec, time, price, live, ordinal, calculations) { frame ->
                            batches.getOrPut(rule.symbol to frame) { feed.history(rule.symbol, frame) }
                        }
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) {
                    if (cursors[rule.id] === cursor) {
                        health.value = health.value + (rule.id to latest)
                        availability(rule.id, "指标暂不可用")
                    }
                    continue
                }
                if (cursors[rule.id] !== cursor || !feed.quotesOnline()) continue
                lastComputations = calculations.computations
                lastReused = calculations.reused
                health.value = health.value + (rule.id to latest.copy(
                    calculated = if (result.calculated) clock() else latest.calculated))
                availability(rule.id, if (result.ready) "监控中" else "等待指标数据")
                for (hit in result.hits) {
                    if (cursors[rule.id] !== cursor) break
                    val activeRule = state.value.rules.firstOrNull { it.id == rule.id } ?: break
                    if (!activeRule.monitoring(clock())) break
                    fire(activeRule, hit, key)
                }
                continue
            }
            val bounds = if (drawing == null) AlertBounds(rule.price.toDouble(), rule.upper?.toDouble() ?: rule.price.toDouble())
                else try {
                    drawing.alertBounds(bucket, rule.frame, feed.history(rule.symbol, rule.frame), rule.extend)
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) {
                    availability(rule.id, "绘图不存在或不可用")
                    continue
                }
            if (bounds == null) { availability(rule.id, "等待进入绘图时间范围"); continue }
            availability(rule.id, "监控中")
            health.value = health.value + (rule.id to latest.copy(calculated = clock()))
            cursor.evaluator.observe(rule, AlertSample(time, price, bounds, bucket, live = live, ordinal = ordinal))?.let { fire(rule, it, key) }
        }
    }

    private suspend fun monitorFeed(feed: BrokerPlugin, indicators: Boolean) {
        fun seed() = state.value.rules.filter {
            it.feed == feed.descriptor.id && (it.signal != null) == indicators && it.monitoring(clock())
        }.forEach { availability(it.id, if (feed.quotesOnline()) "等待行情" else "行情已断开") }
        val events = feed.quoteEvents
        if (events == null) {
            feed.market.buffer(128).collect { inspect(feed, it, indicators = indicators) }
        } else {
            var previous: Long? = null
            events.onSubscription { inspect(feed, feed.market.value, indicators = indicators) }.collect { tick ->
                if (previous?.let { tick.sequence <= it } == true) return@collect
                if (tick.symbol == null || previous?.let { it + 1 != tick.sequence } == true) seed()
                previous = tick.sequence
                if (tick.symbol != null) inspect(feed, feed.market.value, tick, indicators = indicators)
            }
        }
    }

    private fun checkMonitoring(registry: BrokerRegistry, now: Long): MonitorNotice? {
        val feeds = registry.plugins.map { it.chartFeed }.associateBy { it.descriptor.id }
        val rules = book.value.rules
        for (rule in rules) {
            if (!rule.active(now) || !inWindow(rule, now)) continue
            if (feeds[rule.feed]?.quotesOnline() != true) availability(rule.id, "行情已断开")
            else if (status.value[rule.id] == "行情已断开") availability(rule.id, "等待行情")
        }
        return watchdog.check(now, rules, status.value, health.value)
    }

    suspend fun run(registry: BrokerRegistry, player: TradeSoundPlayer, render: (String) -> String = { it }): Unit = coroutineScope {
        AlertChannel.entries.forEach { launch { dispatch(it, player) } }
        val jobs = mutableMapOf<BrokerPlugin, Job>()
        val watched = mutableMapOf<BrokerPlugin, Set<String>>()
        val series = mutableMapOf<BrokerPlugin, SeriesDemand>()
        val time = flow {
            while (true) {
                val now = clock()
                checkMonitoring(registry, now)?.let { notice ->
                    monitorNotice.value = notice
                    val system = notice.changes.filter { it.system }
                    if (system.isNotEmpty() && platform != null) launch {
                        val summary = notice.copy(changes = system)
                        attempt { platform.notify(render("警报监控"), summary.message(render)) }
                    }
                }
                emit(now)
                // Also wake on whole minutes, including when no charts or quotes are active.
                delay(minOf(5_000L, 60_000L - clock().mod(60_000L)))
            }
        }
        val requests = combine(state.map { it.rules }.distinctUntilChanged(), time, pineFrames) { rules, now, frames ->
            rules.filter { it.monitoring(now) }.groupBy { it.feed }.mapValues { (_, rows) ->
                AlertDemand(rows.map { it.symbol }.toSet(), rows.filter { it.signal != null || it.drawing != null }
                    .flatMap { rule -> (frames[rule.id].orEmpty() + rule.frame).map { rule.symbol to it } }.toSet())
            }
        }.distinctUntilChanged()
        try {
            combine(registry.state, requests, demand, seriesDemand, copyDemand) { plugins, rules, chart, bars, copy ->
                Triple(plugins.map { it.chartFeed }.distinct(), rules, Triple(chart, bars, copy))
            }.collect { (feeds, rules, demands) ->
                val (chart, bars, copy) = demands
                for (feed in series.keys.toList()) if (feed !in feeds) {
                    series.remove(feed)
                    feed.watchAllWithExtendedHistory(emptyList(), emptySet())
                }
                activeFeeds = feeds.filter { it.descriptor.id in rules }
                for (feed in watched.keys.toList()) if (feed !in feeds) {
                    watched.remove(feed)
                    feed.watchQuotes(emptySet())
                }
                for (feed in jobs.keys.toList()) if (feed !in feeds || feed.descriptor.id !in rules) {
                    jobs.remove(feed)?.cancel()
                    state.value.rules.filter { it.feed == feed.descriptor.id }.forEach {
                        val now = clock()
                        if (!it.active(now)) reset(it.id)
                        else if (inWindow(it, now)) availability(it.id, "行情已断开")
                    }
                }
                for (feed in feeds) {
                    val request = rules[feed.descriptor.id]
                    val alerts = request?.symbols.orEmpty()
                    val visible = bars?.takeIf { it.feed === feed }
                    val required = (visible?.series.orEmpty() + request?.series.orEmpty()).distinct()
                    // A real chart or an alert on the same key always keeps its ordinary subscription.
                    val pine = visible?.pine.orEmpty() - request?.series.orEmpty()
                    val next = SeriesDemand(feed, required, visible?.extended.orEmpty(), visible?.contract, pine, request?.series.orEmpty())
                    if ((visible != null || required.isNotEmpty() || feed in series) && series[feed] != next) {
                        if (feed is TradovateBroker) feed.watchIntraday(required, next.extended, pine, next.nativeAlerts)
                        else feed.watchAllWithExtendedHistory(required, next.extended)
                        series[feed] = next
                    }
                    val normal = chart?.takeIf { it.feed === feed }?.symbols.orEmpty() + alerts
                    val symbols = copy[feed.descriptor.id]?.let { normal + it } ?: normal
                    if (watched[feed].orEmpty() != symbols) {
                        feed.watchQuotes(symbols)
                        watched[feed] = symbols
                    }
                    if (alerts.isNotEmpty() && feed !in jobs) jobs[feed] = launch {
                        // Price alerts never wait for script evaluation. Each rule has one sequential consumer.
                        launch { monitorFeed(feed, indicators = false) }
                        launch { monitorFeed(feed, indicators = true) }
                    }
                }
            }
        } finally {
            series.keys.forEach { it.watchAllWithExtendedHistory(emptyList(), emptySet()) }
            watched.keys.forEach { it.watchQuotes(emptySet()) }
            http?.close()
            http = null
            activeFeeds = emptyList()
            for (queue in queues.values) while (queue.tryReceive().isSuccess) { /* discard this run's unsent work */ }
            withContext(NonCancellable) { update { it.interruptPending() } }
            monitorNotice.value = null
            watchdog.clear()
            openWindows.clear()
            cursors.clear()
            pineFrames.value = emptyMap()
            status.value = emptyMap()
            health.value = emptyMap()
        }
    }
}
