package com.unitrading.ui

import com.unitrading.app.DesktopOrderMode
import com.unitrading.app.UiLanguage
import com.unitrading.app.AxisColors
import com.unitrading.app.UiFontSize
import com.unitrading.app.FloatingUnit
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.ui.state.ToggleableState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import com.unitrading.app.COPY_RISK_LOCK
import com.unitrading.app.AccountBrackets
import com.unitrading.app.AppUpdates
import com.unitrading.app.InterfaceGuide
import com.unitrading.app.CandleCacheProvider
import com.unitrading.app.CandleCacheSettings
import com.unitrading.app.ChartAppearance
import com.unitrading.app.ChartPreferencesController
import com.unitrading.app.chartWorkspaceId
import com.unitrading.app.ChartSession
import com.unitrading.app.OrderPanelLayout
import com.unitrading.app.ReplayHistoryCache
import com.unitrading.app.TradingPreferences
import com.unitrading.app.DesktopDensity
import com.unitrading.app.TradingRuntime
import com.unitrading.app.candleCacheProviderForBroker
import com.unitrading.app.chartFeed
import com.unitrading.broker.*
import com.unitrading.chart.indicatorLineEffect
import com.unitrading.chart.parseHexColor

private val LocalOptionHeight = staticCompositionLocalOf { 34.dp }

/** Only the available window height can resize this surface. Each page scrolls inside it. */
@Composable
internal fun SettingsDialogSurface(tablet: Boolean, windowHeight: Dp, content: @Composable () -> Unit) {
    val width = 836.dp
    val height = minOf(780.dp, windowHeight * .9f)
    // Use the host viewport once. Neither the selected category nor its intrinsic content
    // participates in the dialog's size. TabletLargeContent applies the 80% density once.
    TabletLargeContent(tablet, width = width, height = height) {
        Surface(Modifier.size(width, height).testTag("settings-window"),
            shape = RoundedCornerShape(14.dp), color = TradingColors.Surface,
            border = BorderStroke(1.dp, TradingColors.Border), content = content)
    }
}

/** Shared settings destination; account details are expanded only when switching accounts. */
@Composable
internal fun SettingsPage(
    runtime: TradingRuntime,
    plugin: BrokerPlugin,
    accountId: String,
    market: MarketSnapshot,
    busy: Boolean,
    onBroker: (String) -> Unit,
    onAccount: (String) -> Unit,
    onActivity: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onForgotten: () -> Unit,
    onSync: () -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
    onClose: (() -> Unit)? = null,
    navigation: SettingsNavigation = remember { SettingsNavigation() },
    onCommunityFeed: (() -> Unit)? = null,
    onConnectRithmic: (() -> Unit)? = null,
    onConnectHyperprop: (() -> Unit)? = null,
    onChooseHyperpropSource: (() -> Unit)? = null,
    barActions: @Composable RowScope.() -> Unit = {},
    updates: AppUpdates? = null,
    showOrderLayout: Boolean = true,
    phone: Boolean = false,
    showChartSessionControls: Boolean = true,
    showDesktopExitSetting: Boolean = false,
    showReplayCache: Boolean = false,
    onWorkspaceGuide: (() -> Unit)? = null,
    onReplayGuide: (() -> Unit)? = null,
    onTemplates: (() -> Unit)? = null,
    workspace: String = "main",
    activeChartId: String = workspace,
    openChartIds: Set<String> = setOf(activeChartId),
    priceChartId: String = activeChartId,
    openPriceCharts: Set<String> = openChartIds,
) = DesktopPanelTheme {
    val language = LocalLanguage.current
    val colors = TradingColors
    val scheme = MaterialTheme.colorScheme
    val theme by runtime.theme.settings.collectAsState()
    val chartPreferences by runtime.chartPreferences.preferences.collectAsState()
    val openWorkspaces = remember(openChartIds) { openChartIds.mapTo(linkedSetOf(), ::chartWorkspaceId) }
    var marginTarget by remember { mutableStateOf<String?>(null) }
    marginTarget?.let { chart ->
        ChartMarginsDialog(chartPreferences.marginsFor(chart), { marginTarget = null }) { value, all ->
            runtime.chartPreferences.setChartMargins(if (all) openChartIds else setOf(chart), value)
        }
    }
    val historyVisible by runtime.chartPreferences.historyVisible.collectAsState()
    val selectedAxis by runtime.chartPreferences.priceAxis.collectAsState()
    val layoutAxis = chartPreferences.axisForLayout(priceChartId, chartPreferences.axisForScreen(phone, selectedAxis))
    val appearance = chartPreferences.displayFor(workspace)
    val marketTime = if (market.connected) market.quotes.values.maxOfOrNull { it.timeMs } else null
    val tradingPreferences by runtime.tradingPreferences.preferences.collectAsState()
    val savingTradingPreferences by runtime.tradingPreferences.saving.collectAsState()
    val tradingPreferencesError by runtime.tradingPreferences.error.collectAsState()
    val preferenceScope = rememberCoroutineScope()
    val splitAppearance = !phone && onClose != null && (desktopPanel || LocalTabletWorkspace.current)
    val currentLook = ChartAppearance(appearance, layoutAxis.bidAskLines, layoutAxis.showExtremes, chartPreferences.marginsFor(activeChartId))
    val form = remember(navigation, workspace, activeChartId, priceChartId) {
        navigation.appearanceFor(Triple(workspace, activeChartId, priceChartId)) { AppearanceForm(currentLook, historyVisible) }
    }
    LaunchedEffect(currentLook, historyVisible) { form.updateFromSaved(currentLook, historyVisible) }
    LaunchedEffect(form.draft, form.history) { form.message = null }
    LaunchedEffect(navigation.detail) {
        if (navigation.detail == null) form.editDetail = false
    }
    val applyingAll = reviewText("已应用到全部打开的布局", "Applied to all open layouts")
    val historyApplied = reviewText("历史成交标记已应用全局", "Trade markers applied globally")
    val saveFailed = reviewText("保存失败，请重试。", "Could not save. Try again.")
    fun saveLook(all: Boolean = false, historyOnly: Boolean = false) {
        if (form.saving) return
        form.saving = true
        form.message = null
        val value = form.draft
        val history = if (historyOnly || (!all && form.history != form.originalHistory)) form.history else null
        preferenceScope.launch {
            try {
                val saved = runtime.chartPreferences.saveAppearance(
                    if (historyOnly) emptySet() else if (all) openWorkspaces + workspace else setOf(workspace),
                    if (historyOnly) emptySet() else if (all) openChartIds + activeChartId else setOf(activeChartId),
                    if (historyOnly) emptySet() else if (all) openPriceCharts + priceChartId else setOf(priceChartId),
                    value, if (all) null else form.original, history)
                form.failed = !saved
                if (!saved) form.message = runtime.chartPreferences.error.value ?: saveFailed
                else {
                    if (!historyOnly) form.original = value
                    if (history != null) form.originalHistory = history
                    if (historyOnly) form.message = historyApplied
                    else if (all) form.message = applyingAll
                    else onClose?.invoke()
                }
            } finally { form.saving = false }
        }
    }
    if (form.editingMargin) {
        ChartMarginsDialog(form.draft.margins, { form.editingMargin = false }) { value, all ->
            val ok = !all || runtime.chartPreferences.setChartMargins(openChartIds, value)
            if (ok) {
                form.draft = form.draft.copy(margins = value)
                if (all) form.original = form.original.copy(margins = value)
            }
            ok
        }
    }
    var showFillAudio by remember { mutableStateOf(false) }
    if (showFillAudio) FillAudioSettings(runtime.tradingPreferences, tradingPreferences, savingTradingPreferences) {
        showFillAudio = false
    }
    var showSettingsGuide by remember { mutableStateOf(false) }
    var settingsGuideDismissed by remember { mutableStateOf(false) }
    fun finishSettingsGuide() {
        showSettingsGuide = false
        settingsGuideDismissed = true
        preferenceScope.launch { runtime.tradingPreferences.finishGuide(InterfaceGuide.SETTINGS) }
    }
    val notificationsAvailable by runtime.livePnl.available.collectAsState()
    val paused by runtime.paused.collectAsState()
    val riskUnreadable by runtime.accountRisk.storageUnreadable.collectAsState()
    val copyPolicy by runtime.accountRisk.copyPolicy.collectAsState()
    val copyRevision by runtime.accountRisk.copyBindingRevision.collectAsState()
    val copyLocked = remember(plugin, accountId, copyPolicy, copyRevision) {
        copyPolicy?.isFollower(plugin, accountId) == true
    }
    val savedLogins by runtime.savedLogins.savedCount.collectAsState()
    // A login this device does not keep loses its cached trades when it disconnects; a saved one comes back with them.
    val loginSaved = remember(savedLogins, plugin) { runtime.savedLogins.saved(plugin.descriptor.id) }
    val localDemo = plugin.descriptor.environment == BrokerEnvironment.LOCAL_DEMO
    val account = plugin.accounts.firstOrNull { it.id == accountId }
    val names = LocalAccountAliases.current
    val loginName = names.login(plugin.descriptor)
    val accountName = account?.let { names.account(plugin.descriptor.id, it) }
    val tradingChild = account?.takeUnless { it.readOnly }
    var accountsExpanded by rememberSaveable { mutableStateOf(false) }
    val orderLayout = tradingPreferences.orderPanelLayout.forScreen(phone)
    var showRangeRthNotice by remember { mutableStateOf(false) }
    val enforceRange = plugin.chartFeed is RangeChartFeed
    val activeSession = if (enforceRange && activeChartId in chartPreferences.chartRangeTicks)
        ChartSession.ELECTRONIC else chartPreferences.sessionForChart(activeChartId)
    val candleSettings = runtime.candleCacheSettings
    var cacheProvider by remember { mutableStateOf(CandleCacheProvider.TRADOVATE) }
    val cacheUsage by key(cacheProvider) { candleSettings.usageFor(cacheProvider).collectAsState() }
    val connectedPlugins by runtime.registry.state.collectAsState()
    val cacheSymbols = (cacheUsage.keys + connectedPlugins
        .filter { candleCacheProviderForBroker(it.descriptor.id) == cacheProvider }.flatMap { it.chartSymbols() }).sorted()
    val candleError by candleSettings.error.collectAsState()
    var countInput by remember { mutableStateOf("") }
    var selectedSymbols by remember { mutableStateOf(setOf<String>()) }
    var clearAllCandles by remember { mutableStateOf(false) }
    var confirmCleanCandles by remember { mutableStateOf(false) }
    var clearingCandles by remember { mutableStateOf(false) }
    fun selectCacheProvider(provider: CandleCacheProvider) {
        cacheProvider = provider
        countInput = candleSettings.sizeFor(provider).value.toString()
        selectedSymbols = emptySet()
        clearAllCandles = false
        confirmCleanCandles = false
    }

    val showRisk = riskUnreadable || tradingChild != null
    val tradingTitle = "交易与风控"
    val settingsGuideSteps = buildList {
        add(settingsGuideStep("账户与连接", "添加或重新连接 Tradovate、Rithmic，查看当前登录与子账户状态。", GuideTarget.SETTINGS_ACCOUNT))
        if (runtime.savedLogins.available) add(settingsGuideStep("已保存的登录", "查看和管理本机保存的账户登录。", GuideTarget.SETTINGS_LOGINS))
        add(settingsGuideStep(tradingTitle, if (phone) "管理交易确认与成交音效。" else "管理交易确认、键盘快捷键与成交音效。", GuideTarget.SETTINGS_TRADING))
        if (showRisk) add(settingsGuideStep("子账户风控", "查看并管理所选子账户的风控规则。", GuideTarget.SETTINGS_RISK))
        add(settingsGuideStep("外观与图表", "更改主题、图表时区、水印和交易日分割线。可分别管理 Tradovate 和 Rithmic 图表 K 线缓存。" +
            if (showReplayCache) "回放 K 线缓存有独立的保留和清理设置。" else "", GuideTarget.SETTINGS_APPEARANCE))
        if (showDesktopExitSetting) add(settingsGuideStep("保存布局", "选择退出时是否保存窗口与图表布局。", GuideTarget.SETTINGS_LAYOUT))
        if (notificationsAvailable) add(settingsGuideStep("通知", "管理持仓盈亏通知。", GuideTarget.SETTINGS_NOTIFICATIONS))
        if (localDemo) add(settingsGuideStep("本地模拟", "暂停或继续模拟行情，或按需重置本地模拟账户。", GuideTarget.SETTINGS_DEMO))
        if (updates != null) add(settingsGuideStep("关于与更新", "查看当前版本、检查更新和管理启动时自动检查。", GuideTarget.SETTINGS_UPDATES))
        add(settingsGuideStep("其他", "查看活动记录，也可在这里重看主界面、设置和回放导览。", GuideTarget.SETTINGS_OTHER))
    }
    // Search the actual controls available to this account. A search result uses the same
    // callback, enablement, validation and save path as the row in its normal category.
    val communityAvailable = LocalCommunity.current != null
    val exportAvailable = LocalApiExportRow.current != null
    val copyExport = if (desktopReview && !phone && !LocalTabletWorkspace.current) LocalCopyExportRow.current else null
    val desktopAppearance = desktopReview && !phone && !LocalTabletWorkspace.current
    val samplingAvailable = com.unitrading.chart.desktopSampling != null
    val globalTitle = reviewText("全局设置", "Global settings")
    val layoutTitle = reviewText("按布局设置", "Layout settings")
    val toolsTitle = if (onTemplates != null) reviewText("模板与缓存", "Templates & cache") else reviewText("数据与缓存", "Data & cache")
    val findFeatures: (String) -> FeatureMatches = { input ->
        FeatureMatches(input, language).apply {
            group("账户与连接") {
                feature("settings-account", "账户 账号 子账户 切换 别名 account alias $loginName $accountId ${accountName.orEmpty()}")
                if (!localDemo) {
                    feature("settings-sync", "同步账户 刷新 sync refresh")
                    feature("settings-disconnect", "断开连接 退出 disconnect")
                }
                feature("settings-add-connection", "添加连接 add connection")
                feature("settings-connect", "连接 Tradovate TDV 登录 模拟 实盘 login demo live")
                if (onConnectRithmic != null) feature("settings-connect-rithmic", "连接 Rithmic 登录 login")
                if (onConnectHyperprop != null) feature("settings-connect-hyperprop", "连接 Hyperprop 登录 API 密钥 TL")
                if (onChooseHyperpropSource != null) feature("settings-hyperprop-source", "切换行情数据源 quotes")
            }
            if (communityAvailable) group("社区") { feature("open-community", "社区账户 登录 设备 云布局 指标 Pine community") }
            if (runtime.savedLogins.available) group("已保存的登录") {
                feature("saved-logins", "清除已保存登录 恢复 登录 密码 自动登录 password restore sign-in")
            }
            group(tradingTitle) {
                feature(if (showOrderLayout) "settings-order-layout" else "settings-order-mode",
                    "下单面板 下单界面 浮动窗口 右侧展开 order panel ticket layout")
                feature("settings-skip-confirmation", "跳过交易确认 下单确认 skip confirmation")
                feature("settings-keyboard-trading", "启用快捷键 键盘下单 热键 enable hotkeys keyboard shortcuts")
                feature("settings-shortcuts", "自定义快捷键 快捷键设置 键盘绑定 热键 数量预设 custom hotkeys keyboard shortcuts")
                feature("settings-trade-sounds", "成交音效设置 音效设置与试听 声音 提示音 原版音效 自定义音效 音量 品种语音 成交播报 语音播报 MP3 WAV fill sounds trade sounds voice volume audio preview original custom")
                feature("settings-spread", "点差 跳数 价格差 spread ticks")
                feature("settings-floating", "盈亏显示 金额 跳数 ticks floating P&L")
            }
            if (showRisk) group("子账户风控", "交易与风控 trading risk") {
                if (copyLocked) feature("copy-risk-locked", "复制组 跟随账户 锁定 手数 倍数 跟随合约 copy group follower locked contracts")
                if (riskUnreadable) feature("reset-account-risk", "重置风控设置 reset risk")
                if (tradingChild != null) {
                    feature("edit-account-risk", "交易锁定 风控 亏损上限 盈利目标 冻结 自动平仓 risk lock daily loss profit")
                    feature("edit-loss-cooldown", "亏损后冷静期 平仓后余额降幅 余额减少 余额下降 减仓 金额 阈值 门槛 冷静时长 止损 软冻结 硬冻结 暂停开仓 balance drop partial close loss threshold cooldown freeze")
                    feature("edit-account-order-limits", "手数与品种限制 手数与品控限制 手数上限 单笔上限 最大持仓 品种限制 禁止交易品种 数量限制 风控 冻结交易手数 硬冻结最大持仓 冻结到下一交易日 下周一 lots size quantity symbol limits hard freeze position cap")
                }
            }
            group(globalTitle, "界面与布局 global settings") {
                feature("open-theme", "外观与主题 配色 深色 浅色 theme appearance")
                feature("settings-language", "语言 Language 中文 英文 English")
                if (!phone) feature("settings-font", "字体大小 缩放 font size")
                if (desktopAppearance) {
                    feature("settings-ui-density", "界面密度 标准 舒适 UI interface density standard comfortable roomy")
                    feature("settings-rail-items", "右侧导航 排序 隐藏 自定义 侧栏 sidebar reorder navigation")
                    feature("settings-icons-only", "右侧导航 仅图标 侧栏 icons only navigation")
                    feature("settings-prefer-chart", "优先保证图表宽度 图表优先 面板 chart width panels")
                }
                if (samplingAvailable) feature("settings-chart-sampling", "图表超采样 画质 清晰度 DPI supersampling")
                if (!splitAppearance) feature("settings-chart-history", "历史成交标记 买卖位置 连线 trade history fills")
                if (showDesktopExitSetting) feature("settings-save-workspace-on-exit", "退出时保存布局 自动保存 save layout")
            }
            group(layoutTitle, "图表显示 应用到全部 apply to all") {
                if (splitAppearance) feature("settings-chart-history", "历史成交标记 价格与标记 买卖位置 连线 应用全局 trade history fills")
                if (showChartSessionControls) feature("settings-chart-session", "图表交易时段 ETH RTH session")
                feature("settings-chart-timezone", "图表时区 时间 timezone time zone")
                feature("settings-candle-colors", "K线颜色 K线配色 经典配色 黑白配色 TradingV 影线 实体 边框 蜡烛图 candle colors")
                feature("settings-axis-colors", "标签与线条样式 颜色 坐标轴 axis labels lines")
                feature("settings-bid-ask", "显示 Bid / Ask Bid/Ask BidAsk 买价 卖价 买一 卖一 盘口 K线最新价 价格线 last price")
                feature("settings-extremes", "高低点标记 最高价 最低价 high and low markers visible extremes")
                feature("settings-chart-margins", "图表留白 价格轴 顶部 底部 右侧 K线间距 重置 chart margins padding bars")
                feature("settings-chart-watermark", "图表水印 商品代码与周期水印 watermark")
                feature("settings-trading-day-divider", "交易日分割线 分隔线 trading day divider")
            }
            group(toolsTitle) {
                if (onTemplates != null) feature("settings-templates", "图表模板 模版 导入 导出 template")
                feature("settings-candle-cache", "$candleCacheAliases 数据 根数 上限 占用 清理 candle cache limit storage")
                if (showReplayCache) feature("settings-replay-cache", "回放 K线缓存 根数 清理 replay cache")
            }
            if (notificationsAvailable) group("通知") { feature("live-pnl", "持仓盈亏通知 notifications") }
            if (localDemo) group("本地模拟") {
                feature("settings-pause-demo", "暂停模拟行情 继续模拟行情 demo pause resume")
                feature("settings-reset-demo", "重置所有模拟账户 reset demo accounts")
            }
            if (updates != null) group("关于与更新") {
                feature("settings-auto-update-check", "启动时自动检查更新 auto update")
                feature("updates", "版本 检查更新 下载 重启 安装 发布页 更新日志 version update changelog download")
            }
            group("其他") {
                if (onWorkspaceGuide != null) feature("settings-interface-guide", "新手引导 导览 教程 guide")
                if (exportAvailable) feature(API_LOG_EXPORT_TAG, "导出 Tradovate API 日志 导出日志 导出API日志 脱敏 诊断日志 TDV Rithmic export API log logs")
                if (copyExport != null) feature(COPY_EXPORT_TAG, "导出复制日志 本地复制 跟随 复制交易 export copy trading logs csv")
                feature("open-activity", "活动记录 交易记录 操作记录 activity logs")
                if (!phone) {
                    feature("settings-developers", "开发者 RedSTARCheng XAU真爱粉 developers")
                    feature("settings-discord", "Discord 社区 邀请链接 community")
                }
            }
        }
    }
    val chartSession: @Composable () -> Unit = {
        if (showChartSessionControls) SettingsRow("图表交易时段", activeSession.label, SettingsGlyph.session, "settings-chart-session",
            { navigation.detail = SettingsDetail.SESSION }, navigates = true) {
            ApplyCurrentSetting("settings-session-all", activeSession) {
                val saved = runtime.chartPreferences.copyChartSession(activeChartId, openChartIds, enforceRange)
                if (saved && enforceRange && activeSession == ChartSession.REGULAR && openChartIds.any { it in chartPreferences.chartRangeTicks })
                    showRangeRthNotice = true
                saved
            }
        }
    }
    val saveLayout: @Composable () -> Unit = {
        if (showDesktopExitSetting && showFeature("settings-save-workspace-on-exit")) PreferenceRow(
            headlineContent = { Text("退出时保存布局") },
            supportingContent = { Text(if (tradingPreferences.saveWorkspaceOnExit)
                "退出时自动保存图表和窗口布局，不再询问。"
            else "退出时放弃本次图表和窗口布局修改，不再询问。") },
            leadingContent = { Icon(SettingsGlyph.layout, contentDescription = null) },
            trailingContent = { CompactSwitch(tradingPreferences.saveWorkspaceOnExit, onCheckedChange = null, enabled = !savingTradingPreferences) },
            modifier = Modifier.toggleable(tradingPreferences.saveWorkspaceOnExit, enabled = !savingTradingPreferences, role = Role.Switch,
                onValueChange = { enabled -> preferenceScope.launch { runtime.tradingPreferences.setSaveWorkspaceOnExit(enabled) } })
                .guideAnchor(GuideTarget.SETTINGS_LAYOUT, revealInScroll = true).testTag("settings-save-workspace-on-exit"),
        )
    }
    val caches: @Composable () -> Unit = {
        if (onTemplates != null) SettingsRow("图表模板", "导入或导出图表设置", SettingsGlyph.template,
            "settings-templates", onTemplates, navigates = true)
        if (showFeature("settings-candle-cache")) CandleCacheSettingsRow(candleSettings) { provider ->
            selectCacheProvider(provider)
            navigation.detail = SettingsDetail.CHART_CACHE
        }
        if (showReplayCache) ReplayCacheSettingsRow(runtime.replayHistory) {
            navigation.detail = SettingsDetail.REPLAY_CACHE
        }
    }
    val chartDisplay: @Composable () -> Unit = {
        SettingsRow("图表时区", appearance.chartTimeZone.labelAt(marketTime), SettingsGlyph.timezone, "settings-chart-timezone",
            { navigation.detail = SettingsDetail.TIME_ZONE }, navigates = true) {
            ApplyCurrentSetting("settings-timezone-all", appearance.chartTimeZone) {
                runtime.chartPreferences.updateDisplays(openWorkspaces) { it.copy(chartTimeZone = appearance.chartTimeZone) }
            }
        }
        SettingsRow("K 线颜色", "实体、边框与影线", SettingsGlyph.candles, "settings-candle-colors",
            { navigation.detail = SettingsDetail.CANDLE_COLORS }, navigates = true)
        if (showFeature("settings-bid-ask")) PreferenceRow(
            headlineContent = { Text("显示 Bid / Ask") },
            supportingContent = { Text(if (layoutAxis.bidAskLines) reviewText("只显示买一价和卖一价", "Best bid and ask only")
                else reviewText("跟随最新 K 线的收盘价", "Follow the current candle’s close")) },
            leadingContent = { Icon(SettingsGlyph.label, contentDescription = null) },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ApplyCurrentSetting("settings-bid-ask-all", priceChartId to layoutAxis.bidAskLines) {
                        runtime.chartPreferences.applyPriceSourceToAll(priceChartId, openPriceCharts)
                    }
                    CompactSwitch(layoutAxis.bidAskLines, onCheckedChange = null)
                }
            },
            modifier = Modifier.toggleable(layoutAxis.bidAskLines, role = Role.Switch, onValueChange = { enabled ->
                preferenceScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    runtime.chartPreferences.setLayoutAxis(priceChartId, layoutAxis.copy(bidAskLines = enabled))
                }
            }).testTag("settings-bid-ask"),
        )
        if (showFeature("settings-extremes")) PreferenceRow(
            headlineContent = { Text(reviewText("高低点标记", "High and low markers")) },
            supportingContent = { Text(reviewText("标出当前可见范围的最高价和最低价", "Mark the highest and lowest visible prices")) },
            leadingContent = { Icon(SettingsGlyph.history, contentDescription = null) },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ApplyCurrentSetting("settings-extremes-all", priceChartId to layoutAxis.showExtremes) {
                        runtime.chartPreferences.setVisibleExtremes(openPriceCharts, layoutAxis.showExtremes, phone)
                    }
                    CompactSwitch(layoutAxis.showExtremes, onCheckedChange = null)
                }
            },
            modifier = Modifier.toggleable(layoutAxis.showExtremes, role = Role.Switch, onValueChange = { enabled ->
                preferenceScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    runtime.chartPreferences.setVisibleExtremes(setOf(priceChartId), enabled, phone)
                }
            }).testTag("settings-extremes"),
        )
        SettingsRow("标签与线条样式", if (appearance.axisColors == AxisColors()) "默认设置" else "自定义",
            SettingsGlyph.label, "settings-axis-colors", { navigation.detail = SettingsDetail.AXIS_COLORS }, navigates = true)
        SettingsRow(reviewText("图表留白", "Chart margins"), marginSummary(chartPreferences.marginsFor(activeChartId)),
            AppIcons.Tune, "settings-chart-margins", { marginTarget = activeChartId }, navigates = true)
        if (showFeature("settings-chart-watermark")) PreferenceRow(headlineContent = { Text(reviewText("图表水印", "Watermark")) },
            supportingContent = { Text(reviewText("显示品种和周期", "Symbol and interval")) },
            leadingContent = { Icon(SettingsGlyph.watermark, contentDescription = null) },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ApplyCurrentSetting("settings-watermark-all", appearance.showChartWatermark) {
                        runtime.chartPreferences.updateDisplays(openWorkspaces) {
                            it.copy(showChartWatermark = runtime.chartPreferences.preferences.value.displayFor(workspace).showChartWatermark)
                        }
                    }
                    CompactSwitch(appearance.showChartWatermark, onCheckedChange = null)
                }
            },
            modifier = Modifier.toggleable(appearance.showChartWatermark, role = Role.Switch,
                onValueChange = { value -> preferenceScope.launch { runtime.chartPreferences.updateDisplay(workspace) { it.copy(showChartWatermark = value) } } }).testTag("settings-chart-watermark"),)
        val divider = appearance.tradingDayDivider
        SettingsRow("交易日分割线", if (divider.visible) "${divider.line.pattern.label} · ${divider.color}" else "已关闭",
            SettingsGlyph.divider, "settings-trading-day-divider", { navigation.detail = SettingsDetail.DIVIDER }, navigates = true)
    }
    val sharedChartOptions: @Composable () -> Unit = {
        com.unitrading.chart.desktopSampling?.let { sampling ->
            ChartSamplingRow(sampling) { mode -> preferenceScope.launch { sampling.select(mode) } }
        }
        if ((!splitAppearance || LocalGuideAnchors.current?.activeTarget != null) &&
            showFeature("settings-chart-history")) PreferenceRow(
            headlineContent = { Text("历史成交标记") },
            supportingContent = { Text(reviewText("显示买卖位置和连线", "Show fills and connecting lines")) },
            leadingContent = { Icon(SettingsGlyph.history, contentDescription = null) },
            trailingContent = { CompactSwitch(historyVisible, onCheckedChange = null) },
            modifier = Modifier.toggleable(historyVisible, role = Role.Switch, onValueChange = { visible ->
                val controller = runtime.chartPreferences
                controller.selectHistoryVisible(visible)
                preferenceScope.launch { controller.saveHistoryVisibility() }
            }).testTag("settings-chart-history"),
        )
    }
    val home = rememberSaveableStateHolder()
    val categories: @Composable () -> Unit = {
        Column((if (onClose != null) Modifier.fillMaxSize() else Modifier).background(colors.Surface).testTag("settings-page")) {
            if (!LocalPhoneWide.current) PageTopBar("设置", panel = desktopPanel || LocalTabletWorkspace.current, actions = {
                barActions()
                if (!phone && (desktopPanel || LocalTabletWorkspace.current)) ModalHelpButton("11-01", "help-settings", "设置与显示帮助")
                if (onClose != null) ActionIcon(AppIcons.Close, "关闭设置", "close-settings", onClick = onClose)
            })
            if (!LocalPhoneWide.current) DividerLine()
            val hideIntroForKeyboard = LocalTabletWorkspace.current && WindowInsets.ime.getBottom(LocalDensity.current) > 0
            if (!hideIntroForKeyboard && onWorkspaceGuide != null && !showSettingsGuide && !settingsGuideDismissed &&
                InterfaceGuide.SETTINGS !in tradingPreferences.viewedGuides) {
                Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).testTag("settings-guide-intro"),
                    color = scheme.secondaryContainer, shape = MaterialTheme.shapes.medium) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Text("认识设置", style = MaterialTheme.typography.titleSmall)
                        Text("查看账户连接、交易偏好、图表与缓存等设置在哪。",
                            style = MaterialTheme.typography.bodySmall)
                        Row(Modifier.align(Alignment.End)) {
                            TextButton(::finishSettingsGuide, Modifier.testTag("settings-guide-skip")) { Text("跳过") }
                            TextButton({ showSettingsGuide = true }, Modifier.testTag("settings-guide-start")) { Text("开始引导") }
                        }
                    }
                }
            }
            tradingPreferencesError?.let {
                Text(it, Modifier.padding(horizontal = 16.dp, vertical = 6.dp).testTag("trading-preferences-error"),
                    color = colors.Loss, style = MaterialTheme.typography.bodySmall)
            }
            SettingsLayout(settingsGuideSteps, onClose != null, Modifier.weight(1f), findFeatures,
                startOnAppearance = navigation.startOnAppearance, splitAppearance = splitAppearance,
                revealAppearance = { tag -> form.tab = AppearanceTab.LAYOUT; form.reveal = tag },
                appearancePanel = { panel, other ->
                    AppearancePanel(panel, form, theme, marketTime, toolsTitle,
                        open = { form.editDetail = true; navigation.detail = it },
                        applyHistory = { saveLook(historyOnly = true) }, session = chartSession, other = other)
                },
                appearanceFooter = { AppearanceFooter(form, { onClose?.invoke() }) { all -> saveLook(all) } },
            ) {
                SettingsSection("账户与连接", GuideTarget.SETTINGS_ACCOUNT) {
                    val ready = market.connected && market.tradingReady
                    val status = if (localDemo) { if (paused) "模拟已暂停" else "模拟运行中" }
                        else if (!market.connected) "已断开" else if (ready) "已连接" else "交易未就绪"
                    if (showFeature("settings-account")) PreferenceRow(
                        headlineContent = { androidx.compose.material3.Text(accountName ?: accountId, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(listOfNotNull(account?.name?.takeIf { it != accountName }, loginName, account?.currency).joinToString(" · "))
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    StatusDot(if (localDemo || ready) colors.Profit else colors.Loss)
                                    Text("${plugin.descriptor.environment.label} · $status")
                                }
                            }
                        },
                        leadingContent = { Icon(AppIcons.AccountCircle, contentDescription = null, Modifier.size(32.dp), tint = scheme.primary) },
                        trailingContent = { Icon(if (accountsExpanded) AppIcons.ExpandLess else AppIcons.ExpandMore, contentDescription = null) },
                        modifier = Modifier.clickable(role = Role.Button) { accountsExpanded = !accountsExpanded }
                            .semantics { stateDescription = language.render(if (accountsExpanded) "已展开账户列表" else "已收起账户列表") }.testTag("settings-account"),
                    )
                    if (accountsExpanded && showFeature("settings-account")) BrokerAccountChooser(runtime.registry, plugin, accountId, onBroker, { onAccount(it); accountsExpanded = false })
                    val searching = LocalFeatureMatches.current != null
                    if (!localDemo) {
                        var more by remember(plugin) { mutableStateOf(false) }
                        var confirmDisconnect by remember(plugin) { mutableStateOf(false) }
                        val details = if (loginSaved) "断开当前连接，保留本机登录" else "断开当前连接；这个登录未保存，本机分析缓存一并清除"
                        if (showFeature("settings-sync") || showFeature("settings-disconnect")) {
                            HorizontalDivider(color = colors.Border)
                            Row(Modifier.fillMaxWidth().background(colors.Accent.copy(alpha = .035f)).padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                if (showFeature("settings-sync")) {
                                    Text(if (busy) "正在同步…" else market.statusMessage.ifBlank { "刷新服务器账户状态" },
                                        Modifier.weight(1f), color = colors.Muted, style = MaterialTheme.typography.bodySmall)
                                    TextButton(onSync, Modifier.testTag("settings-sync"),
                                        enabled = plugin.capabilities.resynchronize && market.connected && !busy) {
                                        Icon(AppIcons.Sync, null, Modifier.size(16.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text("同步账户")
                                    }
                                }
                                if (!searching) IconButton({ more = !more }, Modifier.testTag("settings-account-more")) {
                                    Text("•••", color = colors.Muted)
                                }
                            }
                        }
                        if (more || searching) SettingsRow("断开 $loginName", details, AppIcons.Logout, "settings-disconnect",
                            { confirmDisconnect = true }, enabled = !busy, destructive = true)
                        if (confirmDisconnect) ActionDialog(reviewText("断开连接？", "Disconnect account?"), AppIcons.Logout,
                            reviewText("确认断开", "Disconnect"), { confirmDisconnect = false },
                            { confirmDisconnect = false; onDisconnect() }, danger = true, tag = "confirm-disconnect", enabled = !busy) {
                            ReviewSummary(loginName, details)
                        }
                    }
                    if (onChooseHyperpropSource != null) SettingsRow("切换行情数据源", "选择已登录的 Tradovate 或 Rithmic", AppIcons.Sync, "settings-hyperprop-source", onChooseHyperpropSource)
                    var connectionList by rememberSaveable { mutableStateOf(false) }
                    if (!searching || showFeature("settings-add-connection")) {
                        HorizontalDivider(color = colors.Border)
                        PreferenceRow(headlineContent = { Text(reviewText("添加连接", "Add connection")) },
                            supportingContent = { Text(listOfNotNull("Tradovate", if (onConnectRithmic != null) "Rithmic" else null,
                                if (onConnectHyperprop != null) "Hyperprop" else null).joinToString("  ·  ")) },
                            leadingContent = { Icon(AppIcons.Add, null, tint = scheme.primary) },
                            trailingContent = { Icon(if (connectionList) AppIcons.ExpandLess else AppIcons.ExpandMore, null) },
                            modifier = Modifier.clickable { connectionList = !connectionList }.testTag("settings-add-connection"))
                    }
                    if (connectionList || searching) {
                        // A search for a specific broker goes straight to the matching action.
                        val filters = if (connectionList && showFeature("settings-add-connection")) null else LocalFeatureMatches.current
                        CompositionLocalProvider(LocalFeatureMatches provides filters) {
                            SettingsRow("连接 Tradovate", "添加或重新登录 Demo / Live 账户", AppIcons.Add, "settings-connect", onConnect)
                            if (onConnectRithmic != null) SettingsRow("连接 Rithmic", "登录 Test / Paper / Live 系统", AppIcons.Add, "settings-connect-rithmic", onConnectRithmic)
                            if (onConnectHyperprop != null) SettingsRow("连接 Hyperprop", "使用个人 API 密钥连接 Traders Launch 等账户", AppIcons.Add, "settings-connect-hyperprop", onConnectHyperprop, enabled = !busy)
                        }
                    }
                }

                if (runtime.savedLogins.available) SettingsSection("已保存的登录", GuideTarget.SETTINGS_LOGINS) {
                    SavedLoginControls(runtime, grouped = true, onForgotten = onForgotten)
                }

                if ((phone || desktopReview) && showFeature("open-community")) LocalCommunity.current?.let { community ->
                    SettingsSection("社区", GuideTarget.SETTINGS_ACCOUNT, anchor = false) {
                        if (onCommunityFeed!=null && community.pine!=null) SettingsRow("社区动态", "搜索与关注 · 脚本库 · 分享盈亏 · 日榜",
                            WorkspaceIcons.feed, "community-feed-entry", onCommunityFeed, navigates = true)
                        SettingsRow("社区账户", if(community.socialOnly)"登录社区 · 管理本次会话" else "登录与设备管理 · 云布局 · Pine 指标", AppIcons.AccountCircle,
                            "open-community", community.account, navigates = true)
                    }
                }

                SettingsSection(tradingTitle, GuideTarget.SETTINGS_TRADING, Modifier.testTag("settings-trading-section")) {
                    val inlineTrade = LocalPhoneWide.current && LocalFeatureMatches.current == null
                    if (inlineTrade) WideTradeSettings(runtime.tradingPreferences,tradingPreferences) { showFillAudio = true }
                    else {
                    if (showFeature("settings-trade-sounds")) PreferenceRow(
                        headlineContent = { Text("成交音效") },
                        supportingContent = {
                            Text(fillModeLabel(tradingPreferences.fillAudio.mode) + reviewText(" · 设置与试听", " · Configure and preview"),
                                color = colors.Accent)
                        },
                        leadingContent = { Icon(AppIcons.VolumeUp, contentDescription = null) },
                        trailingContent = {
                            CompactSwitch(tradingPreferences.tradeSounds, { enabled ->
                                preferenceScope.launch { runtime.tradingPreferences.setTradeSounds(enabled) }
                            }, Modifier.testTag("settings-trade-sounds").semantics {
                                contentDescription = if (language == UiLanguage.ENGLISH) "Enable fill sounds" else "启用成交音效"
                            }, enabled = !savingTradingPreferences)
                        },
                        modifier = Modifier.testTag("fill-audio-settings").clickable(role = Role.Button) { showFillAudio = true },
                    )
                    }
                    if (!phone && !showOrderLayout) {
                        val mode by runtime.tradingPreferences.desktopOrderMode.collectAsState()
                        DisplaySetting("下单面板", AppIcons.ViewQuilt, DesktopOrderMode.entries, mode,
                            "settings-order-mode", !savingTradingPreferences,
                            label = { if (it == DesktopOrderMode.FLOATING) "浮动窗口" else "右侧展开" },
                            onSelect = { preferenceScope.launch { runtime.tradingPreferences.setDesktopOrderMode(it) } })
                    }
                    if (showOrderLayout) SettingsRow("下单界面", orderLayout.label, AppIcons.ViewQuilt, "settings-order-layout",
                        { navigation.detail = SettingsDetail.ORDER_LAYOUT }, enabled = !busy, navigates = true)
                    if (!inlineTrade) DisplaySetting(reviewText("点差显示", "Spread"), AppIcons.Tune,
                        com.unitrading.app.SpreadDisplay.entries, tradingPreferences.spreadDisplay, "settings-spread", !savingTradingPreferences,
                        label = { when (it) {
                            com.unitrading.app.SpreadDisplay.BOTH -> if (language == UiLanguage.ENGLISH) "Both" else "双单位"
                            com.unitrading.app.SpreadDisplay.TICKS -> if (language == UiLanguage.ENGLISH) "Ticks" else "跳数"
                            com.unitrading.app.SpreadDisplay.PRICE -> if (language == UiLanguage.ENGLISH) "Price" else "价格差"
                            com.unitrading.app.SpreadDisplay.OFF -> if (language == UiLanguage.ENGLISH) "Off" else "关闭"
                        } },
                        onSelect = { value -> preferenceScope.launch { runtime.tradingPreferences.setSpreadDisplay(value) } })
                    // What a key does depends on the selected sub-account: its cash amounts add protection, and its sizing takes the keys' orders away.
                    val riskRules by runtime.accountRisk.rules.collectAsState()
                    val brackets = riskRules[plugin.descriptor.id]?.get(accountId)?.brackets ?: AccountBrackets()
                    if (!inlineTrade && showFeature("settings-skip-confirmation")) PreferenceRow(
                        headlineContent = { Text("跳过交易确认") },
                        supportingContent = { Text(skipConfirmationSummary(brackets)) },
                        leadingContent = { Icon(AppIcons.Bolt, contentDescription = null) },
                        trailingContent = { CompactSwitch(tradingPreferences.skipConfirmation, onCheckedChange = null, enabled = !savingTradingPreferences) },
                        modifier = Modifier.toggleable(tradingPreferences.skipConfirmation, enabled = !savingTradingPreferences, role = Role.Switch,
                            onValueChange = { enabled -> preferenceScope.launch { runtime.tradingPreferences.setSkipConfirmation(enabled) } })
                            .testTag("settings-skip-confirmation"),
                    )
                    if (!phone) {
                        if (showFeature("settings-keyboard-trading")) PreferenceRow(
                            headlineContent = { Text("启用快捷键") },
                            supportingContent = { Text(keyboardTradingSummary(tradingPreferences, brackets), Modifier.testTag("settings-keyboard-trading-summary")) },
                            leadingContent = { Icon(AppIcons.Keyboard, contentDescription = null) },
                            trailingContent = { CompactSwitch(tradingPreferences.keyboardTrading, onCheckedChange = null, enabled = !savingTradingPreferences) },
                            modifier = Modifier.toggleable(tradingPreferences.keyboardTrading, enabled = !savingTradingPreferences, role = Role.Switch,
                                onValueChange = { enabled -> preferenceScope.launch { runtime.tradingPreferences.setKeyboardTrading(enabled) } })
                                .testTag("settings-keyboard-trading"),
                        )
                        SettingsRow("自定义快捷键", "下单、持仓、数量预设与图表定位", WorkspaceIcons.shortcuts, "settings-shortcuts",
                            { navigation.detail = SettingsDetail.SHORTCUTS }, enabled = !savingTradingPreferences, navigates = true)
                    }
                    DisplaySetting("盈亏显示", AppIcons.TrendingUp,
                        FloatingUnit.entries, tradingPreferences.floatingUnit, "settings-floating", !savingTradingPreferences,
                        hint = if (tradingPreferences.floatingUnit == FloatingUnit.TICKS)
                            "持仓和 SL/TP 按入场价计跳，不乘手数。" else "持仓和 SL/TP 均显示盈亏金额。",
                        label = { if (it == FloatingUnit.MONEY) "金额" else "Ticks" },
                        onSelect = { unit -> preferenceScope.launch { runtime.tradingPreferences.setFloatingUnit(unit) } })
                }

                // The rules of the selected trading child, kept apart from the preferences that apply to every account.
                if (showRisk) SettingsSection("子账户风控", GuideTarget.SETTINGS_RISK,
                    trailing = if (desktopAppearance && tradingChild != null) ({
                        RiskAccountPicker(plugin, tradingChild, connectedPlugins, busy, onAccount)
                    }) else null) {
                    // An unreadable rule file pauses every account of every login, so the way out shows whichever account is selected.
                    AccountRiskRecovery(runtime.accountRisk, busy)
                    if (tradingChild != null) {
                        if (!phone && !desktopAppearance) RiskAccountHeader(names.account(plugin.descriptor.id, tradingChild), tradingChild, loginName)
                        if (copyLocked) {
                            if (desktopAppearance) LocalRiskMembership.current?.invoke(plugin.descriptor.id, accountId)
                            Text(reviewText(COPY_RISK_LOCK, "Remove this follower from its group before editing risk controls. Pausing keeps the lock."),
                                Modifier.fillMaxWidth().testTag("copy-risk-locked").padding(12.dp), color = colors.Muted)
                        } else CompositionLocalProvider(LocalPhoneRiskForm provides phone) {
                            if (showFeature("edit-account-risk")) AccountRiskSettings(runtime.accountRisk, plugin, tradingChild, busy, navigation)
                            if (showFeature("edit-loss-cooldown")) LossCooldownSettings(runtime.accountRisk, plugin, tradingChild, busy, navigation)
                            if (showFeature("edit-account-order-limits")) AccountOrderLimitSettings(runtime.accountRisk, plugin, tradingChild, busy, navigation)
                        }
                    }
                }

                val splitPage = splitAppearance && LocalSettingsPage.current == GuideTarget.SETTINGS_APPEARANCE &&
                    LocalGuideAnchors.current?.activeTarget == null
                val appearanceGroup: @Composable () -> Unit = {
                    val general: @Composable ColumnScope.() -> Unit = {
                        if(phone) WidePreference(reviewText("横屏惯用手","Landscape controls")) {
                            CompactOptions(listOf(reviewText("左手模式","Left"),reviewText("右手模式","Right")),
                                if(tradingPreferences.landscapeLeft) 0 else 1,"landscape-mode") { i ->
                                preferenceScope.launch { runtime.tradingPreferences.setLandscapeLeft(i==0) }
                            }
                        }
                        SettingsRow("外观与主题", "${theme.preset.label} · ${if (theme.colors.isEmpty()) "默认配色" else "自定义配色"}",
                            SettingsGlyph.theme, "open-theme", { navigation.detail = SettingsDetail.THEME }, navigates = true) {
                            val dark = androidx.compose.foundation.isSystemInDarkTheme()
                            val themePreview = remember(theme, dark, desktopAppearance) { themePalette(theme, dark, desktopAppearance) }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                listOf(themePreview.Key, themePreview.UpBody, themePreview.DownBody).forEach { Box(Modifier.size(12.dp).background(it, CircleShape)) }
                            }
                        }
                        DisplaySetting("语言 / Language", SettingsGlyph.language,
                            UiLanguage.entries, tradingPreferences.language, "settings-language", !savingTradingPreferences,
                            label = { it.optionLabel(tradingPreferences.language) },
                            onSelect = { language -> preferenceScope.launch { runtime.tradingPreferences.setLanguage(language) } })
                        if (!phone) {
                            DisplaySetting("字体大小", SettingsGlyph.font, UiFontSize.entries, tradingPreferences.fontSize,
                                "settings-font", !savingTradingPreferences, label = { "${it.percent}%" },
                                onSelect = { size -> preferenceScope.launch { runtime.tradingPreferences.setFontSize(size) } })
                        }
                    }
                    val desktopOptions: @Composable ColumnScope.() -> Unit = {
                        if (desktopAppearance) {
                            val prefs = runtime.tradingPreferences
                            val ui by prefs.desktopAppearance.collectAsState()
                            DisplaySetting(reviewText("界面密度", "Interface density"), AppIcons.Tune,
                                DesktopDensity.entries, ui.density, "settings-ui-density", !savingTradingPreferences,
                                hint = reviewText("调整桌面控件和间距，保留字体缩放。", "Adjust desktop controls and spacing independently of text zoom."),
                                label = { when (it) {
                                    DesktopDensity.STANDARD -> if (language == UiLanguage.ENGLISH) "Standard" else "标准"
                                    DesktopDensity.COMFORTABLE -> if (language == UiLanguage.ENGLISH) "Roomy" else "舒适"
                                } },
                                onSelect = { mode -> preferenceScope.launch { prefs.changeAppearance { it.copy(density = mode) } } })
                            @Composable fun option(tag: String, title: String, hint: String, icon: ImageVector,
                                                   checked: Boolean, change: (Boolean) -> Unit) {
                                if (showFeature(tag)) PreferenceRow(
                                    headlineContent = { Text(title) },
                                    supportingContent = { Text(hint) },
                                    leadingContent = { Icon(icon, null) },
                                    trailingContent = { CompactSwitch(checked, null, enabled = !savingTradingPreferences) },
                                    modifier = Modifier.testTag(tag).toggleable(checked, enabled = !savingTradingPreferences,
                                        role = Role.Switch, onValueChange = change))
                            }
                            option("settings-icons-only", reviewText("右侧导航仅显示图标", "Icons only in the sidebar"),
                                reviewText("将鼠标悬停在图标上查看名称。", "Hover over an icon for its name."),
                                AppIcons.ViewQuilt, ui.iconsOnly) { enabled ->
                                preferenceScope.launch { prefs.changeAppearance { it.copy(iconsOnly = enabled) } }
                            }
                            RailPreferences(ui, !savingTradingPreferences) { order, hidden ->
                                preferenceScope.launch {
                                    prefs.changeAppearance { it.copy(railOrder = order, hiddenRail = hidden) }
                                }
                            }
                            option("settings-prefer-chart", reviewText("优先保证图表宽度", "Prioritize chart width"),
                                reviewText("窗口变窄时自动调整面板，保留已保存的宽度。", "Adapt the panels in narrow windows and keep saved widths."),
                                AppIcons.Candlestick, ui.preferChart) { enabled ->
                                preferenceScope.launch { prefs.changeAppearance { it.copy(preferChart = enabled) } }
                            }
                        }
                        sharedChartOptions()
                        saveLayout()
                    }
                    SettingsSection(globalTitle, GuideTarget.SETTINGS_APPEARANCE, Modifier.testTag("settings-appearance-section")) {
                        general()
                        if (!splitPage || !desktopAppearance) desktopOptions()
                    }
                    if (splitPage && desktopAppearance) SettingsSection(reviewText("桌面显示", "Desktop display"),
                        GuideTarget.SETTINGS_APPEARANCE, anchor = false, content = desktopOptions)
                }
                val chartGroup: @Composable () -> Unit = {
                    SettingsSection(layoutTitle, GuideTarget.SETTINGS_APPEARANCE, Modifier.testTag("settings-chart-section"), anchor = false) {
                        chartSession()
                        val jump = LocalFeatureMatches.current?.openAppearance
                        if (jump == null) chartDisplay() else AppearanceSearchResults(jump)
                    }
                }
                val cacheGroup: @Composable () -> Unit = {
                    SettingsSection(toolsTitle, GuideTarget.SETTINGS_APPEARANCE, anchor = false) { caches() }
                }
                if (splitPage) {
                    when (form.tab) {
                        AppearanceTab.LAYOUT -> Unit // Handled by AppearancePanel.
                        AppearanceTab.GLOBAL -> appearanceGroup()
                        AppearanceTab.CACHE -> cacheGroup()
                    }
                } else if (LocalSettingsPage.current == GuideTarget.SETTINGS_APPEARANCE) {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val gap = Arrangement.spacedBy(16.dp)
                        if (!phone && maxWidth >= 600.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = gap) {
                                Column(Modifier.weight(1f), verticalArrangement = gap) {
                                    appearanceGroup()
                                }
                                Column(Modifier.weight(1.04f), verticalArrangement = gap) { chartGroup(); cacheGroup() }
                            }
                        } else Column(verticalArrangement = gap) {
                            appearanceGroup()
                            chartGroup()
                            cacheGroup()
                        }
                    }
                } else if (LocalSettingsPage.current == null) {
                    appearanceGroup()
                    chartGroup()
                    cacheGroup()
                }

                if (notificationsAvailable) SettingsSection("通知", GuideTarget.SETTINGS_NOTIFICATIONS) { LivePnlSwitch(runtime.livePnl) }

                if (localDemo) SettingsSection("本地模拟", GuideTarget.SETTINGS_DEMO) {
                    SettingsRow(if (paused) "继续模拟行情" else "暂停模拟行情", "模拟时间每秒推进 15 秒", if (paused) AppIcons.PlayArrow else AppIcons.Pause,
                        "settings-pause-demo", { runtime.paused.value = !paused })
                    SettingsRow("重置所有模拟账户", "清空本地模拟交易并恢复初始资金", AppIcons.DeleteSweep, "settings-reset-demo", onReset, destructive = true)
                }

                if (updates != null) SettingsSection("关于与更新", GuideTarget.SETTINGS_UPDATES) {
                    if (showFeature("settings-auto-update-check")) PreferenceRow(
                        headlineContent = { Text("启动时自动检查更新") },
                        supportingContent = { Text("发现新版本时弹窗提醒，可在这里关闭。") },
                        leadingContent = { Icon(AppIcons.Sync, contentDescription = null) },
                        trailingContent = { CompactSwitch(tradingPreferences.autoCheckUpdates, onCheckedChange = null, enabled = !savingTradingPreferences) },
                        modifier = Modifier.toggleable(tradingPreferences.autoCheckUpdates, enabled = !savingTradingPreferences, role = Role.Switch,
                            onValueChange = { enabled -> preferenceScope.launch {
                                if (runtime.tradingPreferences.setAutoCheckUpdates(enabled) && !enabled)
                                    runtime.startupUpdateRelease.value = null
                            } })
                            .testTag("settings-auto-update-check"),
                    )
                    if (showFeature("updates")) AppUpdateRows(updates, runtime.registry, busy)
                }

                SettingsSection("其他", GuideTarget.SETTINGS_OTHER, Modifier.testTag("settings-other-section")) {
                    if (onWorkspaceGuide != null) SettingsRow("新手引导", "重看主界面、设置和回放说明", AppIcons.Info,
                        "settings-interface-guide", { navigation.detail = SettingsDetail.GUIDES }, navigates = true)
                    if (showFeature(API_LOG_EXPORT_TAG)) LocalApiExportRow.current?.invoke()
                    if (showFeature(COPY_EXPORT_TAG)) copyExport?.invoke()
                    SettingsRow("活动记录", "查看当前账户的交易与操作记录", AppIcons.History, "open-activity", onActivity, navigates = true)
                        if (!phone) {
                            if (showFeature("settings-developers")) PreferenceRow(
                                headlineContent = { Text(reviewText("开发者", "Developers")) },
                                supportingContent = { Text("RedSTARCheng · XAU真爱粉") },
                                leadingContent = { Icon(AppIcons.Info, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                                modifier = Modifier.testTag("settings-developers"))
                            val invite = "https://discord.gg/9su9qkRX5"
                            val uri = androidx.compose.ui.platform.LocalUriHandler.current
                            var linkUnavailable by remember { mutableStateOf(false) }
                            SettingsRow(reviewText("Discord 社区", "Discord community"),
                                if (linkUnavailable) reviewText("请在浏览器打开 $invite", "Open $invite in your browser") else invite,
                                SettingsGlyph.group, "settings-discord", {
                                    linkUnavailable = runCatching { uri.openUri(invite) }.isFailure
                                }, navigates = true)
                        }
                }
            }
        }
    }
    InterfaceGuideHost(showSettingsGuide, settingsGuideSteps, "settings-guide-details", ::finishSettingsGuide, modifier) {
        val detail = navigation.detail
        if (detail == null) home.SaveableStateProvider("settings-home", categories)
        else Box(Modifier.fillMaxSize().testTag("settings-page")) {
            when (detail) {
                SettingsDetail.SHORTCUTS -> BoxWithConstraints(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxSize()) {
                        if (desktopReview && this@BoxWithConstraints.maxWidth >= 840.dp) {
                            Column(Modifier.width(260.dp).fillMaxHeight().background(colors.Shell)
                                .verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                Text("交易与风控", style = MaterialTheme.typography.titleMedium)
                                ReviewLabel(reviewText("键盘快捷键","Keyboard shortcuts"))
                                Text(reviewText("按 Esc 取消录入，Backspace 清除当前绑定。保存后生效。",
                                    "Esc cancels capture. Backspace clears the binding. Save to apply."), color = colors.Muted)
                                HorizontalDivider(color = colors.Border)
                                Text(reviewText("仅在图表获得焦点时执行交易快捷键。","Trading shortcuts require chart focus."), color = colors.Muted)
                            }
                        }
                        Box(Modifier.weight(1f)) { ShortcutEditor(runtime.tradingPreferences, navigation) }
                    }
                }
                SettingsDetail.RISK, SettingsDetail.LIMITS, SettingsDetail.COOLDOWN -> {
                    val original = remember { plugin to accountId }
                    if (copyLocked || tradingChild == null || plugin !== original.first || accountId != original.second) {
                        LaunchedEffect(Unit) { navigation.finish() }
                    } else CompositionLocalProvider(LocalPhoneRiskForm provides phone) {
                        when (detail) {
                            SettingsDetail.RISK -> AccountRiskSettings(runtime.accountRisk, plugin, tradingChild, busy, navigation)
                            SettingsDetail.COOLDOWN -> LossCooldownSettings(runtime.accountRisk, plugin, tradingChild, busy, navigation)
                            SettingsDetail.LIMITS -> AccountOrderLimitSettings(runtime.accountRisk, plugin, tradingChild, busy, navigation)
                        }
                    }
                }
                SettingsDetail.THEME -> ThemeEditor(runtime.theme, navigation)
                SettingsDetail.CANDLE_COLORS -> key(workspace) { ThemeEditor(runtime.theme, navigation, runtime.chartPreferences, workspace, openWorkspaces) }
                SettingsDetail.AXIS_COLORS -> if (form.editDetail) AxisColorEditor(form.display.axisColors, navigation,
                    bidAsk = form.draft.bidAsk, save = { form.display = form.display.copy(axisColors = it); true }, close = navigation::finish)
                else AxisColorEditor(appearance.axisColors, navigation, bidAsk = layoutAxis.bidAskLines,
                    save = { value -> runtime.chartPreferences.updateDisplay(workspace) { it.copy(axisColors = value) } },
                    saveAll = { value -> runtime.chartPreferences.updateDisplays(openWorkspaces) { it.copy(axisColors = value) } },
                    close = navigation::finish)
                SettingsDetail.DIVIDER -> TradingDayDividerEditor(runtime.chartPreferences, navigation, workspace, openWorkspaces,
                    form.takeIf { it.editDetail })
                SettingsDetail.TIME_ZONE -> ChartTimeZoneDialog("图表时区",
                    if (form.editDetail) form.display.chartTimeZone else appearance.chartTimeZone, marketTime,
                    "settings-timezone", onDismiss = navigation::finish, navigation = navigation,
                    onSelect = { zone ->
                        if (form.editDetail) { form.display = form.display.copy(chartTimeZone = zone); true }
                        else runtime.chartPreferences.updateDisplay(workspace) { it.copy(chartTimeZone = zone) }
                    })
                SettingsDetail.REPLAY_CACHE -> ReplayCacheEditor(runtime.replayHistory, navigation)
                SettingsDetail.GUIDES -> SettingsPane("新手引导", navigation) {
                    if (onWorkspaceGuide != null) SettingsRow("主界面导览", "自选、修改绑定合约、图表工具和工作区", AppIcons.ViewQuilt,
                        "settings-workspace-guide", { navigation.finish(); onWorkspaceGuide() }, navigates = true)
                    SettingsRow("设置界面导览", "账户连接、交易偏好、图表和更新", AppIcons.Settings,
                        "settings-settings-guide", { navigation.finish(); showSettingsGuide = true }, navigates = true)
                    if (onReplayGuide != null) SettingsRow("回放导览", "选择历史日期和使用回放控件", AppIcons.ReplayEntry,
                        "settings-replay-guide", { navigation.finish(); onReplayGuide() }, navigates = true)
                }
                SettingsDetail.SESSION -> SettingsPane("图表交易时段", navigation) {
                    Text("常规时段对所有品种统一采用芝加哥时间每天 08:30–15:15，并自动适配夏令时。秒线由 1 秒数据合成，分钟至日线由 1 分钟数据合成；历史深度取决于券商提供的数据。此设置不限制下单。", style = MaterialTheme.typography.bodySmall)
                    com.unitrading.app.ChartSession.entries.forEach { value ->
                        val selected = value == activeSession
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).optionSurface(selected).testTag("settings-chart-session-${value.name}").selectable(selected, role = Role.RadioButton, onClick = {
                            preferenceScope.launch {
                                val saved = runtime.chartPreferences.setChartSessionFor(activeChartId, value, enforceRange)
                                if (saved) navigation.finish()
                                else if (value == com.unitrading.app.ChartSession.REGULAR && plugin.chartFeed is RangeChartFeed &&
                                    activeChartId in runtime.chartPreferences.preferences.value.chartRangeTicks) {
                                    navigation.finish()
                                    showRangeRthNotice = true
                                }
                            }
                        }), verticalAlignment = Alignment.CenterVertically) { RadioButton(selected, onClick = null); Spacer(Modifier.width(12.dp)); Text(value.label) }
                    }
                }
                SettingsDetail.CHART_CACHE -> {
                    val candleCount by key(cacheProvider) { candleSettings.sizeFor(cacheProvider).collectAsState() }
                    var savingSize by remember { mutableStateOf(false) }
                    val valid = (countInput.toIntOrNull() ?: 0) in candleSettings.minimum..candleSettings.maximum
                    LaunchedEffect(cacheProvider) { candleSettings.refresh(cacheProvider) }
                    SettingsPane("图表 K 线缓存", navigation, !clearingCandles && !savingSize, scroll = false, saveAction = {
                        SettingsSave("candle-cache-count-save", valid && countInput.toIntOrNull() != candleCount && !savingSize && !clearingCandles) {
                            val amount = countInput.toIntOrNull() ?: return@SettingsSave
                            savingSize = true
                            preferenceScope.launch {
                                try {
                                    if (candleSettings.setSize(amount, cacheProvider)) countInput = amount.toString()
                                } finally { savingSize = false }
                            }
                        }
                    }) {
                        val english = language == UiLanguage.ENGLISH
                        fun t(cn: String, en: String) = if (english) en else cn
                        var query by remember(cacheProvider) { mutableStateOf("") }
                        var bySize by remember { mutableStateOf(true) }
                        DisplayOptions(CandleCacheProvider.entries, cacheProvider, "candle-cache-provider",
                            !savingSize && !clearingCandles, { it.label }, ::selectCacheProvider,
                            Modifier.fillMaxWidth().padding(horizontal = if (phone) 12.dp else 20.dp))
                        val shown = remember(cacheSymbols, cacheUsage, query, bySize) {
                            val found = cacheSymbols.filter { it.contains(query.trim(), ignoreCase = true) }
                            if (bySize) found.sortedByDescending { cacheUsage[it] ?: 0L } else found
                        }
                        val peak = (cacheUsage.values.maxOrNull() ?: 0L).coerceAtLeast(1L)
                        val chosen = if (clearAllCandles) cacheSymbols.toSet() else selectedSymbols.intersect(cacheSymbols.toSet())
                        val selection = when {
                            shown.none { it in chosen } -> ToggleableState.Off
                            shown.all { it in chosen } -> ToggleableState.On
                            else -> ToggleableState.Indeterminate
                        }
                        LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = if (phone) 12.dp else 20.dp)) {
                            if (cacheProvider == CandleCacheProvider.RITHMIC) item {
                                val active = (plugin as? com.unitrading.rithmic.RithmicBroker)
                                    ?: connectedPlugins.filterIsInstance<com.unitrading.rithmic.RithmicBroker>().firstOrNull()
                                if (active != null) {
                                    val states by active.reviewStatus.collectAsState()
                                    val filtered = states.filter { it.symbol.contains(query.trim(), ignoreCase = true) }
                                    Column(Modifier.padding(top = 12.dp).testTag("rithmic-review-status")) {
                                        Text(t("当前连接 · 分钟 K 线核对", "Current connection · Minute bar checks"),
                                            fontWeight = FontWeight.Bold)
                                        val good = filtered.sumOf { it.verified }
                                        val pending = filtered.sumOf { it.pending }
                                        val conflicts = filtered.sumOf { it.conflicts }
                                        val repaired = filtered.sumOf { it.repaired }
                                        Text(t("已核对 $good   待核对 $pending   异常 $conflicts   本次修复 $repaired",
                                            "Verified $good   Pending $pending   Conflicts $conflicts   Repaired $repaired"),
                                            style = MaterialTheme.typography.bodySmall, color = colors.Muted)
                                        filtered.filter { it.conflicts > 0 }.forEach {
                                            Text("${it.symbol} · ${it.timeframe.seconds / 60}m   " +
                                                t("异常 ${it.conflicts} 根", "${it.conflicts} conflicts"),
                                                color = colors.Loss, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                            }
                            item {
                                Column(Modifier.padding(top = 14.dp).fillMaxWidth().background(colors.Raised, RoundedCornerShape(12.dp))
                                    .padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(t("缓存上限","Cache limit"), Modifier.weight(1f), fontWeight = FontWeight.Bold)
                                        Text(t("重新连接后生效","On reconnect"), color = colors.Accent, style = MaterialTheme.typography.labelSmall)
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedTextField(countInput, { countInput = it.filter(Char::isDigit).take(6) },
                                            shape = RoundedCornerShape(8.dp), colors = settingsFieldColors(), enabled = !savingSize,
                                            isError = !valid, suffix = { Text(t("根","bars")) }, singleLine = true,
                                            modifier = Modifier.weight(1f).testTag("candle-cache-count-input"))
                                    }
                                    val range = "${candleSettings.minimum}–${candleSettings.maximum}"
                                    Text(t("每个品种、周期和时段分别计算，范围 $range 根。向左加载历史时按需增加。",
                                        "Per symbol, interval and session. $range bars, loaded on demand."),
                                        color = if (valid) colors.Muted else colors.Loss, style = MaterialTheme.typography.bodySmall)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(t("本机占用  ","Storage  ") + candleCacheSizeLabel(cacheUsage.values.sum()),
                                        Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                                    TextButton({ bySize = !bySize }, Modifier.testTag("candle-cache-sort")) {
                                        Text(if (bySize) t("按占用排序 ↓","Size ↓") else t("按名称排序 ↑","Name ↑"))
                                    }
                                }
                                PanelSearch(query, t("搜索品种代码","Search symbols"), "candle-cache-search") { query = it }
                                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).triStateToggleable(selection,
                                    enabled = shown.isNotEmpty() && !clearingCandles, role = Role.Checkbox, onClick = {
                                        selectedSymbols = if (selection == ToggleableState.On) chosen - shown.toSet() else chosen + shown
                                        clearAllCandles = query.isBlank() && selectedSymbols.size == cacheSymbols.size
                                    }).testTag("candle-cache-select-all"), verticalAlignment = Alignment.CenterVertically) {
                                    TriStateCheckbox(selection, onClick = null)
                                    Text(if (query.isBlank()) t("全部品种","All symbols") else t("全部搜索结果","All matches"),
                                        Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.labelLarge)
                                    Text(t("占用空间","Size"), color = colors.Muted, style = MaterialTheme.typography.labelMedium)
                                }
                                if (shown.isEmpty()) Text(t("没有匹配的品种","No symbols found"), color = colors.Muted)
                            }
                            items(shown, key = { it }) { symbol ->
                                val bytes = cacheUsage[symbol] ?: 0L
                                val checked = symbol in chosen
                                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .background(if (checked) colors.Selection else colors.Surface, RoundedCornerShape(6.dp))
                                    .toggleable(checked, enabled = !clearingCandles, role = Role.Checkbox, onValueChange = {
                                        clearAllCandles = false
                                        selectedSymbols = if (it) chosen + symbol else chosen - symbol
                                    }).testTag("candle-cache-symbol-$symbol"), verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(checked, onCheckedChange = null)
                                    Text(symbol, Modifier.weight(1f).padding(horizontal = 8.dp), fontWeight = FontWeight.SemiBold)
                                    if (!phone) LinearProgressIndicator(progress = { bytes.toFloat() / peak },
                                        modifier = Modifier.width(108.dp).height(4.dp), color = colors.Accent, trackColor = colors.Border)
                                    Text(candleCacheSizeLabel(bytes), Modifier.width(98.dp), textAlign = androidx.compose.ui.text.style.TextAlign.End,
                                        color = colors.Muted, style = MaterialTheme.typography.bodySmall)
                                }
                                DividerLine()
                            }
                        }
                        candleError?.let { Text(it, color = colors.Loss, style = MaterialTheme.typography.bodySmall) }
                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(t("已选 ${chosen.size} 项","Selected ${chosen.size}") + " · " +
                                candleCacheSizeLabel(chosen.sumOf { cacheUsage[it] ?: 0L }), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                            TextButton({ selectedSymbols = chosen; confirmCleanCandles = true }, enabled = chosen.isNotEmpty() && !clearingCandles && !savingSize,
                                shape = RoundedCornerShape(8.dp), colors = ButtonDefaults.textButtonColors(contentColor = colors.Loss,
                                    containerColor = colors.Loss.copy(alpha = .08f)), modifier = Modifier.testTag("candle-cache-delete")) {
                                Icon(AppIcons.Delete, null, Modifier.size(17.dp))
                                Text(t("清理所选","Clear selected"))
                            }
                        }
                    }
                }
                SettingsDetail.ORDER_LAYOUT -> SettingsPane("下单界面", navigation, !savingTradingPreferences, "settings-order-layout-close") {
                    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        OrderPanelLayout.entries.filter { it.availableOn(phone) }.forEach { layout ->
                            val selected = layout == orderLayout
                            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).optionSurface(selected)
                                .selectable(selected, enabled = !savingTradingPreferences, role = Role.RadioButton) {
                                    preferenceScope.launch {
                                        if (runtime.tradingPreferences.setOrderPanelLayout(layout)) navigation.finish()
                                    }
                                }.testTag("settings-order-layout-${layout.name}").padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                RadioButton(selected, onClick = null, enabled = !savingTradingPreferences)
                                Column(Modifier.weight(1f)) {
                                    Text(layout.label, style = MaterialTheme.typography.bodyLarge, color = scheme.onSurface)
                                    Text(layout.summary, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        tradingPreferencesError?.let { Text(it, color = colors.Loss, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
    }
    if (showRangeRthNotice) RangeRthNotice { showRangeRthNotice = false }
    if (confirmCleanCandles) {
        val count = selectedSymbols.size
        val title = reviewText("清理 ${cacheProvider.label} 下 $count 个品种的缓存？",
            "Clear ${cacheProvider.label} cache for $count ${if (count == 1) "symbol" else "symbols"}?")
        val amount = (if (clearAllCandles) (if (language == UiLanguage.ENGLISH) "All symbols" else "全部品种")
            else selectedSymbols.sorted().joinToString("、")) + " · " + candleCacheSizeLabel(selectedSymbols.sumOf { cacheUsage[it] ?: 0L })
        val hint = if (language == UiLanguage.ENGLISH)
            "Also clears linked contracts across all intervals, sessions and Range charts. Open ${cacheProvider.label} charts will reload. Replay records are unchanged."
            else "同时清理关联连续合约和当前月份的各周期、时段及 Range 缓存。已打开的 ${cacheProvider.label} 图表会重新加载，回放记录不受影响。"
        val label = if (clearingCandles) "正在清理…" else "确认清理"
        val clear: () -> Unit = {
            preferenceScope.launch {
                clearingCandles = true
                try {
                    if (runtime.clearCandleCache(if (clearAllCandles) null else selectedSymbols, cacheProvider, plugin.descriptor.id)) {
                        selectedSymbols = emptySet()
                        clearAllCandles = false
                        confirmCleanCandles = false
                    }
                } finally { clearingCandles = false }
            }
        }
        if (workspaceDialogs) {
            ActionDialog(title, AppIcons.DeleteSweep, label, { confirmCleanCandles = false }, clear,
                danger = true, tag = "candle-cache-confirm-delete", busy = clearingCandles) {
                ReviewSummary(amount)
                Text(hint, color = colors.Muted)
                candleError?.let { Text(it, color = colors.Loss, style = MaterialTheme.typography.bodySmall) }
            }
        } else AlertDialog(
            onDismissRequest = { if (!clearingCandles) confirmCleanCandles = false },
            shape = RoundedCornerShape(16.dp), containerColor = colors.Surface, title = { Text(title) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(amount)
                Text(hint)
                candleError?.let { Text(it, color = colors.Loss, style = MaterialTheme.typography.bodySmall) }
            } },
            confirmButton = { Button(shape = RoundedCornerShape(8.dp), colors = ButtonDefaults.buttonColors(containerColor = colors.Loss),
                onClick = clear, enabled = !clearingCandles, modifier = Modifier.testTag("candle-cache-confirm-delete")) { Text(label) } },
            dismissButton = { TextButton(enabled = !clearingCandles, onClick = { confirmCleanCandles = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun ApplyCurrentSetting(tag: String, current: Any, apply: suspend () -> Boolean) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var success by remember(current) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(success) {
        if (success == true) {
            kotlinx.coroutines.delay(1600)
            success = null
        }
    }
    TextButton({
        if (!busy) {
            busy = true
            scope.launch {
                try { success = apply() } finally { busy = false }
            }
        }
    }, modifier = Modifier.testTag(tag), enabled = !busy, contentPadding = PaddingValues(horizontal = 5.dp)) {
        val text = when (success) {
            true -> reviewText("已应用", "Applied")
            false -> reviewText("重试", "Retry")
            null -> reviewText("应用到全部", "Apply to all")
        }
        Text(text, style = MaterialTheme.typography.labelMedium, color = if (success == false) TradingColors.Loss else TradingColors.Brand)
    }
}

@Composable
private fun TradingDayDividerEditor(controller: ChartPreferencesController, navigation: SettingsNavigation, workspace: String,
    openWorkspaces: Set<String>, form: AppearanceForm?) {
    val saved by controller.preferences.collectAsState()
    var draft by remember(workspace) { mutableStateOf((form?.display ?: saved.displayFor(workspace)).tradingDayDivider) }
    var saving by remember { mutableStateOf(false) }
    val error by controller.error.collectAsState()
    val scope = rememberCoroutineScope()
    val colors = TradingColors
    val color = parseHexColor(draft.color) ?: colors.Muted
    val valid = runCatching { draft.validate() }.isSuccess
    fun commit(ids: Set<String>) {
        if (!valid || saving) return
        if (form != null) {
            form.display = form.display.copy(tradingDayDivider = draft)
            navigation.finish()
            return
        }
        saving = true
        scope.launch {
            try { if (controller.updateDisplays(ids) { it.copy(tradingDayDivider = draft) }) navigation.finish() }
            finally { saving = false }
        }
    }
    SettingsPane("交易日分割线", navigation, !saving, applyToAll = if (form == null) ({ commit(openWorkspaces) }) else null, applyEnabled = valid && !saving,
        saveAction = { SettingsSave("trading-day-divider-save", valid && !saving) { commit(setOf(workspace)) } }) {
        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().align(Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(draft.visible, role = Role.Switch, onValueChange = { draft = draft.copy(visible = it) })
                .testTag("trading-day-divider-visible"), verticalAlignment = Alignment.CenterVertically) {
                Text("显示交易日分割线", Modifier.weight(1f))
                CompactSwitch(draft.visible, onCheckedChange = null)
            }
            LineStylePicker(draft.line, "trading-day-divider-width", "trading-day-divider-pattern") {
                draft = draft.copy(line = it)
            }
            Canvas(Modifier.fillMaxWidth().height(34.dp).background(colors.Chart, MaterialTheme.shapes.small)) {
                drawLine(color, Offset(16.dp.toPx(), center.y), Offset(size.width - 16.dp.toPx(), center.y),
                    strokeWidth = draft.line.width.dp.toPx(), pathEffect = indicatorLineEffect(draft.line))
            }
            ColorValueRow("颜色", draft.color, color, "trading-day-divider-color", onValue = {
                draft = draft.copy(color = it)
            })
            ColorControls(color, "divider") { draft = draft.copy(color = colorHex(it)) }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/**
 * What skipping the confirmations does. It applies to every account, but a trading key only trades where the selected
 * sub-account does not size its orders from a stop: under such [brackets] a key opens the order panel, confirmations or not.
 */
internal fun skipConfirmationSummary(brackets: AccountBrackets = AccountBrackets()): String =
    "所有账户：下单、平仓、撤单直接提交；图表拖动改单松手生效；" +
        if (brackets.sizingRisk != null) "当前子账户按风险计算手数，开启键盘下单时按键只打开下单栏，不会直接下单。" else "开启键盘下单时按键即成交。"

/** Key bindings are listed in the editor. Keep the account-specific order safeguards here. */
internal fun keyboardTradingSummary(preferences: TradingPreferences, brackets: AccountBrackets = AccountBrackets()): String {
    if (brackets.sizingRisk != null) return "仅图表获得焦点时响应。按风险计算手数时，开仓快捷键只打开下单栏，需先填写止损价。"
    return "仅图表获得焦点时响应。数量取下单面板。" +
        (if (brackets.enabled) "开仓单按当前子账户的金额设置自动附加止损止盈。" else "开仓单不带止损止盈。") +
        if (preferences.skipConfirmation) "已跳过常规交易确认。" else "下单前需要确认。"
}

@Composable
private fun Modifier.optionSurface(selected: Boolean): Modifier {
    val colors = TradingColors
    val shape = MaterialTheme.shapes.small
    return clip(shape).background(if (selected) colors.Selection else colors.Surface)
        .border(1.dp, if (selected) colors.Accent else colors.Border, shape).padding(horizontal = 12.dp)
}

@Composable
internal fun PreferenceRow(
    headlineContent: @Composable () -> Unit, supportingContent: (@Composable () -> Unit)?,
    leadingContent: @Composable () -> Unit, trailingContent: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = TradingColors
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val compact = (LocalSettingsPage.current == GuideTarget.SETTINGS_TRADING ||
        LocalSettingsPage.current == GuideTarget.SETTINGS_APPEARANCE) && desktopReview && !LocalTabletWorkspace.current
    val divider = if (compact) Modifier.drawBehind {
        drawLine(colors.Border.copy(alpha = .6f), Offset(14.dp.toPx(), size.height), Offset(size.width - 14.dp.toPx(), size.height))
    } else Modifier
    Row(modifier.fillMaxWidth().heightIn(min = if (compact) 50.dp else 58.dp).hoverable(hover).then(divider)
        .background(if (hovered) colors.Shell else Color.Transparent).padding(horizontal = 14.dp, vertical = if (compact) 5.dp else 9.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(32.dp).background(colors.Shell, RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
            Box(Modifier.size(20.dp)) { CompositionLocalProvider(LocalContentColor provides colors.Muted, content = leadingContent) }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            CompositionLocalProvider(LocalContentColor provides colors.Ink) {
                ProvideTextStyle(MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), headlineContent)
            }
            if (supportingContent != null) CompositionLocalProvider(LocalContentColor provides colors.Muted) {
                ProvideTextStyle(MaterialTheme.typography.bodySmall, supportingContent)
            }
        }
        if (trailingContent != null) CompositionLocalProvider(LocalContentColor provides colors.Muted, content = trailingContent)
    }
}

internal fun UiLanguage.optionLabel(current: UiLanguage): String = when {
    this == UiLanguage.ENGLISH -> "English"
    current == UiLanguage.ENGLISH -> "Chinese"
    else -> "简体中文"
}

@Composable
internal fun <T : Enum<T>> DisplayOptions(
    options: List<T>, selected: T, tag: String, enabled: Boolean, label: (T) -> String,
    onSelect: (T) -> Unit, modifier: Modifier,
) {
    val colors = TradingColors
    Row(modifier.selectableGroup().background(colors.Surface, RoundedCornerShape(12.dp))
        .border(1.dp, colors.Border, RoundedCornerShape(12.dp)).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        options.forEach { option ->
            val active = selected == option
            val ink = if (active) colors.OnBrand else colors.Muted
            Row(Modifier.weight(1f).heightIn(min = LocalOptionHeight.current).clip(RoundedCornerShape(9.dp))
                .background(if (active) colors.Brand else Color.Transparent)
                .testTag("$tag-${option.name}")
                .selectable(active, enabled, role = Role.RadioButton) { if (!active) onSelect(option) }
                .padding(horizontal = 6.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically) {
                if (active && options.size < 3) Icon(AppIcons.Check, null, Modifier.size(16.dp), tint = ink)
                Text(label(option), style = MaterialTheme.typography.labelLarge, color = ink)
            }
        }
    }
}

@Composable
internal fun ChartSamplingRow(
    settings: com.unitrading.chart.ChartSamplingSettings,
    select: (com.unitrading.chart.ChartSampling) -> Unit,
) {
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    val hint = when {
        settings.failed -> if (english) "Could not save. Previous setting kept." else "保存失败，已保留原设置。"
        english -> "1× uses native pixels. Large charts may use a lower scale to limit memory."
        else -> "1× 为原生画质。倍率越高，渲染开销越大。大图表可能自动降档。"
    }
    DisplaySetting(if (english) "Chart supersampling" else "图表超采样", SettingsGlyph.sample,
        com.unitrading.chart.ChartSampling.entries, settings.selected, "settings-chart-sampling",
        !settings.saving, hint = hint, label = { it.label }, onSelect = select)
}

@Composable
private fun <T : Enum<T>> DisplaySetting(
    title: String, icon: ImageVector, options: List<T>, selected: T, tag: String, enabled: Boolean,
    hint: String? = null, label: (T) -> String, onSelect: (T) -> Unit,
) {
    if (!showFeature(tag)) return
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Four percentages need more room than a two-way switch, particularly at 110%.
        val choiceWidth = if (options.size >= 4) 256.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.25f) else 218.dp
        val inline = maxWidth >= maxOf(500.dp, choiceWidth + 240.dp)
        val choice: @Composable (Modifier) -> Unit = { modifier ->
            DisplayOptions(options, selected, tag, enabled, label, onSelect, modifier)
        }
        Column(Modifier.fillMaxWidth()) {
            PreferenceRow(headlineContent = { Text(title) },
                supportingContent = if (hint == null) null else { { Text(hint) } },
                leadingContent = { Icon(icon, null) },
                trailingContent = if (inline) { { choice(Modifier.width(choiceWidth)) } } else null,)
            if (!inline) choice(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp))
        }
    }
}

// The guide can point at individual sections even when they share a navigation entry.
private val GuideTarget.settingsPage: GuideTarget get() = when (this) {
    GuideTarget.SETTINGS_LOGINS -> GuideTarget.SETTINGS_ACCOUNT
    GuideTarget.SETTINGS_RISK -> GuideTarget.SETTINGS_TRADING
    GuideTarget.SETTINGS_LAYOUT -> GuideTarget.SETTINGS_APPEARANCE
    else -> this
}
private fun searchKey(text: String) = text.lowercase().filter { it.isLetterOrDigit() }
    .replace("快捷鍵", "快捷键").replace("手數", "手数").replace("品種", "品种")

private class FeatureMatches(input: String, private val language: UiLanguage) {
    private val terms = input.split(Regex("""\s+""")).map(::searchKey).filter(String::isNotEmpty)
    val groups = mutableSetOf<String>()
    val tags = mutableSetOf<String>()
    private var current = ""
    private var groupAliases = ""
    var openAppearance: ((String) -> Unit)? = null

    fun group(title: String, aliases: String = "", features: FeatureMatches.() -> Unit) {
        current = title
        groupAliases = aliases
        features()
    }

    fun feature(tag: String, keywords: String) {
        val key = searchKey("$current ${language.render(current)} $groupAliases $keywords")
        if (terms.isNotEmpty() && terms.all { it in key }) {
            groups.add(current)
            tags.add(tag)
        }
    }
}

private val LocalFeatureMatches = staticCompositionLocalOf<FeatureMatches?> { null }
@Composable private fun showFeature(tag: String) = LocalFeatureMatches.current?.tags?.contains(tag) != false

private val LocalSettingsPage = staticCompositionLocalOf<GuideTarget?> { null }

@Composable
private fun SettingsLayout(
    steps: List<GuideStep>, dialog: Boolean, modifier: Modifier, findFeatures: (String) -> FeatureMatches,
    startOnAppearance: Boolean, splitAppearance: Boolean, revealAppearance: (String) -> Unit,
    appearancePanel: @Composable (Modifier, @Composable ColumnScope.() -> Unit) -> Unit,
    appearanceFooter: @Composable () -> Unit, content: @Composable ColumnScope.() -> Unit,
) {
    val colors = TradingColors
    val landscape = LocalPhoneWide.current
    var selected by rememberSaveable(landscape) {
        mutableStateOf(when {
            landscape -> GuideTarget.SETTINGS_TRADING
            startOnAppearance -> GuideTarget.SETTINGS_APPEARANCE
            else -> GuideTarget.SETTINGS_ACCOUNT
        })
    }
    val guidePage = LocalGuideAnchors.current?.activeTarget?.settingsPage
    LaunchedEffect(guidePage) { if (guidePage != null) selected = guidePage }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val tablet = dialog && LocalTabletWorkspace.current
        val wide = landscape || desktopPanel && maxWidth >= 660.dp ||
            tablet && maxWidth >= 660.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val paged = landscape || tablet || desktopPanel && (dialog || maxWidth >= 500.dp)
        val sidebarWidth = if (landscape) (maxWidth*.29f).coerceIn(149.dp,249.dp) else if (LocalLanguage.current == UiLanguage.ENGLISH && maxWidth >= 780.dp) 220.dp else 184.dp
        var query by rememberSaveable { mutableStateOf("") }
        val search = (landscape || desktopReview || tablet) && guidePage == null
        val words = if (search) query.trim() else ""
        val matches = if (words.isEmpty()) null else findFeatures(words)
        if (splitAppearance && matches != null) matches.openAppearance = { tag ->
            selected = GuideTarget.SETTINGS_APPEARANCE
            query = ""
            revealAppearance(tag)
        }
        val desktopRisk = desktopReview && !tablet && !LocalTabletWorkspace.current && LocalRiskMembership.current != null
        // The guide and search still target the risk section within Trading & risk.
        val choices = steps.filter { it.targets.first() == it.targets.first().settingsPage }
        val active = if (!paged || matches != null) null else guidePage ?: selected.takeIf { target ->
            choices.any { it.targets.first() == target }
        } ?: GuideTarget.SETTINGS_ACCOUNT
        val usePanel = splitAppearance && active == GuideTarget.SETTINGS_APPEARANCE && guidePage == null
        val tabs: @Composable () -> Unit = {
            choices.forEach { step ->
                val target = step.targets.first()
                val chosen = target == active
                val size = if (wide) Modifier.fillMaxWidth() else Modifier
                Row(size.heightIn(min = if(landscape) 38.dp else if (tablet) 48.dp else 42.dp).clip(RoundedCornerShape(8.dp))
                    .background(if (chosen) colors.Selection else Color.Transparent)
                    .menuFeedback(enabled = !chosen)
                    .testTag("settings-nav-${target.name}")
                    .selectable(chosen, role = Role.Tab) { selected = target; query = "" }
                    .padding(horizontal = if(landscape) 8.dp else 12.dp, vertical = if(landscape) 6.dp else 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (wide) {
                        val icon = when (target) {
                            GuideTarget.SETTINGS_ACCOUNT -> AppIcons.AccountCircle
                            GuideTarget.SETTINGS_TRADING -> AppIcons.OrderEntry
                            GuideTarget.SETTINGS_APPEARANCE -> AppIcons.Palette
                            GuideTarget.SETTINGS_UPDATES -> AppIcons.Info
                            GuideTarget.SETTINGS_NOTIFICATIONS -> AppIcons.Notifications
                            GuideTarget.SETTINGS_DEMO -> AppIcons.ReplayEntry
                            else -> AppIcons.Tune
                        }
                        Icon(icon, null, Modifier.size(18.dp), tint = if (chosen) colors.Accent else colors.Muted)
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(when {
                        target == GuideTarget.SETTINGS_OTHER && desktopRisk -> reviewText("数据与导览", "Data & guides")
                        target == GuideTarget.SETTINGS_OTHER -> "更多"
                        else -> step.title
                    },
                        color = if (chosen) colors.Accent else colors.Muted,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal))
                }
            }
        }
        Column(Modifier.fillMaxWidth()) {
            if (search && !landscape) Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                PanelSearch(query, reviewText("搜索设置，如手数、快捷键、K 线颜色", "Search settings, e.g. lots, shortcuts or candle colors"),
                    "settings-search") { query = it }
            }
            if (paged && !wide) Row(Modifier.fillMaxWidth().background(colors.Shell).horizontalScroll(rememberScrollState())
                .selectableGroup().padding(6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) { tabs() }
            Row(Modifier.fillMaxWidth().weight(1f)) {
                if (wide) {
                    if(landscape) Column(Modifier.width(sidebarWidth).fillMaxHeight().background(colors.Shell).padding(horizontal=10.dp)) {
                        var find by rememberSaveable { mutableStateOf(false) }
                        Row(Modifier.fillMaxWidth().height(46.dp),verticalAlignment=Alignment.CenterVertically) {
                            if(find) Box(Modifier.weight(1f)) {
                                PanelSearch(query, reviewText("搜索设置","Search"),"settings-search") { query=it }
                            } else WideLabel(reviewText("设置","Settings"),Modifier.weight(1f).padding(start=8.dp),17,bold=true)
                            IconButton({find=!find;query=""},Modifier.size(34.dp)) {
                                Icon(if(find)AppIcons.Close else AppIcons.Search,reviewText("搜索设置","Search"),Modifier.size(18.dp))
                            }
                        }
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).selectableGroup(),
                            verticalArrangement=Arrangement.spacedBy(2.dp)){tabs()}
                    } else Column(Modifier.width(sidebarWidth).fillMaxHeight().background(colors.Shell)
                        .verticalScroll(rememberScrollState()).padding(12.dp).selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(3.dp)) { tabs() }
                    VerticalDivider(color = colors.Border)
                }
                // Each category starts at the top of its own scroll area.
                if (matches != null && matches.tags.isEmpty()) Box(Modifier.weight(1f).padding(18.dp)) {
                    Text(reviewText("没有匹配的设置","No matching settings"), color = colors.Muted)
                } else CompositionLocalProvider(LocalSettingsPage provides active, LocalFeatureMatches provides matches) {
                    key(active, words) {
                        if (usePanel) appearancePanel(Modifier.weight(1f), content)
                        else Column(Modifier.weight(1f).verticalScroll(rememberScrollState())
                            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(if(landscape) 10.dp else 20.dp), content = content)
                    }
                }
            }
            if (usePanel) appearanceFooter()
        }
    }
}

@Composable
private fun RiskAccountPicker(plugin: BrokerPlugin, account: AccountInfo, plugins: List<BrokerPlugin>, busy: Boolean, onAccount: (String) -> Unit) {
    val picker = LocalCopyAccountSelection.current
    val names = LocalAccountAliases.current
    val colors = TradingColors
    val shape = RoundedCornerShape(7.dp)
    var open by remember(plugin, account.id) { mutableStateOf(false) }
    val enabled = !busy && picker?.enabled != false
    Box {
        Row(Modifier.heightIn(min = 34.dp).clip(shape).border(1.dp, colors.Border, shape).testTag("risk-account-context")
            .clickable(enabled, role = Role.Button) { open = true }.padding(horizontal = 9.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (plugin.descriptor.environment.live) reviewText("实盘", "LIVE") else reviewText("模拟", "SIM"),
                color = if (plugin.descriptor.environment.live) colors.Loss else colors.Accent, style = MaterialTheme.typography.labelMedium)
            Text(listOf(names.account(plugin.descriptor.id, account), names.login(plugin.descriptor), account.id, account.currency)
                .distinct().joinToString(" · "),
                Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelMedium, color = colors.Ink,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Icon(AppIcons.ExpandMore, null, Modifier.size(16.dp), colors.Muted)
        }
        WorkspaceDropdown(open && enabled, { open = false }, containerColor = colors.Surface) {
            Text(reviewText("切换当前交易账户", "Switch trading account"), Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                style = MaterialTheme.typography.labelMedium, color = colors.Muted)
            for (login in if (picker == null) listOf(plugin) else plugins) {
                val catalog by login.catalog.collectAsState()
                for (child in catalog.accounts.filterNot { it.readOnly }) {
                    val id = login.descriptor.id
                    val active = login === plugin && account.id == child.id
                    WorkspaceMenuItem(text = {
                        Column {
                            Text(listOf(names.account(id, child), child.id).distinct().joinToString(" · "), style = MaterialTheme.typography.labelLarge)
                            Text(names.login(login.descriptor) + " · " + login.descriptor.environment.badgeLabel(),
                                color = if (login.descriptor.environment.live) colors.Loss else colors.Muted, style = MaterialTheme.typography.labelSmall)
                        }
                    }, onClick = {
                        open = false
                        if (!active && enabled) {
                            if (login === plugin) onAccount(child.id) else picker?.select?.invoke(id, child.id)
                        }
                    }, checked = active, trailingIcon = { if (active) Icon(AppIcons.Check, null, Modifier.size(16.dp), colors.Accent) },
                        modifier = Modifier.testTag("risk-account-$id-${child.id}"))
                }
            }
        }
    }
}

@Composable
private fun SettingsSection(title: String, guideTarget: GuideTarget, modifier: Modifier = Modifier, anchor: Boolean = true,
    trailing: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    if (LocalFeatureMatches.current?.groups?.contains(title) == false) return
    val page = LocalSettingsPage.current
    val landscape=LocalPhoneWide.current
    if (page != null && page != guideTarget.settingsPage) return
    val colors = TradingColors
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (trailing != null) Icon(AppIcons.Rule, null, Modifier.padding(end = 6.dp).size(17.dp), colors.Accent)
            Text(title, Modifier.padding(start = 2.dp)
                .then(if (anchor) Modifier.guideAnchor(guideTarget, revealInScroll = true) else Modifier).semantics { heading() },
                color = colors.Ink, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleSmall)
            if (trailing != null) {
                Spacer(Modifier.width(12.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { trailing() }
            }
        }
        if (landscape) {
            HorizontalDivider(color=colors.Border)
            Column(content=content)
        } else Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), color = colors.Surface,
            border = BorderStroke(1.dp, colors.Border)) {
            Column(content = content)
        }
    }
}

private fun settingsGuideStep(title: String, text: String, target: GuideTarget) = GuideStep(title, text, listOf(target))

/** One settings entry. [navigates] marks rows that open another page, the only ones with a chevron. */
@Composable
internal fun SettingsRow(
    title: String, subtitle: String, icon: ImageVector, tag: String, onClick: () -> Unit,
    enabled: Boolean = true, destructive: Boolean = false, navigates: Boolean = false, trailing: (@Composable () -> Unit)? = null,
) {
    if (!showFeature(tag) && !tag.startsWith("update-")) return
    val scheme = MaterialTheme.colorScheme
    val tint = if (!enabled) scheme.onSurface.copy(alpha = .38f) else if (destructive) scheme.error else scheme.onSurfaceVariant
    PreferenceRow(
        headlineContent = { Text(title, color = if (!enabled) scheme.onSurface.copy(alpha = .38f) else if (destructive) scheme.error else scheme.onSurface) },
        supportingContent = { Text(subtitle) },
        leadingContent = { Icon(icon, contentDescription = null, tint = tint) },
        trailingContent = if (trailing == null && !navigates) null else { {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                trailing?.invoke()
                if (navigates) Icon(AppIcons.ChevronRight, contentDescription = null,
                    modifier = if (workspaceMenus) Modifier.size(17.dp) else Modifier, tint = tint)
            }
        } },
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick).testTag(tag),
    )
}

// Search also accepts a provider and the cache name typed together, e.g. Rithmic缓存.
private val candleCacheAliases = (CandleCacheProvider.entries.map { it.label } + "TDV").joinToString(" ") {
    "$it 缓存 $it K线缓存 $it 图表 K线缓存 $it cache"
}

@Composable
private fun CandleCacheSettingsRow(settings: CandleCacheSettings, onOpen: (CandleCacheProvider) -> Unit) {
    val colors = TradingColors
    @Composable
    fun ProviderButton(provider: CandleCacheProvider, modifier: Modifier) {
        val limit by settings.sizeFor(provider).collectAsState()
        val tag = if (provider == CandleCacheProvider.TRADOVATE) "settings-candle-cache" else "settings-candle-cache-${provider.name}"
        Row(modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp)).background(colors.Shell)
            .clickable(role = Role.Button) { onOpen(provider) }.testTag(tag).padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(provider.label, color = colors.Ink, fontWeight = FontWeight.Medium)
                Text(reviewText("上限 $limit 根", "$limit bars max"), style = MaterialTheme.typography.labelSmall)
            }
            Icon(AppIcons.ChevronRight, null, Modifier.size(14.dp))
        }
    }
    PreferenceRow(
        headlineContent = { Text("图表 K 线缓存") },
        leadingContent = { Icon(SettingsGlyph.cache, null) },
        supportingContent = {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val gap = Arrangement.spacedBy(6.dp)
                if (maxWidth >= 220.dp * LocalDensity.current.fontScale) {
                    Row(horizontalArrangement = gap) {
                        CandleCacheProvider.entries.forEach { ProviderButton(it, Modifier.weight(1f)) }
                    }
                } else Column(verticalArrangement = gap) {
                    CandleCacheProvider.entries.forEach { ProviderButton(it, Modifier.fillMaxWidth()) }
                }
            }
        },
    )
}

@Composable
private fun ReplayCacheSettingsRow(cache: ReplayHistoryCache, onOpen: () -> Unit) {
    val limit by cache.limit.collectAsState()
    val detail = limit?.let { "每品种、周期最多 $it 根" } ?: "按券商可用范围保留"
    SettingsRow("回放 K 线缓存", "$detail · 查看占用与清理", SettingsGlyph.replay, "settings-replay-cache",
        onOpen, navigates = true)
}

@Composable
private fun ReplayCacheEditor(cache: ReplayHistoryCache, navigation: SettingsNavigation) {
    val limit by cache.limit.collectAsState()
    val usage by cache.usage.collectAsState()
    val error by cache.error.collectAsState()
    var countInput by remember { mutableStateOf(limit?.toString().orEmpty()) }
    var deleting by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val count = countInput.toIntOrNull()
    val valid = countInput.isEmpty() || count != null && count > 0
    LaunchedEffect(cache) { cache.refresh() }

    SettingsPane("回放 K 线缓存", navigation, !busy, saveAction = {
        SettingsSave("replay-cache-count-save", !busy && valid && (count != limit || error != null)) {
            busy = true
            scope.launch {
                try { if (cache.setLimit(count)) countInput = cache.limit.value?.toString().orEmpty() }
                finally { busy = false }
            }
        }
    }) {
        Column(Modifier.fillMaxWidth().testTag("replay-cache-settings"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("券商补齐的数据按登录、品种和周期写入 KXZ 回放缓存。根数上限和清理操作只应用于这部分数据。",
                style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(countInput, { countInput = it.filter { digit -> digit in '0'..'9' }.take(10) },
                    shape = MaterialTheme.shapes.small, colors = settingsFieldColors(),
                    label = { Text("缓存根数") }, placeholder = { Text("默认") }, singleLine = true,
                    enabled = !busy, isError = !valid, modifier = Modifier.weight(1f).testTag("replay-cache-count-input"))
            }
            if (!valid) Text("请输入大于 0 的有效根数。", color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            Text("本机回放缓存", style = MaterialTheme.typography.titleSmall)
            if (usage.isEmpty()) Text("当前没有回放缓存。", style = MaterialTheme.typography.bodySmall)
            for ((symbol, bytes) in usage) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(symbol, Modifier.weight(1f))
                    Text(candleCacheSizeLabel(bytes), color = TradingColors.Muted)
                    TextButton(onClick = { deleting = symbol }, enabled = !busy,
                        colors = if (workspaceDialogs) ButtonDefaults.textButtonColors(contentColor = TradingColors.Loss)
                            else ButtonDefaults.textButtonColors(),
                        modifier = Modifier.testTag("replay-cache-delete-$symbol")) { Text("清理") }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
    deleting?.let { symbol ->
        ActionDialog("清理 $symbol 的回放缓存", AppIcons.DeleteSweep, "清理",
            onDismiss = { deleting = null }, onAction = {
                deleting = null
                busy = true
                scope.launch {
                    try { cache.clear(symbol) }
                    finally { busy = false }
                }
            }, danger = true, tag = "replay-cache-confirm-delete", busy = busy) {
            Text("清理该品种在本机保存的全部回放周期。下次回放将重新向券商请求。")
        }
    }
}

private fun candleCacheSizeLabel(bytes: Long): String {
    val unit = if (bytes < 1_000_000) "KB" else "MB"
    val divisor = if (unit == "KB") 1_000L else 1_000_000L
    val hundredths = (bytes / (divisor / 100)).coerceAtLeast(if (bytes > 0) 1 else 0)
    return "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')} $unit"
}

internal const val API_LOG_EXPORT_TAG = "settings-export-api-log"
internal val LocalApiExportRow = staticCompositionLocalOf<(@Composable () -> Unit)?> { null }
internal const val COPY_EXPORT_TAG = "settings-export-copy-log"
internal val LocalRiskMembership = staticCompositionLocalOf<(@Composable (String, String) -> Unit)?> { null }
internal val LocalCopyExportRow = staticCompositionLocalOf<(@Composable () -> Unit)?> { null }
