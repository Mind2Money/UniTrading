package com.unitrading.ui

import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.unitrading.app.TicketTerms
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.unitrading.app.AccountBrackets
import com.unitrading.broker.*

internal val LocalPhoneTicket = staticCompositionLocalOf { false }

/** Keep the sheet and dock on the same type scale. Do not shrink the touch
 * targets, chart, system font scale or small validation and risk messages. */
@Composable
private fun MobileTicketTypography(content: @Composable () -> Unit) {
    if (!LocalPhoneTicket.current) {
        content()
        return
    }
    val base = MaterialTheme.typography
    val compact = remember(base) {
        base.copy(
            titleLarge = base.titleLarge.copy(fontSize = 17.sp, lineHeight = 22.sp),
            titleMedium = base.titleMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
            titleSmall = base.titleSmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
            bodyLarge = base.bodyLarge.copy(fontSize = 14.sp, lineHeight = 20.sp),
            bodyMedium = base.bodyMedium.copy(fontSize = 13.sp, lineHeight = 18.sp),
            labelLarge = base.labelLarge.copy(fontSize = 13.sp, lineHeight = 18.sp),
        )
    }
    MaterialTheme(typography = compact, content = content)
}

internal enum class MobileOrderPanelState { CLOSED, EDITING, MINIMIZED }

/** Per-symbol session retained while browsing other charts within the same account. */
internal class MobileOrderSession(instrument: Instrument) {
    var editor: TicketEditor? = null
    private val initialDraft = OrderDraft(quantity = if (instrument.quantityDecimals == 0) "1" else "0.10")
    val draft = mutableStateOf(initialDraft)
    val panelState = mutableStateOf(MobileOrderPanelState.CLOSED)
    val previewVisible = mutableStateOf(false)
    private var desktopForms by mutableIntStateOf(0)
    val desktopFormOpen get() = desktopForms > 0

    @Composable
    fun BindDesktopForm(flat: Boolean) {
        DisposableEffect(this, flat) {
            desktopForms++
            previewVisible.value = flat
            onDispose { desktopForms-- }
        }
    }

    // The acknowledgement can arrive after the user has moved to a different chart or
    // edited this ticket. Only consume the exact revision submitted from this session.
    fun startNextTicket(submitted: OrderDraft, source: TicketEditor, terms: TicketTerms) {
        if (editor !== source || draft.value !== submitted || source.terms !== terms) return
        draft.value = initialDraft
        source.resetInputs()
    }
}

/**
 * A single entry point leaves the chart usable until an order is started. The positions figure opens the account's
 * positions and orders, the daily P&L the overview with the funds card it comes from ([onDailyPnl]). [resume] is set
 * while the popup's draft waits on the chart, and the button says it opens that order again.
 */
@Composable
internal fun MobileTradeBar(
    account: AccountSnapshot,
    onOpen: () -> Unit,
    onPositions: () -> Unit,
    modifier: Modifier = Modifier, dense: Boolean = false, onDailyPnl: () -> Unit = onPositions, resume: Boolean = false, realizedOnly: Boolean = false,
) {
    val colors = TradingColors
    val known = account.equityKnown && account.balanceKnown
    Surface(modifier.fillMaxWidth().testTag("trade-bar"), color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = if (dense) 0.dp else 10.dp, bottom = if (dense) 0.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val metric = Modifier.weight(1f).heightIn(min = 48.dp).clip(MaterialTheme.shapes.small)
            Metric("持仓 ${account.positions.size} · 浮动${if (account.equityEstimated) "（估算）" else ""}", if (known) money(account.floatingPnlMicros, true) else "—",
                metric.clickable(role = Role.Button, onClick = onPositions).testTag("panel-positions").padding(horizontal = 8.dp, vertical = if (dense) 0.dp else 6.dp), if (known) colors.pnl(account.floatingPnlMicros) else colors.Ink)
            Metric(if (realizedOnly) "今日已实现盈亏 · 券商" else "今日盈亏 · 券商", account.dailyPnl?.let { money(it.totalMicros, true) } ?: "—",
                metric.clickable(role = Role.Button, onClick = onDailyPnl).testTag("panel-daily-pnl").padding(horizontal = 8.dp, vertical = if (dense) 0.dp else 6.dp), colors.pnl(account.dailyPnl?.totalMicros))
            Button(onOpen, Modifier.heightIn(min = 48.dp).testTag("open-order"), colors = brandButtonColors(), contentPadding = ButtonDefaults.ButtonWithIconContentPadding) {
                Icon(AppIcons.Add, contentDescription = null, Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(if (resume) "继续下单" else "下单")
            }
        }
    }
}

/**
 * The sheet order page. Keep the official sheet mounted so every open/close moves through its native Hidden anchor.
 * [accountName] takes the quote's place under the symbol while the sheet is expanded, where the side buttons show the
 * prices and the account bar above the chart is hidden.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MobileOrderSheet(
    instrument: Instrument, quote: Quote?, capabilities: BrokerCapabilities,
    draft: OrderDraft, onDraft: (OrderDraft) -> Unit,
    panelState: MobileOrderPanelState, onStateChange: (MobileOrderPanelState) -> Unit,
    onClose: () -> Unit, onSubmit: () -> Unit, canSubmit: Boolean,
    modifier: Modifier = Modifier, busy: Boolean = false, skipConfirmation: Boolean = false,
    onHidden: () -> Unit = {},
    brackets: AccountBrackets = AccountBrackets(), calculatedLots: Long? = null, accountName: String? = null,
    reduction: Boolean = false, identity: PhoneOrderIdentity? = null,
    content: @Composable ColumnScope.() -> Unit, body: @Composable () -> Unit,
) {
    // The chart always occupies the same composition slot, including when the sheet is closed.
    Box(modifier) {
        body()
        MobileTicketTypography {
            MobileOrderSheetSurface(
                instrument, quote, capabilities, draft, onDraft, panelState, onStateChange, onClose, onSubmit, canSubmit,
                Modifier.matchParentSize(), busy, skipConfirmation, onHidden, brackets, calculatedLots, accountName, reduction, identity, content)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MobileOrderSheetSurface(
    instrument: Instrument, quote: Quote?, capabilities: BrokerCapabilities,
    draft: OrderDraft, onDraft: (OrderDraft) -> Unit,
    panelState: MobileOrderPanelState, onStateChange: (MobileOrderPanelState) -> Unit,
    onClose: () -> Unit, onSubmit: () -> Unit, canSubmit: Boolean, modifier: Modifier, busy: Boolean, skipConfirmation: Boolean,
    onHidden: () -> Unit, brackets: AccountBrackets, calculatedLots: Long?, accountName: String?, reduction: Boolean, identity: PhoneOrderIdentity?,
    content: @Composable ColumnScope.() -> Unit,
) {
    val language = LocalLanguage.current
    val colors = TradingColors
    val focus = LocalFocusManager.current
    val latestState by rememberUpdatedState(panelState)
    val latestChange by rememberUpdatedState(onStateChange)
    val latestHidden by rememberUpdatedState(onHidden)
    val keyboardOpen = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val latestKeyboardOpen by rememberUpdatedState(keyboardOpen)
    var applyingRequest by remember { mutableStateOf(true) }
    var minimizeFlingRequest by remember { mutableIntStateOf(0) }
    val sheetState = rememberStandardBottomSheetState(
        initialValue = SheetValue.Hidden, skipHiddenState = false,
        confirmValueChange = remember { { value ->
            val allowed = value != SheetValue.Hidden || latestState == MobileOrderPanelState.CLOSED
            if (!allowed && !latestKeyboardOpen) {
                // A fling past the peek must settle at the peek. A veto alone springs back up.
                applyingRequest = true
                minimizeFlingRequest++
                latestChange(MobileOrderPanelState.MINIMIZED)
            }
            allowed
        } },
    )
    LaunchedEffect(panelState, minimizeFlingRequest) {
        applyingRequest = true
        try {
            if (panelState != MobileOrderPanelState.EDITING) focus.clearFocus()
            when (panelState) {
                MobileOrderPanelState.CLOSED -> {
                    sheetState.hide()
                    if (latestState == MobileOrderPanelState.CLOSED && !sheetState.isVisible) latestHidden()
                }
                MobileOrderPanelState.MINIMIZED -> sheetState.partialExpand()
                MobileOrderPanelState.EDITING -> sheetState.expand()
            }
        } finally { applyingRequest = false }
    }
    LaunchedEffect(sheetState) {
        snapshotFlow { Triple(sheetState.currentValue, sheetState.targetValue, applyingRequest) to latestKeyboardOpen }
            .collect { (sheet, imeOpen) ->
                val (current, target, applying) = sheet
                if (!imeOpen && !applying && current != SheetValue.Hidden && latestState != MobileOrderPanelState.CLOSED &&
                    current == target && current != latestState.sheetValue) {
                    if (current != SheetValue.Expanded) focus.clearFocus()
                    latestChange(current.panelValue)
                }
            }
    }
    NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = panelState != MobileOrderPanelState.CLOSED && !keyboardOpen,
        onBackCompleted = {
            if (panelState == MobileOrderPanelState.EDITING) onStateChange(MobileOrderPanelState.MINIMIZED)
            else if (!busy) onClose()
        })
    BoxWithConstraints(modifier.imePadding().clipToBounds()
        .then(if (!sheetState.isVisible && !sheetState.isAnimationRunning && panelState == MobileOrderPanelState.CLOSED) Modifier.clearAndSetSemantics { } else Modifier)) {
        val expandedHeight = if (keyboardOpen || maxHeight < 550.dp) maxHeight else maxHeight * .56f
        val compact = sheetState.currentValue == SheetValue.PartiallyExpanded && panelState != MobileOrderPanelState.CLOSED
        BottomSheetScaffold(
            scaffoldState = rememberBottomSheetScaffoldState(bottomSheetState = sheetState),
            sheetPeekHeight = MobileOrderPeekHeight,
            sheetSwipeEnabled = panelState != MobileOrderPanelState.CLOSED && !keyboardOpen,
            sheetMaxWidth = androidx.compose.ui.unit.Dp.Unspecified,
            sheetContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh, sheetContentColor = colors.Ink, containerColor = Color.Transparent,
            sheetDragHandle = {
                Box(Modifier.fillMaxWidth().height(16.dp).testTag("order-sheet-handle"), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(32.dp, 4.dp).background(colors.Muted.copy(alpha = .4f), CircleShape))
                }
            },
            sheetContent = {
                Column(Modifier.fillMaxWidth().height((expandedHeight - 16.dp).coerceAtLeast(MobileOrderPeekHeight))
                    .testTag("order-sheet").semantics {
                        stateDescription = language.render(when (panelState) {
                            MobileOrderPanelState.CLOSED -> "已关闭"
                            MobileOrderPanelState.MINIMIZED -> "已最小化"
                            MobileOrderPanelState.EDITING -> "已展开"
                        })
                    }) {
                    if (compact) CompactOrderHeader(instrument, quote, draft, onDraft, brackets, calculatedLots,
                        accountName.orEmpty(), identity, busy, skipConfirmation, canSubmit && !busy && panelState != MobileOrderPanelState.CLOSED,
                        onSubmit, reduction, onClose) { onStateChange(MobileOrderPanelState.EDITING) }
                    else Row(Modifier.fillMaxWidth().height(48.dp).padding(start = 16.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).fillMaxHeight().testTag("restore-order").semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.Center) {
                            androidx.compose.material3.Text(instrument.symbol, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(accountName ?: quote?.let { "${instrument.formatPrice(it.bid)} / ${instrument.formatPrice(it.ask)}" } ?: "—",
                                style = MaterialTheme.typography.labelSmall, color = colors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        ActionIcon(AppIcons.ExpandMore, "最小化下单面板", "minimize-order", enabled = panelState != MobileOrderPanelState.CLOSED) {
                            onStateChange(MobileOrderPanelState.MINIMIZED)
                        }
                        ActionIcon(AppIcons.Close, "关闭并放弃本次下单", "close-order", enabled = !busy, onClick = onClose)
                    }
                    MobileOrderTypes(instrument, quote, capabilities, draft, onDraft, !busy, showSide = compact)
                    // Keep scroll/input state across minimization, but hide offscreen accessibility actions.
                    Column(Modifier.weight(1f).then(if (compact) Modifier.clearAndSetSemantics { } else Modifier.testTag("order-panel"))) {
                        if (sheetState.isVisible || sheetState.isAnimationRunning || panelState != MobileOrderPanelState.CLOSED) content()
                    }
                }
            },
        ) { /* Chart is composed once by MobileOrderSheet, beneath this transparent scaffold. */ }
    }
}

/** The sheet's peek: its drag handle, the summary row and the order type strip. */
internal val MobileOrderPeekHeight = 166.dp
/** The minimized dock: the same three rows under a divider, with no handle. */
internal val MobileOrderDockPeekHeight = 151.dp
internal val MobileTradeBarHeight = 68.dp

internal class MobileChartDock(rail: Boolean, phone: Boolean, denseLandscape: Boolean) {
    // Portrait phones already have a persistent footer. Compact windows without a rail need it here.
    val navigationInDock = !rail && !phone
    val tradeBarHeight = if (denseLandscape) 48.dp else MobileTradeBarHeight
    val idleHeight = if (navigationInDock) tradeBarHeight + MobileNavigationHeight else tradeBarHeight
}

/** Keep the chart tab in its own Compose method. D8 lost a captured Dp register in the large workspace lambda. */
@Composable
internal fun ColumnScope.MobileChartTab(
    session: MobileOrderSession, rail: Boolean, phone: Boolean, denseLandscape: Boolean,
    splitWorkspace: String? = null,
    content: @Composable ColumnScope.(MobileChartDock) -> Unit,
) {
    // A touch changes the active order session in a split. Keep the plot receiving that gesture mounted.
    key(splitWorkspace ?: session) {
        val dock = remember(rail, phone, denseLandscape) { MobileChartDock(rail, phone, denseLandscape) }
        CompositionLocalProvider(LocalPhoneTicket provides phone) { content(dock) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
private val MobileOrderPanelState.sheetValue: SheetValue get() = when (this) {
    MobileOrderPanelState.CLOSED -> SheetValue.Hidden
    MobileOrderPanelState.MINIMIZED -> SheetValue.PartiallyExpanded
    MobileOrderPanelState.EDITING -> SheetValue.Expanded
}

@OptIn(ExperimentalMaterial3Api::class)
private val SheetValue.panelValue: MobileOrderPanelState get() = when (this) {
    SheetValue.Hidden -> MobileOrderPanelState.CLOSED
    SheetValue.PartiallyExpanded -> MobileOrderPanelState.MINIMIZED
    SheetValue.Expanded -> MobileOrderPanelState.EDITING
}

/** The docked order page: measure the chart and order controls into disjoint rectangles without remounting the chart on rotation. */
@Composable
internal fun MobileOrderDockLayout(
    modifier: Modifier,
    editing: Boolean,
    landscape: Boolean,
    keyboardOpen: Boolean,
    advanced: Boolean,
    bottomHeight: Dp,
    immersive: Boolean = false,
    minimized: Boolean = false,
    dockLeft: Boolean = false,
    chart: @Composable () -> Unit,
    dock: @Composable () -> Unit,
) {
    Layout(content = {
        Box(Modifier.clipToBounds(), propagateMinConstraints = true) { chart() }
        Box(Modifier.clipToBounds(), propagateMinConstraints = true) { dock() }
    }, modifier = modifier) { children, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        if (immersive || editing && landscape) {
            val dockWidth = when {
                !immersive -> (width * .42f).toInt().coerceIn(minOf(280.dp.roundToPx(), width / 2), width / 2)
                minimized -> minOf(width, 52.dp.roundToPx())
                !editing -> 0
                else -> (width * .325f).toInt().coerceIn(minOf(264.dp.roundToPx(), width / 2), minOf(306.dp.roundToPx(), width / 2))
            }
            val chartWidth = width - dockWidth
            val plot = children[0].measure(Constraints.fixed(chartWidth, height))
            val panel = children[1].measure(Constraints.fixed(dockWidth, height))
            layout(width, height) {
                plot.placeRelative(if (dockLeft) dockWidth else 0, 0)
                panel.placeRelative(if (dockLeft) 0 else chartWidth, 0)
            }
        } else {
            val panelHeight = if (editing) {
                val fraction = when {
                    keyboardOpen -> .75f
                    advanced -> .62f
                    else -> .535f
                }
                val minimum = if (keyboardOpen) 188.dp else 276.dp
                val chartReserve = if (keyboardOpen) minOf(72.dp.roundToPx(), height / 5) else minOf(155.dp.roundToPx(), height / 2)
                val target = (height * fraction).toInt().coerceAtLeast(minimum.roundToPx())
                // Folded, the dock is no taller than its side buttons, quantity, sizing presets, SL / TP switches and "更多设置" need.
                val preferredHeight = if (!keyboardOpen && !advanced) target.coerceAtMost(436.dp.roundToPx()) else target
                preferredHeight.coerceAtMost(height - chartReserve)
            } else bottomHeight.roundToPx().coerceAtMost(height)
            val chartHeight = height - panelHeight
            val plot = children[0].measure(Constraints.fixed(width, chartHeight))
            val panel = children[1].measure(Constraints.fixed(width, panelHeight))
            layout(width, height) {
                plot.placeRelative(0, 0)
                panel.placeRelative(0, chartHeight)
            }
        }
    }
}

@Composable
internal fun MobileOrderDock(
    instrument: Instrument, quote: Quote?, capabilities: BrokerCapabilities, accountName: String,
    draft: OrderDraft, onDraft: (OrderDraft) -> Unit,
    panelState: MobileOrderPanelState, onStateChange: (MobileOrderPanelState) -> Unit,
    onClose: () -> Unit, onSubmit: () -> Unit, canSubmit: Boolean, busy: Boolean,
    skipConfirmation: Boolean, keyboardOpen: Boolean,
    immersive: Boolean = false,
    dockLeft: Boolean = false,
    brackets: AccountBrackets = AccountBrackets(),
    calculatedLots: Long? = null,
    reduction: Boolean = false, identity: PhoneOrderIdentity? = null,
    content: @Composable ColumnScope.() -> Unit,
) = MobileTicketTypography {
    val language = LocalLanguage.current
    val colors = TradingColors
    val focus = LocalFocusManager.current
    val collapsed = panelState == MobileOrderPanelState.MINIMIZED
    fun setMinimized() {
        focus.clearFocus()
        onStateChange(MobileOrderPanelState.MINIMIZED)
    }
    NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = !keyboardOpen,
        onBackCompleted = { if (!collapsed) setMinimized() else if (!busy) onClose() })
    Surface(Modifier.fillMaxSize().testTag("order-dock").semantics {
        stateDescription = language.render(if (collapsed) "已最小化" else "已展开")
    }, color = if (immersive) colors.Surface else MaterialTheme.colorScheme.surfaceContainerHigh, contentColor = colors.Ink) {
        if (immersive) Box(Modifier.fillMaxSize()) { VerticalDivider(Modifier.align(if (dockLeft) Alignment.CenterEnd else Alignment.CenterStart), color = colors.Border) }
        Column(Modifier.fillMaxSize()) {
            if (immersive && collapsed) {
                Column(Modifier.fillMaxSize().testTag("minimized-order").padding(top = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Column(Modifier.fillMaxWidth().testTag("restore-order").clickable(role = Role.Button) {
                        onStateChange(MobileOrderPanelState.EDITING)
                    }.padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.size(34.dp).background(colors.Selection, MaterialTheme.shapes.small), contentAlignment = Alignment.Center) {
                            Icon(if (dockLeft) AppIcons.ChevronRight else AppIcons.ChevronLeft, "展开下单面板", tint = colors.Accent)
                        }
                        Text(instrument.executionLabel, style = MaterialTheme.typography.labelSmall, maxLines = 1, color = colors.Accent)
                        identity?.let { Text(it.tail, maxLines = 1, style = MaterialTheme.typography.labelSmall, color = colors.Muted) }
                        Text("${compactQuantity(instrument, draft, brackets, calculatedLots)} ${instrument.quantityUnit}",
                            style = MaterialTheme.typography.labelSmall, color = colors.Accent)
                    }
                    ActionIcon(AppIcons.Close, "关闭并放弃本次下单", "close-order", enabled = !busy, onClick = onClose)
                }
            } else if (immersive) {
                Row(Modifier.fillMaxWidth().height(40.dp).padding(start = 11.dp, end = 3.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("新建订单", style = MaterialTheme.typography.titleMedium)
                        val code = if (instrument.isContinuous) instrument.executionLabel else instrument.symbol
                        Text("$code · $accountName", Modifier.testTag("order-dock-title"), style = MaterialTheme.typography.labelSmall,
                            color = colors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    ActionIcon(AppIcons.Remove, "最小化下单面板", "minimize-order", Modifier.size(40.dp), onClick = ::setMinimized)
                    ActionIcon(AppIcons.Close, "关闭并放弃本次下单", "close-order", Modifier.size(40.dp), enabled = !busy, onClick = onClose)
                }
                if (!keyboardOpen) CompositionLocalProvider(LocalLandscapeTicket provides true) {
                    OrderKindChoice(instrument, quote, capabilities, draft, onDraft, !busy,
                        Modifier.fillMaxWidth().padding(horizontal = 10.dp).testTag("order-type-strip"), height = 32.dp)
                }
            } else {
                DividerLine()
                if (collapsed) CompactOrderHeader(instrument, quote, draft, onDraft, brackets, calculatedLots, accountName, identity,
                    busy, skipConfirmation, canSubmit && !busy, onSubmit, reduction, onClose) { onStateChange(MobileOrderPanelState.EDITING) }
                else Row(Modifier.fillMaxWidth().height(48.dp).padding(start = 12.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                        Text(if (instrument.isContinuous) "${instrument.symbol} · ${instrument.executionLabel}" else instrument.symbol,
                            Modifier.testTag("order-dock-title"), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(accountName, style = MaterialTheme.typography.labelSmall, color = colors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    ActionIcon(AppIcons.ExpandMore, "最小化下单面板", "minimize-order", onClick = ::setMinimized)
                    ActionIcon(AppIcons.Close, "关闭并放弃本次下单", "close-order", enabled = !busy, onClick = onClose)
                }
                MobileOrderTypes(instrument, quote, capabilities, draft, onDraft, !busy, showSide = collapsed)
            }
            // The form stays composed while minimized, as the sheet keeps its own, so it comes back scrolled and folded as
            // it was left. Meanwhile it is not placed and has no semantics: nothing in it can be seen, pressed or focused.
            Layout({
                CompositionLocalProvider(LocalLandscapeTicket provides immersive) {
                    Column(if (collapsed) Modifier.clearAndSetSemantics { } else Modifier.testTag("order-panel"), content = content)
                }
            }, Modifier.weight(1f)) { form, constraints ->
                if (collapsed) layout(0, 0) { }
                else form.single().measure(constraints).let { placed -> layout(placed.width, placed.height) { placed.place(0, 0) } }
            }
        }
    }
}

/** The quantity a minimized ticket names: the draft's, or the one sized from the account's risk amount. */
private fun compactQuantity(instrument: Instrument, draft: OrderDraft, brackets: AccountBrackets, calculatedLots: Long?) =
    if (brackets.sizingRisk == null) draft.quantity else calculatedLots?.let(instrument::formatQuantity) ?: "—"

internal data class PhoneOrderIdentity(val environment: BrokerEnvironment, val accountId: String) {
    val tail get() = accountId.substringAfterLast(':').takeLast(4)
    val channel get() = when (environment) {
        BrokerEnvironment.REMOTE_DEMO, BrokerEnvironment.LIVE -> "TDV"
        BrokerEnvironment.RITHMIC_LIVE, BrokerEnvironment.RITHMIC_PAPER, BrokerEnvironment.RITHMIC_TEST -> "Rithmic"
        BrokerEnvironment.HYPERPROP -> "Hyperprop"
        BrokerEnvironment.LOCAL_DEMO -> "Demo"
    }
}

@Composable
private fun CompactOrderHeader(
    instrument: Instrument, quote: Quote?, draft: OrderDraft, onDraft: (OrderDraft) -> Unit, brackets: AccountBrackets,
    calculatedLots: Long?, alias: String, identity: PhoneOrderIdentity?, busy: Boolean, skipConfirmation: Boolean,
    submitEnabled: Boolean, onSubmit: () -> Unit, reduction: Boolean, onClose: () -> Unit, restore: () -> Unit,
) {
    val colors = TradingColors
    val qty = compactQuantity(instrument, draft, brackets, calculatedLots)
    val code = if (instrument.isContinuous) instrument.executionLabel else instrument.symbol
    Column(Modifier.fillMaxWidth().height(102.dp).testTag("minimized-order")) {
        Row(Modifier.fillMaxWidth().height(52.dp).padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            ActionIcon(AppIcons.Close, "关闭并放弃本次下单", "close-order", enabled = !busy, onClick = onClose)
            Column(Modifier.weight(1f).fillMaxHeight().testTag("restore-order")
                .clickable(role = Role.Button, onClickLabel = reviewText("展开下单面板", "Expand ticket"), onClick = restore),
                verticalArrangement = Arrangement.Center) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (identity != null) {
                        val live = identity.environment.live
                        Text(if (live) reviewText("实盘", "Live") else reviewText("模拟", "Demo"),
                            color = if (live) colors.Loss else colors.Accent, style = MaterialTheme.typography.labelSmall)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(alias, Modifier.weight(1f, fill = false).testTag("compact-account"), style = MaterialTheme.typography.labelMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    identity?.let { Text(" · ${it.tail} · ${it.channel}", color = colors.Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                }
                Text("$code · ${draft.side.label()} $qty ${instrument.quantityUnit}", Modifier.testTag("order-dock-title"),
                    style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(AppIcons.ExpandMore, "展开下单面板", tint = colors.Accent,
                modifier = Modifier.size(48.dp).clickable(onClick = restore).padding(12.dp))
        }
        Row(Modifier.fillMaxWidth().height(50.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            CompactOrderActions(instrument, quote, draft, onDraft, brackets, busy, skipConfirmation, submitEnabled, onSubmit, reduction)
        }
    }
}

/**
 * What a minimized ticket keeps beside its summary, in the sheet's peek and in the dock alike: the stop loss and take
 * profit switches and the explicit review or send action. A protection that the account's cash brackets or loss-based sizing decide shows
 * what will be sent and cannot be switched here; on a [reduction], which goes without them, it shows as off.
 */
@Composable
private fun RowScope.CompactOrderActions(
    instrument: Instrument, quote: Quote?, draft: OrderDraft, onDraft: (OrderDraft) -> Unit, brackets: AccountBrackets,
    busy: Boolean, skipConfirmation: Boolean, submitEnabled: Boolean, onSubmit: () -> Unit, reduction: Boolean = false,
) {
    val language = LocalLanguage.current
    val colors = TradingColors
    val focus = LocalFocusManager.current
    listOf(true, false).forEach { stop ->
        val requiredStop = stop && brackets.sizingRisk != null
        val managed = brackets.controls(stop) || requiredStop
        val checked = when {
            managed && reduction -> false
            requiredStop -> draft.stopLoss.isNotBlank() || LocalTicketEditor.current?.terms?.sl == com.unitrading.app.TicketUnit.TICKS
            else -> managed || if (stop) draft.stopLossEnabled else draft.takeProfitEnabled
        }
        val protectionColor = if (stop) colors.Stop else colors.Target
        // Keep the native 48dp touch target; only the visual badge is compact.
        IconToggleButton(checked = checked,
            onCheckedChange = { onDraft(draft.withProtectionEnabled(instrument, quote, stop, it)) },
            enabled = !busy && !managed, modifier = Modifier.size(48.dp)
                .testTag(if (stop) "compact-sl" else "compact-tp")
                .semantics { contentDescription = language.render(if (stop) "止损 SL" else "止盈 TP") },
            colors = IconButtonDefaults.iconToggleButtonColors(
                containerColor = Color.Transparent, checkedContainerColor = Color.Transparent)) {
            Surface(Modifier.size(32.dp, 28.dp), shape = MaterialTheme.shapes.small,
                color = if (checked) protectionColor.copy(alpha = .18f) else Color.Transparent,
                border = BorderStroke(1.dp, if (checked) protectionColor else MaterialTheme.colorScheme.outline)) {
                Box(contentAlignment = Alignment.Center) {
                    Text(if (stop) "SL" else "TP", style = MaterialTheme.typography.labelMedium,
                        color = (if (checked) protectionColor else colors.Muted).copy(alpha = if (busy) .4f else 1f))
                }
            }
        }
    }
    Spacer(Modifier.width(10.dp))
    val action = if (skipConfirmation) reviewText("立即", "Send ") else reviewText("检查", "Review ")
    val side = if (draft.side == Side.BUY) reviewText("买入", "buy") else reviewText("卖出", "sell")
    Button({ focus.clearFocus(); onSubmit() }, Modifier.weight(1f).height(48.dp).testTag("compact-submit-order"),
        enabled = submitEnabled, shape = MaterialTheme.shapes.medium, contentPadding = PaddingValues(horizontal = 4.dp),
        colors = ButtonDefaults.buttonColors(containerColor = if (draft.side == Side.BUY) colors.UpText else colors.DownText,
            contentColor = contentOn(if (draft.side == Side.BUY) colors.UpText else colors.DownText))) {
        Text(action + side, maxLines = 1, style = MaterialTheme.typography.labelLarge)
    }
}

/**
 * Order kind, plus the side while minimized: the minimized ticket stays a complete one, and once expanded the side buttons
 * with their live prices take over the side.
 */
@Composable
private fun MobileOrderTypes(instrument: Instrument, quote: Quote?, capabilities: BrokerCapabilities,
    draft: OrderDraft, onDraft: (OrderDraft) -> Unit, enabled: Boolean, showSide: Boolean) {
    val colors = TradingColors
    Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 16.dp).testTag("order-type-strip"), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OrderKindChoice(instrument, quote, capabilities, draft, onDraft, enabled, Modifier.weight(3f), height = 36.dp)
        if (showSide) SegmentedChoice(listOf(Side.SELL, Side.BUY), draft.side, { it.label() }, { "order-peek-side-${it.name}" }, { side ->
            // The entry belongs to the side it was placed for: a resting price is rebuilt for the other side.
            val sided = draft.withSide(side, instrument, quote)
            onDraft(if (side == draft.side || draft.kind == OrderKind.MARKET) sided else sided.copy(kind = OrderKind.MARKET).withKind(instrument, quote, draft.kind))
        }, Modifier.weight(2f), enabled, height = 36.dp, activeColor = { if (it == Side.BUY) colors.UpText else colors.DownText })
    }
}
