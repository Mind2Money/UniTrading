package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.unitrading.broker.*
import com.unitrading.app.MarketWatchPreferences
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.chartSourceId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.datetime.LocalDate
import androidx.compose.runtime.saveable.rememberSaveable

@Composable
internal fun MarketWatch(
    plugin: BrokerPlugin, market: MarketSnapshot, account: AccountSnapshot,
    selected: String, onSymbol: (String) -> Unit, modifier: Modifier = Modifier,
    preferences: MarketWatchPreferences = remember { MarketWatchPreferences(MemorySnapshotStore()) },
    subtitle: String? = null,
    panel: Boolean = false,
    /** Folds the desktop market panel; its button closes the title row's actions. */
    onClose: (() -> Unit)? = null,
    barActions: @Composable RowScope.() -> Unit = {},
) {
    val language = LocalLanguage.current
    val colors = TradingColors
    val type = MaterialTheme.typography
    val catalog by plugin.catalog.collectAsState()
    val lists by preferences.lists.collectAsState()
    val saveError by preferences.error.collectAsState()
    val broker = plugin.chartSourceId
    var adding by remember(plugin) { mutableStateOf(false) }
    var editing by remember(plugin) { mutableStateOf(false) }
    var query by remember(plugin) { mutableStateOf("") }
    var category by remember(plugin) { mutableStateOf<String?>(null) }
    var searching by remember(plugin) { mutableStateOf(false) }
    var searchError by remember(plugin) { mutableStateOf<String?>(null) }
    var retry by remember(plugin) { mutableIntStateOf(0) }
    var refreshing by remember(plugin) { mutableStateOf(false) }
    var refreshError by remember(plugin) { mutableStateOf<String?>(null) }
    val binding = plugin.continuousContractBinding
    var bindingSymbol by remember(plugin) { mutableStateOf<String?>(null) }
    val refreshScope = rememberCoroutineScope()
    val remote = plugin.descriptor.environment != BrokerEnvironment.LOCAL_DEMO
    var clockMs by remember(plugin) { mutableLongStateOf(Clock.System.now().toEpochMilliseconds()) }
    val connectedAt = remember(plugin, market.connected) { Clock.System.now().toEpochMilliseconds() }
    LaunchedEffect(plugin, remote) {
        if (remote) while (true) { clockMs = Clock.System.now().toEpochMilliseconds(); delay(1_000) }
    }
    val statusNow = if (remote) clockMs else market.simulatedTimeMs.takeIf { it > 0 } ?: market.quotes.values.maxOfOrNull { it.timeMs } ?: clockMs
    val symbols = lists[broker].orEmpty()
    val activity = remember(account) { marketActivities(account) }
    val quotes = rememberLazyListState()
    val desktopWatch = desktopReview && panel
    var dense by rememberSaveable(broker) { mutableStateOf(false) }
    var grouped by rememberSaveable(broker) { mutableStateOf(false) }
    val index = remember(catalog.instruments) { catalog.instruments.associateBy { it.symbol } }
    val sections = remember(symbols, grouped, desktopWatch, index) {
        if (desktopWatch && grouped) symbols.groupBy { key ->
            val row = index[key]
            if (row?.isContinuous == true) "连续合约" else row?.category?.ifBlank { "其他" } ?: "其他"
        } else mapOf("" to symbols)
    }
    val today = remember(statusNow / 86_400_000L) {
        Instant.fromEpochMilliseconds(statusNow).toLocalDateTime(TimeZone.UTC).date
    }
    LaunchedEffect(preferences, broker, catalog.instruments.isEmpty()) {
        preferences.initialize(broker, catalog.instruments, selected)
    }
    LaunchedEffect(plugin, adding, query, market.connected, retry) {
        searching = false
        searchError = null
        if (adding && remote && query.isNotBlank() && market.connected) {
            searching = true
            try {
                delay(350)
                withTimeout(20_000) { plugin.searchInstruments(query) }
            } catch (_: TimeoutCancellationException) { searchError = "搜索超时，请重试" }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { searchError = "搜索失败，请检查连接与授权" }
            finally { searching = false }
        }
    }
    fun update(value: List<String>) = preferences.update(broker, value)
    fun group(instrument: Instrument) = if (instrument.isContinuous) "连续合约" else instrument.category
    val results = marketSearchResults(catalog.instruments, query)
        .filter { query.isNotBlank() || category == null || group(it) == category }
    // A category steps back to the category list; everything else leaves the add page.
    fun stepBack() { if (category != null && query.isBlank()) category = null else { adding = false; query = ""; category = null } }
    NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None), isBackEnabled = adding || editing,
        onBackCompleted = { if (adding) stepBack() else editing = false })
    Column(modifier.background(colors.Surface).testTag("market-watch")) {
        val close: @Composable RowScope.() -> Unit = {
            onClose?.let { ActionIcon(AppIcons.Close, "收起行情面板", "desktop-market-minimize", tint = MaterialTheme.colorScheme.onSurfaceVariant, onClick = it) }
        }
        if (adding) PageTopBar(if (query.isBlank()) category ?: "添加交易品种" else "添加交易品种", onBack = ::stepBack, backTag = "market-back",
            modifier = Modifier.guideAnchor(GuideTarget.MARKET), panel = panel,
            actions = close)
        else PageTopBar(if (editing) "编辑自选" else "行情", subtitle.takeUnless { editing },
            modifier = Modifier.guideAnchor(GuideTarget.MARKET), panel = panel, actions = {
            barActions()
            if (editing) IconButton({ editing = false }, Modifier.testTag("market-edit-done")) {
                Icon(AppIcons.Check, "完成编辑")
            }
            else {
                if (panel) HelpShortcut("03-06", "help-watchlist", 34.dp, "查看合约换月帮助")
                ActionIcon(AppIcons.Sync, "更新连续合约", "market-refresh", enabled = market.connected && !refreshing) {
                    refreshScope.launch {
                        refreshing = true; refreshError = null
                        try { plugin.refreshContinuousQuotes(symbols.toSet()) }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { refreshError = "更新连续合约失败，请检查行情连接" }
                        finally { refreshing = false }
                    }
                }
                ActionIcon(AppIcons.Add, "添加交易品种", "market-add") { adding = true }
                IconButton({ editing = true }, Modifier.testTag("market-edit")) {
                    Icon(AppIcons.Edit, "编辑自选")
                }
            }
            close()
        })
        if (adding) {
            OutlinedTextField(query, { query = it.take(32) }, Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp).testTag("symbol-search"),
                singleLine = true, placeholder = { Text("搜索：ES / @ES / ES1!", maxLines = 1) }, shape = MaterialTheme.shapes.extraLarge,
                leadingIcon = { Icon(AppIcons.Search, contentDescription = null) },
                trailingIcon = { if (query.isNotEmpty()) ActionIcon(AppIcons.Close, "清空搜索", "market-clear-search") { query = "" } })
            if (searching) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("market-search-progress"))
            if (!market.connected && remote) Text("连接已断开 · 仅显示已加载品种", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = colors.Muted, style = type.bodySmall)
            searchError?.let { message ->
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(message, Modifier.weight(1f), color = colors.Loss, style = type.bodySmall)
                    TextButton({ retry++ }) { Text("重试") }
                }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("market-symbol-browser")) {
                if (query.isBlank() && category == null) {
                    val groups = (listOf("连续合约") + catalog.instruments.map(::group)).distinct()
                    items(groups) { name ->
                        val members = catalog.instruments.filter { group(it) == name }
                        ListItem(headlineContent = { Text(name) }, leadingContent = { Icon(AppIcons.Folder, contentDescription = null) },
                            trailingContent = {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("${members.count { it.symbol in symbols }}/${members.size}", style = type.labelMedium)
                                    Icon(AppIcons.ChevronRight, contentDescription = null)
                                }
                            },
                            modifier = Modifier.clickable { category = name }.testTag("market-category-$name"),
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent))
                    }
                } else {
                    if (results.isEmpty()) item {
                        EmptyState(if (searching) "正在查找合约…" else "未找到品种", "输入代码搜索服务器。", icon = AppIcons.Search)
                    }
                    items(results, key = { it.symbol }) { instrument ->
                        val included = instrument.symbol in symbols
                        val status = marketSessionState(instrument, market.quotes[instrument.priceSymbol], market.connected, statusNow,
                            if (remote) connectedAt else statusNow, market.sessionCalendar)
                        ListItem(headlineContent = { androidx.compose.material3.Text(instrument.symbol, style = type.titleSmall) },
                            supportingContent = {
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Text(instrument.name, modifier = Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        StatusDot(if (status == MarketSessionState.OPEN) colors.Profit else colors.Muted,
                                            Modifier.semantics { contentDescription = language.render("市场状态：${status.label}") }, size = 6.dp)
                                    }
                                    if (instrument.isContinuous) Text(watchSubtitle(instrument), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            },
                            trailingContent = {
                                ActionIcon(if (included) AppIcons.CheckCircle else AppIcons.AddCircle, if (included) "已添加 ${instrument.symbol}" else "添加 ${instrument.symbol}",
                                    "market-add-${instrument.symbol}", tint = colors.Accent) { if (!included) update(symbols + instrument.symbol) }
                            },
                            modifier = Modifier.testTag("search-${instrument.symbol}"), colors = ListItemDefaults.colors(containerColor = Color.Transparent))
                    }
                }
            }
        } else if (editing && symbols.isNotEmpty()) {
            WatchListEditor(symbols, { update(it) }, Modifier.weight(1f).fillMaxWidth().testTag("market-quotes"), quotes.firstVisibleItemIndex)
        } else {
            if (!editing && symbols.isNotEmpty()) {
                if (desktopWatch) Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    val labels = listOf(reviewText("详细", "Detail"), reviewText("紧凑", "Compact"))
                    Row(Modifier.weight(1f).background(colors.Raised, MaterialTheme.shapes.small).padding(2.dp)) {
                        labels.forEachIndexed { i, label ->
                            val active = dense == (i == 1)
                            TextButton({ dense = i == 1 }, Modifier.weight(1f).height(30.dp)
                                .testTag("watch-mode-$i").semantics { this.selected = active },
                                shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(0.dp),
                                colors = ButtonDefaults.textButtonColors(containerColor = if (active) colors.Surface else Color.Transparent)) {
                                Text(label, color = if (active) colors.Accent else colors.Muted, style = type.labelMedium, maxLines = 1)
                            }
                        }
                    }
                    TextButton({ grouped = !grouped }, Modifier.height(34.dp).testTag("watch-group")
                        .semantics { this.selected = grouped }, contentPadding = PaddingValues(horizontal = 5.dp)) {
                        if (grouped) Icon(AppIcons.Check, null, Modifier.size(15.dp))
                        Text(reviewText("按类别", "Group"), color = if (grouped) colors.Accent else colors.Muted,
                            style = type.labelMedium)
                    }
                }
                QuoteListHeader()
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("market-quotes"), quotes) {
                if (symbols.isEmpty()) item {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        EmptyState("暂无自选品种", "添加品种后在这里查看实时买卖价。", icon = AppIcons.TrendingUp)
                        TextButton({ adding = true }) { Text("添加交易品种") }
                    }
                }
                sections.forEach { (section, rows) ->
                    if (section.isNotEmpty()) item {
                        Text("$section · ${rows.size}", Modifier.fillMaxWidth().background(colors.Raised)
                            .padding(horizontal = 14.dp, vertical = 5.dp), color = colors.Muted, style = type.labelMedium)
                    }
                    items(rows, key = { it }) { symbol ->
                        val instrument = index[symbol]
                        if (instrument != null) {
                            // An unconfirmed continuous row keeps its last confirmed contract's prices; orders still wait.
                            key(plugin, instrument.priceSymbol, account.accountId) {
                                val quote = market.quotes[instrument.priceSymbol]
                                val status = marketSessionState(instrument, quote, market.connected, statusNow, if (remote) connectedAt else statusNow, market.sessionCalendar)
                                MarketQuoteRow(instrument, quote,
                                    activity[instrument.priceSymbol] ?: MarketActivity(), symbol == selected,
                                    connected = market.connected, sessionState = status, onClick = { onSymbol(symbol) },
                                    compact = desktopWatch && dense,
                                    expiry = if (desktopWatch) watchExpiry(instrument, index, today) else null,
                                    showMonthDetails = plugin is com.unitrading.tradovate.TradovateBroker,
                                    onBind = if (instrument.isContinuous && binding != null) ({ bindingSymbol = symbol }) else null)
                            }
                        } else Text("$symbol · 等待合约加载", Modifier.padding(horizontal = 16.dp, vertical = 12.dp), color = colors.Muted, style = type.bodySmall)
                    }
                }
            }
        }
        refreshError?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = colors.Loss, style = type.bodySmall) }
        saveError?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = colors.Loss, style = type.bodySmall) }
    }
    bindingSymbol?.let { symbol ->
        if (binding != null) ContinuousContractBindingDialog(
            binding, symbol, catalog.instruments.firstOrNull { it.symbol == symbol }?.executionSymbol,
            onDismiss = { bindingSymbol = null },
        )
    }
}

/** Only a broker-supplied expiry for the actual contract can trigger a reminder. No month inference. */
internal fun watchExpiry(instrument: Instrument, catalog: Map<String, Instrument>, today: LocalDate): LocalDate? {
    val dated = if (instrument.isContinuous) instrument.executionSymbol?.let(catalog::get) else instrument
    return dated?.futures?.expirationDate?.takeIf { it.toEpochDays() - today.toEpochDays() <= 7 }
}

/** Column captions, once for the whole list. */
@Composable
private fun QuoteListHeader() {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val style = MaterialTheme.typography.labelSmall
        val color = TradingColors.Muted
        Text("品种", Modifier.weight(QuoteSymbolWeight), color = color, style = style, maxLines = 1)
        Text("Bid 卖出", Modifier.weight(QuotePriceWeight), color = color, style = style, textAlign = TextAlign.End, maxLines = 1)
        Text("Ask 买入", Modifier.weight(QuotePriceWeight), color = color, style = style, textAlign = TextAlign.End, maxLines = 1)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

private const val QuoteSymbolWeight = .36f
private const val QuotePriceWeight = .32f

/** Continuous rows name the dated contract behind their prices and mark it until the volume check confirms it. */
internal fun watchSubtitle(instrument: Instrument): String {
    if (!instrument.isContinuous) return instrument.name
    val contract = instrument.executionSymbol ?: instrument.quoteSymbol ?: return "连续 · ${instrument.executionLabel}"
    return "连续 · $contract" + when {
        instrument.tradeSymbolStatus == "手动绑定" -> " · 手动绑定"
        instrument.executionSymbol != null -> ""
        instrument.tradeSymbolStatus?.startsWith("正在核实主力") == true -> " · 核实中"
        instrument.tradeSymbolStatus?.startsWith("收盘价匹配") == true -> ""
        else -> " · 待确认"
    }
}

/** Daily change uses the latest trade versus the settlement reference supplied by the broker. */
internal fun marketChangePercent(quote: Quote?): Pair<String, Int> {
    val trade = quote?.lastTrade ?: return "—" to 0
    val settlement = quote.settlement?.takeIf { it > 0 } ?: return "—" to 0
    val basisPoints = kotlin.math.round((trade.toDouble() / settlement.toDouble() - 1.0) * 10_000.0)
    if (!basisPoints.isFinite() || kotlin.math.abs(basisPoints) > 999_999_999.0) return "—" to 0
    val amount = basisPoints.toLong()
    val magnitude = kotlin.math.abs(amount)
    val sign = when { amount > 0 -> "+"; amount < 0 -> "−"; else -> "" }
    return "$sign${magnitude / 100}.${(magnitude % 100).toString().padStart(2, '0')}%" to amount.compareTo(0L)
}

private data class ActivityMarker(val label: String, val count: Int, val color: Color)

@Composable
internal fun MarketQuoteRow(
    instrument: Instrument, quote: Quote?, activity: MarketActivity, selected: Boolean,
    connected: Boolean = true, sessionState: MarketSessionState = if (!connected) MarketSessionState.DISCONNECTED else if (quote != null) MarketSessionState.OPEN else MarketSessionState.WAITING,
    onClick: () -> Unit, onBind: (() -> Unit)? = null,
    showMonthDetails: Boolean = false, compact: Boolean = false, expiry: LocalDate? = null,
) {
    val colors = TradingColors
    val markers = listOf(
        ActivityMarker("多", activity.longPositions, colors.UpText),
        ActivityMarker("空", activity.shortPositions, colors.DownText),
        ActivityMarker("挂", activity.entries, colors.Accent),
        ActivityMarker("SL", activity.stops, colors.Stop),
        ActivityMarker("TP", activity.targets, colors.Target),
        ActivityMarker("待", activity.unresolved, colors.Muted),
    ).filter { it.count > 0 }
    var previous by remember(instrument.priceSymbol, connected) { mutableStateOf<Quote?>(null) }
    var lastBidDirection by remember(instrument.priceSymbol, connected) { mutableIntStateOf(0) }
    var lastAskDirection by remember(instrument.priceSymbol, connected) { mutableIntStateOf(0) }
    val comparable = previous?.takeIf { quote != null && quote.timeMs >= it.timeMs }
    val bidDirection = if (quote == null) 0 else comparable?.let { quote.bid.compareTo(it.bid) }?.takeIf { it != 0 } ?: lastBidDirection
    val askDirection = if (quote == null) 0 else comparable?.let { quote.ask.compareTo(it.ask) }?.takeIf { it != 0 } ?: lastAskDirection
    SideEffect { previous = quote; lastBidDirection = bidDirection; lastAskDirection = askDirection }
    fun quoteColor(direction: Int) = when {
        !connected || quote == null || sessionState != MarketSessionState.OPEN -> colors.Muted
        direction > 0 -> colors.UpText
        direction < 0 -> colors.DownText
        else -> colors.Ink
    }
    val type = MaterialTheme.typography
    val language = LocalLanguage.current
    val (dailyChange, dailyDirection) = marketChangePercent(if (connected) quote else null)
    val latestBind by rememberUpdatedState(onBind)
    val contextClick = if (onBind == null) Modifier else Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed && event.changes.none { it.isConsumed }) {
                    event.changes.forEach { it.consume() }
                    latestBind?.invoke()
                }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("symbol-${instrument.symbol}")
        .background(if (selected) colors.Selection else Color.Transparent)
        .then(if (onBind != null && LocalGuideAnchors.current?.activeTarget == GuideTarget.CONTRACT_BINDING)
            Modifier.guideAnchor(GuideTarget.CONTRACT_BINDING) else Modifier)
        .then(contextClick)
        .combinedClickable(onClickLabel = language.render("打开 ${instrument.symbol} 图表"), onClick = onClick,
            onLongClickLabel = if (onBind != null) language.render("手动绑定到期合约") else null, onLongClick = onBind)
        .semantics { stateDescription = language.render(activity.description); this.selected = selected }) {
        val stacked = maxWidth < 280.dp || LocalDensity.current.fontScale > 1.15f
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = if (compact) 4.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val symbol: @Composable (Modifier) -> Unit = { m -> Column(m) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    androidx.compose.material3.Text(instrument.symbol, color = colors.Ink, style = type.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    StatusDot(if (sessionState == MarketSessionState.OPEN) colors.Profit else colors.Muted,
                        Modifier.testTag("market-session-${instrument.symbol}").semantics { contentDescription = language.render("市场状态：${sessionState.label}") }, size = 6.dp)
                }
                if (!compact || instrument.isContinuous) Text(watchSubtitle(instrument), color = colors.Muted, style = type.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("涨跌 $dailyChange", Modifier.testTag("market-change-${instrument.symbol}").semantics {
                    contentDescription = language.render("当日涨跌幅 $dailyChange，按最新成交与券商结算价计算")
                }, color = when { dailyDirection > 0 -> colors.UpText; dailyDirection < 0 -> colors.DownText; else -> colors.Muted },
                    style = type.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } }
            val isClosedReference = instrument.tradeSymbolStatus?.startsWith("收盘价匹配") == true
            val time = when {
                showMonthDetails && instrument.executionSymbol != null && sessionState == MarketSessionState.CLOSED -> null
                quote == null -> "等待报价"
                sessionState == MarketSessionState.OPEN && !isClosedReference -> quoteTime(quote.timeMs)
                else -> null
            }
            val spread = "点差 ${quoteSpread(quote, instrument)} tick"
            if (stacked) {
                symbol(Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QuotePrice("Bid 卖出", quote?.let { instrument.formatPrice(it.bid) }, quoteColor(bidDirection), time, Modifier.weight(1f), stacked = true)
                    QuotePrice("Ask 买入", quote?.let { instrument.formatPrice(it.ask) }, quoteColor(askDirection), spread, Modifier.weight(1f), stacked = true)
                }
            } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                symbol(Modifier.weight(QuoteSymbolWeight))
                QuotePrice("Bid 卖出", quote?.let { instrument.formatPrice(it.bid) }, quoteColor(bidDirection), time, Modifier.weight(QuotePriceWeight), stacked = false)
                QuotePrice("Ask 买入", quote?.let { instrument.formatPrice(it.ask) }, quoteColor(askDirection), spread, Modifier.weight(QuotePriceWeight), stacked = false)
            }
            if (expiry != null) Text(reviewText("${instrument.executionLabel} 到期 $expiry · 请核对换月", "${instrument.executionLabel} expiry $expiry · Check rollover"),
                Modifier.testTag("watch-expiry-${instrument.symbol}"), color = colors.Loss, style = type.labelSmall)
            if (showMonthDetails && instrument.isContinuous) {
                val status = instrument.tradeSymbolStatus.orEmpty()
                // Keep the routing status intact. Only the watch row omits this informational prefix.
                val retained = "日线核对未完成，保留当前月份"
                val detail = when {
                    instrument.executionSymbol != null && status == retained -> ""
                    instrument.executionSymbol != null && status.startsWith("$retained：") -> status.removePrefix("$retained：")
                    "订阅失败" in status || "权限不足" in status || "未完成" in status || "冷却" in status -> status
                    instrument.executionSymbol == null -> status.ifBlank { "月份尚未匹配" }
                    else -> ""
                }
                if (detail.isNotBlank()) Text(detail, Modifier.fillMaxWidth().testTag("market-month-${instrument.symbol}"),
                    color = colors.Muted, style = type.labelSmall)
            }
            if (markers.isNotEmpty()) FlowRow(Modifier.padding(top = 2.dp).testTag("market-markers-${instrument.symbol}"),
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                markers.forEach { StatusBadge("${it.label} ${it.count}", it.color) }
            }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
}

@Composable
private fun QuotePrice(label: String, price: String?, color: Color, detail: String?, modifier: Modifier, stacked: Boolean) {
    val language = LocalLanguage.current
    Column(modifier, horizontalAlignment = Alignment.End) {
        if (stacked) Text(label, color = TradingColors.Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val text = price ?: "—"
            // Reserve the full number even for long index prices and increased system font size.
            val size = minOf(if (stacked) 22f else 20f, maxWidth.value / (text.length * .62f * LocalDensity.current.fontScale)).coerceAtLeast(10f)
            androidx.compose.material3.Text(buildAnnotatedString {
                val split = if (price != null && '.' in text) (text.length - 2).coerceAtLeast(text.indexOf('.') + 1) else text.length
                withStyle(SpanStyle(fontSize = (size * .78f).sp)) { append(text.take(split)) }
                withStyle(SpanStyle(fontSize = size.sp)) { append(text.drop(split)) }
            }, Modifier.fillMaxWidth().semantics { contentDescription = language.render("$label ${price ?: "暂无报价"}") },
                color = color, style = MaterialTheme.typography.titleMedium.copy(fontSize = size.sp, lineHeight = (size + 4).sp), textAlign = TextAlign.End,
                maxLines = 1, softWrap = false)
        }
        if (detail != null) Text(detail, color = TradingColors.Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}
