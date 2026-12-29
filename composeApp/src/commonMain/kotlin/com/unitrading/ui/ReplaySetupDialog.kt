package com.unitrading.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.UiLanguage
import com.unitrading.app.ReplayHistoryCache
import com.unitrading.app.ReplayHistoryCounts
import com.unitrading.app.ReplayHistoryPage
import com.unitrading.app.ReplayHistorySegmentFailure
import com.unitrading.app.hasReplayProduct
import com.unitrading.app.plus
import com.unitrading.app.replayArchiveProduct
import com.unitrading.app.replayArchiveProducts
import com.unitrading.app.replayChartPeriodAvailable
import com.unitrading.broker.*
import com.unitrading.chart.parseChartTime
import com.unitrading.chart.ReplayRiskConfig
import com.unitrading.chart.ReplaySession
import com.unitrading.chart.ReplayDrawdown
import com.unitrading.chart.ReplayDailyLoss
import com.unitrading.chart.defaultReplayRiskConfig
import com.unitrading.chart.parseReplayCutoff
import com.unitrading.chart.replayCutoffText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant

internal data class ReplayDateRange(val start: Long, val end: Long, val dailyStart: Long, val dailyEnd: Long) {
    fun forFrame(frame: Timeframe): Pair<Long, Long> = if (frame.isDaily) dailyStart to dailyEnd else start to end
}

internal fun replayDateRange(start: String, end: String, zone: ChartTimeZone, startMinute: Int = 0): ReplayDateRange? = runCatching {
    val first = LocalDate.parse(start.trim())
    val last = LocalDate.parse(end.trim())
    require(first <= last && startMinute in 0 until 24 * 60)
    val after = last.plus(1, DateTimeUnit.DAY)
    fun at(date: LocalDate, id: String) = requireNotNull(parseChartTime("$date 00:00", id))
    val firstMinute = requireNotNull(parseChartTime("$first ${replayCutoffText(startMinute)}", zone.zoneId))
    ReplayDateRange(firstMinute, at(after, zone.zoneId), at(first, "UTC"), at(after, "UTC"))
}.getOrNull()

internal fun replayHistoryStart(start: LocalDate, zone: ChartTimeZone, firstMinute: Long): Long =
    maxOf(requireNotNull(parseChartTime("${start.minus(3, DateTimeUnit.MONTH)} 00:00", zone.zoneId)), firstMinute)

internal fun randomReplayDates(limit: ClosedRange<LocalDate>, random: Random = Random.Default): ClosedRange<LocalDate>? {
    val first = limit.start.toEpochDays()
    val last = limit.endInclusive.toEpochDays()
    if (first >= last) return null
    val one = random.nextLong(first, last + 1)
    val other = random.nextLong(first, last)
    val two = if (other >= one) other + 1 else other
    return LocalDate.fromEpochDays(minOf(one, two))..LocalDate.fromEpochDays(maxOf(one, two))
}

internal data class ReplayMinuteWindow(val bounds: CandleHistorySpan, val before: ReplayHistoryPage, val after: ReplayHistoryPage,
    val firstDaily: Long? = null, val session: ReplaySession? = null) {
    val candles = before.candles + after.candles
}

internal data class ReplayPrepared(val instruments: List<Instrument>, val range: ReplayDateRange, val zone: ChartTimeZone,
    val windows: Map<String, ReplayMinuteWindow>, val warnings: List<String>, val useCache: Boolean = true,
    val initialFrame: Timeframe = Timeframe.M1, val riskConfig: ReplayRiskConfig = defaultReplayRiskConfig())

@Composable
private fun ReplayMinuteHistorySummary(symbol: String, counts: ReplayHistoryCounts) {
    val requests = counts.requests
    val batches = if (requests == null) "" else " · ${requests.requests} 次请求 · 单次最多 ${requests.largestReply} 根"
    val archive = if (counts.fromArchive == 0) "" else " · 本地 KXZ ${counts.fromArchive} 根"
    Text("$symbol 1m · 本次载入 ${counts.total} 根$archive · 回放缓存 ${counts.fromCache} 根 · 券商返回 ${counts.fromBroker} 根$batches",
        modifier = Modifier.testTag("replay-minute-history-$symbol"), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Read the schedule and the first two minute pages for each selected product. */
@Composable
internal fun ReplaySetupDialog(broker: BrokerPlugin, cache: ReplayHistoryCache, instruments: List<Instrument>, initial: Instrument,
    zone: ChartTimeZone, referenceTime: Long, initialFrame: Timeframe,
    tablet: Boolean = false, cacheAvailable: Boolean = true,
    onGuideFinished: (() -> Unit)? = null,
    saveReplayTimeZone: suspend (ChartTimeZone) -> Boolean = { true },
    onDismiss: () -> Unit, onReady: (ReplayPrepared) -> Unit) {
    var replayZone by remember(zone) { mutableStateOf(zone) }
    val reference = remember(referenceTime) { referenceTime.takeIf { it > 0 } ?: Clock.System.now().toEpochMilliseconds() }
    val timeZone = remember(replayZone) { TimeZone.of(replayZone.zoneId) }
    val today = remember(reference, timeZone) { Instant.fromEpochMilliseconds(reference).toLocalDateTime(timeZone).date }
    var start by remember { mutableStateOf(today.minus(30, DateTimeUnit.DAY).toString()) }
    var end by remember { mutableStateOf(today.toString()) }
    var startMinute by remember { mutableIntStateOf(0) }
    val startTime = replayCutoffText(startMinute)
    val zoneLabelTime = remember(start, startTime, replayZone, reference) {
        parseChartTime("$start $startTime", replayZone.zoneId) ?: parseChartTime("$start 12:00", replayZone.zoneId) ?: reference
    }
    var initialText by remember { mutableStateOf("50000") }
    var customBalance by remember { mutableStateOf(false) }
    var drawdownText by remember { mutableStateOf("2000") }
    var dailyText by remember { mutableStateOf("1000") }
    var targetText by remember { mutableStateOf("3000") }
    var consistencyPercent by remember { mutableIntStateOf(0) }
    var drawdownMode by remember { mutableStateOf(ReplayDrawdown.EOD) }
    var dailyMode by remember { mutableStateOf(ReplayDailyLoss.SOFT) }
    var customSession by remember { mutableStateOf(false) }
    var sessionStart by remember { mutableStateOf("09:00") }
    var sessionEnd by remember { mutableStateOf("11:00") }
    var allowOvernight by remember { mutableStateOf(false) }
    var cutoffText by remember { mutableStateOf("15:59") }
    var assetsExpanded by remember { mutableStateOf(false) }
    var guideDismissed by remember { mutableStateOf(false) }
    fun accountConfig() = ReplayRiskConfig(
        parseFixed(initialText, 6) ?: error("请输入有效的初始资金"),
        parseFixed(drawdownText, 6) ?: error("请输入有效的最大总亏损"),
        parseFixed(targetText, 6) ?: error("请输入有效的盈利目标"), drawdownMode,
        allowOvernight, parseReplayCutoff(cutoffText) ?: error("请输入有效的平仓时间"),
        parseFixed(if (dailyMode == ReplayDailyLoss.NONE) drawdownText else dailyText, 6) ?: error("请输入有效的最大日亏损"), dailyMode, consistencyPercent)

    var calendarForStart by remember { mutableStateOf<Boolean?>(null) }
    var chooseStartTime by remember { mutableStateOf(false) }
    var chooseTimeZone by remember { mutableStateOf(false) }
    val resolving = remember(broker) { mutableStateMapOf<String, Unit>() }
    val selected = remember { mutableStateMapOf<String, Instrument>().also { if (initial.hasReplayProduct()) it[initial.symbol] = initial } }
    val selectedSymbols = selected.keys.toSet()
    var firstMinutes by remember(cache, selectedSymbols) { mutableStateOf<Map<String, Long?>?>(null) }
    LaunchedEffect(cache, selectedSymbols) {
        firstMinutes = selectedSymbols.associateWith { cache.firstMinute(it) }
    }
    val missingArchives = firstMinutes?.entries.orEmpty().filter { it.value == null }.map { it.key }.sorted()
    val earliestDate = firstMinutes?.values?.filterNotNull()?.maxOrNull()?.let {
        Instant.fromEpochMilliseconds(it).toLocalDateTime(timeZone).date
    }
    val dateLimit = earliestDate?.takeIf { it <= today && missingArchives.isEmpty() }?.rangeTo(today)
    LaunchedEffect(dateLimit) {
        if (dateLimit != null) {
            start = LocalDate.parse(start).coerceIn(dateLimit.start, dateLimit.endInclusive).toString()
            end = LocalDate.parse(end).coerceIn(dateLimit.start, dateLimit.endInclusive).toString()
        }
    }
    var error by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf<String?>(null) }
    var minuteCounts by remember { mutableStateOf(emptyMap<String, ReplayHistoryCounts>()) }
    var useCache by remember(broker, cacheAvailable) { mutableStateOf(cacheAvailable) }
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    val loading = progress != null
    val desktop = desktopReview && !tablet
    val fixedActions = desktop || tablet
    var expandedRules by remember { mutableStateOf(false) }
    fun finishGuide() {
        if (!guideDismissed) {
            guideDismissed = true
            onGuideFinished?.invoke()
        }
    }
    // The archive defines the choices, even before the broker has populated the watch list.
    // Keep the broker's own symbol and price scale for every selected series.
    fun toggleProduct(root: String) {
        if (loading || root in resolving) return
        error = null
        val previous = selected.keys.firstOrNull { replayArchiveProduct(it) == root }
        if (previous != null) {
            selected.remove(previous)
            return
        }
        fun find(list: List<Instrument>) = list.firstOrNull { it.hasReplayProduct() && replayArchiveProduct(it.symbol) == root }
        val known = find(broker.catalog.value.instruments) ?: find(instruments)
        if (known != null) {
            selected[known.symbol] = known
            return
        }
        resolving[root] = Unit
        scope.launch {
            try {
                broker.searchInstruments(root)
                val resolved = find(broker.catalog.value.instruments)
                if (resolved != null) selected[resolved.symbol] = resolved
                else error = "$root · 未找到可用的连续合约，请检查行情连接后重试"
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                error = "$root · 合约搜索失败"
            } finally {
                resolving.remove(root)
            }
        }
    }
    TabletLargeDialog({ if (!loading) onDismiss() }, DialogProperties(usePlatformDefaultWidth = false), tablet, width = 680.dp, height = 716.dp) {
        val safe = if (tablet) Modifier.padding(vertical = 8.dp) else Modifier
        Surface(safe.widthIn(max = if (tablet) 680.dp else 760.dp).fillMaxWidth(.94f).testTag("replay-setup"), shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface) {
            InterfaceGuideHost(onGuideFinished != null && !guideDismissed, replaySetupGuideSteps, "replay-setup-guide",
                ::finishGuide, visible = !loading && calendarForStart == null && !chooseStartTime && !chooseTimeZone) {
                val startActions: @Composable () -> Unit = {
                    Row(Modifier.fillMaxWidth().then(if (fixedActions) Modifier.padding(horizontal = 14.dp, vertical = 8.dp) else Modifier), horizontalArrangement = Arrangement.End) {
                        if (fixedActions && !loading) {
                            ModalHelpButton("02-01", "help-replay", "历史回放帮助")
                        }
                        fun cancel() { job?.cancel(); progress = null; onDismiss() }
                        val begin: () -> Unit = startReplay@{
                            if (progress != null) return@startReplay
                            val config = runCatching { accountConfig() }.onFailure { expandedRules = true; error = it.message }.getOrNull() ?: return@startReplay
                            val range = replayDateRange(start, end, replayZone, startMinute)
                            if (range == null) { error = "开始日期或时间无效，请检查日期顺序和所选时区的夏令时切换"; return@startReplay }
                            if (dateLimit == null) return@startReplay
                            val startDate = LocalDate.parse(start)
                            if (startDate !in dateLimit || LocalDate.parse(end) !in dateLimit) {
                                error = "请选择 ${dateLimit.start} 至 ${dateLimit.endInclusive} 的回放日期"
                                return@startReplay
                            }
                            val session = if (customSession) {
                                val a = parseReplayCutoff(sessionStart.trim())
                                val b = parseReplayCutoff(sessionEnd.trim())
                                if (a == null || b == null || a == b) {
                                    error = "请用 HH:mm 输入两个不同的时段时间"
                                    return@startReplay
                                }
                                ReplaySession(a, b, TimeZone.of(replayZone.zoneId))
                            } else null
                            val chosen = selected.values.toList()
                            val zoneForRun = replayZone
                            val archiveStarts = firstMinutes.orEmpty()
                            val frame = initialFrame.takeIf { chosen.all { spec -> replayChartPeriodAvailable(spec.symbol, it, true) } } ?: Timeframe.M1
                            error = null
                            minuteCounts = emptyMap()
                            progress = "正在准备历史数据…"
                            job = scope.launch {
                                try {
                                    val until = minOf(range.end, cache.minuteHistoryEnd())
                                    check(range.start < until) { "所选开始时间之后没有已收线的 1 分钟数据" }
                                    val windows = coroutineScope { chosen.map { instrument -> async {
                                        val symbol = instrument.symbol
                                        val first = requireNotNull(archiveStarts[symbol])
                                        val from = replayHistoryStart(startDate, zoneForRun, first)
                                        var received = ReplayHistoryCounts(0, 0, null)
                                        suspend fun page(startMs: Long, endMs: Long, backward: Boolean): ReplayHistoryPage {
                                            val loaded = try {
                                                cache.loadMinutePage(broker, symbol, startMs, endMs, backward, cacheAvailable, useCache) { done, total, _ ->
                                                    progress = if (total == 0) "正在读取本地历史 $symbol · 1m"
                                                        else "正在补充 $symbol · 1m · $done/$total 段"
                                                }
                                            } catch (failure: ReplayHistorySegmentFailure) {
                                                minuteCounts = minuteCounts + (symbol to (received + failure.counts))
                                                throw failure
                                            }
                                            received += loaded.counts
                                            minuteCounts = minuteCounts + (symbol to received)
                                            return loaded
                                        }
                                        val after = page(maxOf(range.start, first), until, backward = false)
                                        check(after.candles.isNotEmpty()) { "$symbol 在所选时段内没有已收线的 1 分钟数据" }
                                        val before = page(from, range.start, backward = true)
                                        symbol to ReplayMinuteWindow(CandleHistorySpan(first, until), before, after, cache.firstDaily(symbol), session)
                                    } }.awaitAll().toMap() }
                                    val warnings = windows.flatMap { (symbol, window) ->
                                        (window.before.warnings + window.after.warnings).map { "$symbol：$it" }
                                    }
                                    currentCoroutineContext().ensureActive()
                                    finishGuide()
                                    onReady(ReplayPrepared(chosen, range, zoneForRun, windows, warnings.distinct(), useCache, frame, config))
                                } catch (cancel: CancellationException) { throw cancel }
                                catch (failure: Exception) { error = failure.message ?: "历史数据读取失败" }
                                finally { progress = null }
                            }
                        }
                        val beginTag = Modifier.testTag("replay-begin")
                        val enabled = !loading && resolving.isEmpty() && dateLimit != null
                        val cancelLabel = if (loading) "取消加载" else "取消"
                        val beginLabel = if (loading) "正在加载…" else "开始回放"
                        if (fixedActions) DialogActions(Modifier.weight(1f)) {
                            DialogCancelButton(::cancel) { Text(cancelLabel) }
                            DialogActionButton(begin, beginTag, enabled) { Text(beginLabel) }
                        } else {
                            TextButton(::cancel) { Text(cancelLabel) }
                            Button(begin, beginTag, enabled = enabled, colors = brandButtonColors()) { Text(beginLabel) }
                        }
                    }
                }
                Column(Modifier.heightIn(max = if (tablet) 700.dp else 860.dp)) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        AppLogo(36.dp)
                        Column(Modifier.weight(1f)) {
                            Text("创建回放", style = MaterialTheme.typography.headlineSmall)
                            Text("设置模拟账户、连续合约和历史日期", style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text("账户资金", style = MaterialTheme.typography.titleSmall)
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("5000" to "5K", "10000" to "10K", "25000" to "25K", "50000" to "50K", "100000" to "100K", "250000" to "250K").forEach { (amount, label) ->
                            FilterChip(selected = !customBalance && initialText == amount, onClick = { initialText = amount; customBalance = false }, label = { Text(label) }, enabled = !loading)
                        }
                        FilterChip(selected = customBalance, onClick = { customBalance = true }, label = { Text("自定义") }, enabled = !loading)
                    }
                    if (customBalance) OutlinedTextField(initialText, { initialText = it }, label = { Text("自定义资金（美元）") }, singleLine = true, enabled = !loading, modifier = Modifier.fillMaxWidth().testTag("replay-initial-balance"))
                    Text("连续合约", style = MaterialTheme.typography.titleSmall)
                    Column(Modifier.fillMaxWidth().guideAnchor(GuideTarget.REPLAY_PRODUCTS, revealInScroll = true),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { assetsExpanded = !assetsExpanded }, enabled = !loading, modifier = Modifier.fillMaxWidth()
                            .testTag("replay-assets"),
                            shape = MaterialTheme.shapes.medium, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
                            val symbols = selected.keys.mapNotNull(::replayArchiveProduct)
                            val caption = when {
                                symbols.isEmpty() -> "选择连续合约"
                                LocalLanguage.current == UiLanguage.ENGLISH -> "Selected (${symbols.size}) · ${symbols.joinToString()}"
                                else -> "已选 ${symbols.size} 个：${symbols.joinToString("、")}"
                            }
                            Text(caption, Modifier.weight(1f), maxLines = 2)
                            Icon(if (assetsExpanded) AppIcons.ExpandLess else AppIcons.ExpandMore, contentDescription = if (assetsExpanded) "收起资产" else "展开资产")
                        }
                        if (assetsExpanded) Surface(Modifier.fillMaxWidth().testTag("replay-assets-panel"), shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainerLow, border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                            BoxWithConstraints(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                                val columns = if (maxWidth >= 320.dp) 4 else 2
                                Column {
                                    replayArchiveProducts.chunked(columns).forEach { row ->
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            row.forEach { root ->
                                                val picked = selectedSymbols.any { replayArchiveProduct(it) == root }
                                                FilterChip(selected = picked, onClick = { toggleProduct(root) },
                                                    enabled = !loading && root !in resolving,
                                                    modifier = Modifier.weight(1f).testTag("replay-select-@$root"),
                                                    label = {
                                                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                                            Text(if (root in resolving) "$root…" else root, maxLines = 1)
                                                        }
                                                    })
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Column(Modifier.fillMaxWidth().guideAnchor(GuideTarget.REPLAY_DATES, revealInScroll = true),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("回放日期", style = MaterialTheme.typography.titleSmall)
                            TextButton(onClick = {
                                val dates = dateLimit?.let { randomReplayDates(it) } ?: return@TextButton
                                start = dates.start.toString()
                                end = dates.endInclusive.toString()
                                error = null
                                minuteCounts = emptyMap()
                            }, enabled = !loading && dateLimit != null && dateLimit.start < dateLimit.endInclusive,
                                modifier = Modifier.height(36.dp).testTag("replay-random-dates"),
                                contentPadding = PaddingValues(horizontal = 10.dp)) {
                                Icon(AppIcons.Sync, contentDescription = null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("随机开始")
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ReplayScheduleField(start, "开始日期", "replay-range-start", !loading && dateLimit != null, Modifier.weight(1f)) { calendarForStart = true }
                            ReplayScheduleField(end, "结束日期（含当天）", "replay-range-end", !loading && dateLimit != null, Modifier.weight(1f)) { calendarForStart = false }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ReplayScheduleField(startTime, "开始时间", "replay-start-time", !loading && dateLimit != null,
                                Modifier.weight(1f), AppIcons.History) { chooseStartTime = true }
                            ReplayScheduleField(replayZone.labelAt(zoneLabelTime), "回放时区", "replay-setup-timezone", !loading,
                                Modifier.weight(1f), AppIcons.ExpandMore) { chooseTimeZone = true }
                        }
                        ReplayOptionCard("自定义时段", "RTH 使用自定义时段，时段外自动快进并继续撮合和风控", customSession,
                            !loading, "replay-session", { customSession = it }, Modifier.fillMaxWidth())
                        if (customSession) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(sessionStart, { sessionStart = it }, label = { Text("时段开始 HH:mm") },
                                    singleLine = true, enabled = !loading, modifier = Modifier.weight(1f).testTag("replay-session-start"))
                                OutlinedTextField(sessionEnd, { sessionEnd = it }, label = { Text("时段结束 HH:mm") },
                                    singleLine = true, enabled = !loading, modifier = Modifier.weight(1f).testTag("replay-session-end"))
                            }
                            Text("结束时间早于开始时间时跨午夜。回放中修改显示时区不会改变时段。", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    when {
                        missingArchives.isNotEmpty() -> Text(
                            if (LocalLanguage.current == UiLanguage.ENGLISH)
                                "Missing or unreadable 1m KXZ history for ${missingArchives.joinToString()}. Check replay-data."
                            else "${missingArchives.joinToString("、")} 的 1 分钟 KXZ 缺失或无法读取，请检查 replay-data。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        dateLimit != null && desktop -> ReviewNote(reviewText(
                            "可选日期  ${dateLimit.start} — ${dateLimit.endInclusive}   ·   载入后显示实际来源",
                            "Available dates  ${dateLimit.start} — ${dateLimit.endInclusive}   ·   Sources shown after loading"), TradingColors.Accent)
                        dateLimit != null -> Text("最早可选 ${dateLimit.start}",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        selectedSymbols.isNotEmpty() && firstMinutes == null -> Text("正在读取 KXZ 日期…", style = MaterialTheme.typography.bodySmall)
                        earliestDate != null -> Text("当前日期早于所选品种的 KXZ 历史。", color = MaterialTheme.colorScheme.error)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    if (desktop) {
                        Surface(onClick = { expandedRules = !expandedRules }, enabled = !loading,
                            modifier = Modifier.fillMaxWidth().testTag("replay-toggle-rules"),
                            shape = MaterialTheme.shapes.small, color = TradingColors.Raised) {
                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("考核规则（美元）", style = MaterialTheme.typography.titleSmall)
                                    Text(reviewText("盈利目标 $targetText  ·  最大总亏损 $drawdownText  ·  一致性 $consistencyPercent%",
                                        "Target $targetText  ·  Max loss $drawdownText  ·  Consistency $consistencyPercent%"),
                                        color = TradingColors.Muted, style = MaterialTheme.typography.bodySmall)
                                }
                                Icon(if (expandedRules) AppIcons.ExpandLess else AppIcons.ExpandMore,
                                    reviewText("考核规则","Evaluation rules"))
                            }
                        }
                    } else Text("考核规则（美元）", style = MaterialTheme.typography.titleSmall)
                    if (!desktop || expandedRules || onGuideFinished != null && !guideDismissed) {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        @Composable fun ConsistencyField(modifier: Modifier) {
                            var expanded by remember { mutableStateOf(false) }
                            Box(modifier) {
                                OutlinedTextField("$consistencyPercent%", {}, readOnly = true, label = { Text("一致性") }, singleLine = true, enabled = !loading,
                                    trailingIcon = { Icon(AppIcons.ExpandMore, null) }, modifier = Modifier.fillMaxWidth())
                                Box(Modifier.matchParentSize().testTag("replay-consistency").clickable(enabled = !loading) { expanded = true })
                                WorkspaceDropdown(expanded = expanded, onDismissRequest = { expanded = false }) {
                                    listOf(0, 20, 30, 40, 50).forEach { value ->
                                        WorkspaceMenuItem(text = { Text("$value%") }, checked = consistencyPercent == value, modifier = Modifier.testTag("replay-consistency-$value"),
                                            onClick = { consistencyPercent = value; expanded = false })
                                    }
                                }
                            }
                        }
                        if (maxWidth >= 560.dp) Row(Modifier.fillMaxWidth().testTag("replay-risk-row"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(targetText, { targetText = it }, label = { Text("盈利目标", maxLines = 1) }, singleLine = true, enabled = !loading, modifier = Modifier.weight(1f).testTag("replay-target-amount"))
                            OutlinedTextField(if (dailyMode == ReplayDailyLoss.NONE) drawdownText else dailyText, { dailyText = it }, label = { Text("最大日亏损", maxLines = 1) }, singleLine = true, enabled = !loading && dailyMode != ReplayDailyLoss.NONE, modifier = Modifier.weight(1f).testTag("replay-daily-loss"))
                            OutlinedTextField(drawdownText, { drawdownText = it }, label = { Text("最大总亏损", maxLines = 1) }, singleLine = true, enabled = !loading, modifier = Modifier.weight(1f).testTag("replay-total-loss"))
                            ConsistencyField(Modifier.weight(1f))
                        } else Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(targetText, { targetText = it }, label = { Text("盈利目标") }, singleLine = true, enabled = !loading, modifier = Modifier.fillMaxWidth().testTag("replay-target-amount"))
                            OutlinedTextField(if (dailyMode == ReplayDailyLoss.NONE) drawdownText else dailyText, { dailyText = it }, label = { Text("最大日亏损") }, singleLine = true, enabled = !loading && dailyMode != ReplayDailyLoss.NONE, modifier = Modifier.fillMaxWidth().testTag("replay-daily-loss"))
                            OutlinedTextField(drawdownText, { drawdownText = it }, label = { Text("最大总亏损") }, singleLine = true, enabled = !loading, modifier = Modifier.fillMaxWidth().testTag("replay-total-loss"))
                            ConsistencyField(Modifier.fillMaxWidth())
                        }
                    }
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("replay-rule-row"),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("日亏损规则", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                        FilterChip(selected = dailyMode == ReplayDailyLoss.SOFT, onClick = { dailyMode = ReplayDailyLoss.SOFT }, label = { Text("软止损") }, enabled = !loading, modifier = Modifier.testTag("replay-daily-soft"))
                        FilterChip(selected = dailyMode == ReplayDailyLoss.HARD, onClick = { dailyMode = ReplayDailyLoss.HARD }, label = { Text("硬止损") }, enabled = !loading, modifier = Modifier.testTag("replay-daily-hard"))
                        FilterChip(selected = dailyMode == ReplayDailyLoss.NONE, onClick = { dailyMode = ReplayDailyLoss.NONE }, label = { Text("无止损") }, enabled = !loading, modifier = Modifier.testTag("replay-daily-none"))
                        VerticalDivider(Modifier.height(24.dp).padding(horizontal = 2.dp))
                        Text("回撤类型", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                        ReplayDrawdown.entries.forEach { mode -> FilterChip(selected = drawdownMode == mode, onClick = { drawdownMode = mode }, enabled = !loading,
                            modifier = Modifier.testTag("replay-drawdown-${mode.name}"),
                            label = { Text(when(mode) { ReplayDrawdown.STATIC -> "静态"; ReplayDrawdown.EOD -> "日终追踪"; ReplayDrawdown.TDD -> "浮动追踪" }) }) }
                    }
                    }
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        @Composable fun OvernightOption(modifier: Modifier) {
                            ReplayOptionCard("允许持仓过夜", if (allowOvernight) "可以跨交易日持仓" else "截止时间自动平仓并撤单", allowOvernight,
                                enabled = !loading, tag = "replay-overnight-allow", onCheckedChange = { allowOvernight = it }, modifier = modifier)
                        }
                        @Composable fun CacheOption(modifier: Modifier) {
                            ReplayOptionCard("优先读取回放缓存", "本地历史包优先，缺失区间可复用券商补齐缓存", useCache,
                                enabled = !loading, tag = "replay-use-cache", onCheckedChange = { useCache = it }, modifier = modifier)
                        }
                        if (maxWidth >= 540.dp) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OvernightOption(Modifier.weight(1f))
                            if (cacheAvailable) CacheOption(Modifier.weight(1f))
                        } else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OvernightOption(Modifier.fillMaxWidth())
                            if (cacheAvailable) CacheOption(Modifier.fillMaxWidth())
                        }
                    }
                    if (!allowOvernight) OutlinedTextField(cutoffText, { cutoffText = it }, label = { Text("每日平仓时间（芝加哥）") }, singleLine = true, enabled = !loading, modifier = Modifier.fillMaxWidth().testTag("replay-overnight-cutoff"))
                    progress?.let { Text(it, Modifier.testTag("replay-load-progress"), color = MaterialTheme.colorScheme.primary) }
                    minuteCounts.forEach { (symbol, counts) -> ReplayMinuteHistorySummary(symbol, counts) }
                    error?.let { Text(it, Modifier.testTag("replay-load-error"), color = MaterialTheme.colorScheme.error) }
                    if (!fixedActions) startActions()
                }
                    if (tablet) DividerLine()
                    if (fixedActions) startActions()

                }
            }
        }
    }
    calendarForStart?.let { isStart ->
        if (dateLimit == null) return@let
        val calendarLimit = if (isStart) dateLimit.start..LocalDate.parse(end).coerceIn(dateLimit.start, dateLimit.endInclusive)
            else LocalDate.parse(start).coerceIn(dateLimit.start, dateLimit.endInclusive)..dateLimit.endInclusive
        ReplayCalendarDialog(if (isStart) start else end, dateLimit = calendarLimit, onDismiss = { calendarForStart = null }) { date ->
            if (isStart) start = date else end = date
            calendarForStart = null
            error = null
        }
    }
    if (chooseStartTime) ReplayStartTimeDialog(startMinute, onDismiss = { chooseStartTime = false }) {
        startMinute = it
        error = null
        chooseStartTime = false
    }
    if (chooseTimeZone) ChartTimeZoneDialog("回放时区", replayZone, zoneLabelTime, "replay-timezone",
        onDismiss = { chooseTimeZone = false }) { next ->
        saveReplayTimeZone(next).also { saved ->
            if (saved) {
                replayZone = next
                error = null
            }
        }
    }
}

@Composable
private fun ReplayOptionCard(title: String, detail: String, checked: Boolean, enabled: Boolean, tag: String,
    onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 76.dp).padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.labelLarge)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            CompactSwitch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled, modifier = Modifier.testTag(tag))
        }
    }
}

@Composable
private fun ReplayScheduleField(value: String, label: String, tag: String, enabled: Boolean, modifier: Modifier = Modifier,
    icon: ImageVector = AppIcons.Calendar, open: () -> Unit) {
    Box(modifier) {
        OutlinedTextField(LocalLanguage.current.render(value), {}, readOnly = true, enabled = enabled, label = { Text(label) }, singleLine = true,
            trailingIcon = { Icon(icon, null, Modifier.size(20.dp)) }, modifier = Modifier.fillMaxWidth().testTag("$tag-value"))
        Box(Modifier.matchParentSize().testTag(tag).clickable(enabled = enabled, onClick = open))
    }
}

@Composable
private fun ReplayStartTimeDialog(startMinute: Int, onDismiss: () -> Unit, onSelect: (Int) -> Unit) {
    val value = replayCutoffText(startMinute)
    var hour by remember { mutableStateOf(value.substringBefore(':')) }
    var minute by remember { mutableStateOf(value.substringAfter(':')) }
    val h = hour.toIntOrNull()?.takeIf { it in 0..23 }
    val m = minute.toIntOrNull()?.takeIf { it in 0..59 }
    ReplayPrompt(onDismissRequest = onDismiss, title = { Text("开始时间") }, text = {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(hour, { hour = it.filter(Char::isDigit).take(2) }, label = { Text("小时") },
                modifier = Modifier.weight(1f).testTag("replay-start-hour"), singleLine = true,
                isError = hour.isNotEmpty() && h == null, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            Text(":", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(minute, { minute = it.filter(Char::isDigit).take(2) }, label = { Text("分钟") },
                modifier = Modifier.weight(1f).testTag("replay-start-minute"), singleLine = true,
                isError = minute.isNotEmpty() && m == null, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        }
    }, confirmButton = {
        fun applyTime() { if (h != null && m != null) onSelect(h * 60 + m) }
        val tag = Modifier.testTag("replay-start-time-apply")
        if (workspaceDialogs) DialogActionButton(::applyTime, tag, enabled = h != null && m != null) { Text("确定") }
        else Button(::applyTime, tag, enabled = h != null && m != null) { Text("确定") }
    }, dismissButton = { ReplayCancel(onDismiss) { Text("取消") } })
}

@Composable
internal fun ReplayCalendarDialog(value: String, dateLimit: ClosedRange<LocalDate>? = null, onDismiss: () -> Unit, title: String = "选择日期", onSelect: (String) -> Unit) {
    fun firstOfMonth(date: LocalDate) = LocalDate(date.year, date.month, 1)
    val selected = remember(value, dateLimit) {
        val date = LocalDate.parse(value)
        if (dateLimit == null) date else date.coerceIn(dateLimit.start, dateLimit.endInclusive)
    }
    var month by remember(selected) { mutableStateOf(firstOfMonth(selected)) }
    val firstMonth = dateLimit?.start?.let(::firstOfMonth)
    val lastMonth = dateLimit?.endInclusive?.let(::firstOfMonth)
    ReplayPrompt(onDismissRequest = onDismiss, title = { Text(title) }, text = {
        Column(Modifier.widthIn(min = 280.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { month = month.minus(1, DateTimeUnit.YEAR) }, modifier = Modifier.testTag("replay-calendar-prev-year"),
                    enabled = firstMonth == null || month.minus(1, DateTimeUnit.YEAR) >= firstMonth) { Text("«") }
                IconButton(onClick = { month = month.minus(1, DateTimeUnit.MONTH) }, modifier = Modifier.testTag("replay-calendar-prev-month"),
                    enabled = firstMonth == null || month > firstMonth) { Icon(AppIcons.ChevronLeft, "上个月") }
                Text(if (LocalLanguage.current == UiLanguage.ENGLISH) month.toString().take(7) else "${month.year}年${month.month.ordinal + 1}月", style = MaterialTheme.typography.titleSmall)
                IconButton(onClick = { month = month.plus(1, DateTimeUnit.MONTH) }, modifier = Modifier.testTag("replay-calendar-next-month"),
                    enabled = lastMonth == null || month < lastMonth) { Icon(AppIcons.ChevronRight, "下个月") }
                IconButton(onClick = { month = month.plus(1, DateTimeUnit.YEAR) }, modifier = Modifier.testTag("replay-calendar-next-year"),
                    enabled = lastMonth == null || month.plus(1, DateTimeUnit.YEAR) <= lastMonth) { Text("»") }
            }
            Row(Modifier.fillMaxWidth()) { listOf("一", "二", "三", "四", "五", "六", "日").forEach { day ->
                Box(Modifier.weight(1f).height(32.dp), contentAlignment = Alignment.Center) { Text(day, style = MaterialTheme.typography.labelSmall) }
            } }
            val first = month.minus(month.dayOfWeek.ordinal, DateTimeUnit.DAY)
            repeat(6) { week -> Row(Modifier.fillMaxWidth()) { repeat(7) { day ->
                val date = first.plus(week * 7 + day, DateTimeUnit.DAY)
                Box(Modifier.weight(1f).height(40.dp), contentAlignment = Alignment.Center) {
                    if (date.month == month.month) TextButton(onClick = { onSelect(date.toString()) },
                        enabled = dateLimit == null || date in dateLimit,
                        modifier = Modifier.size(40.dp).testTag("replay-calendar-$date"), contentPadding = PaddingValues(0.dp),
                        colors = ButtonDefaults.textButtonColors(containerColor = if (date == selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)) {
                        Text(date.day.toString())
                    }
                }
            } } }
        }
    }, confirmButton = { ReplayCancel(onClick = onDismiss) { Text("取消") } })
}
