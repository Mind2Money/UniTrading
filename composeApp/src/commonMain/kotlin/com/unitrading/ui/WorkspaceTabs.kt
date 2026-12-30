package com.unitrading.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.zIndex
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Instrument
import com.unitrading.broker.Quote
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val FLOW_TAB = "order-flow"
internal const val NEW_FLOW_TAB = "new-order-flow"
internal const val COPY_TAB = "copy"
internal fun String.isFlowTab() = this == FLOW_TAB || startsWith("$FLOW_TAB-")
internal const val COMMUNITY_TAB = "community"

internal data class WorkspaceTabData(val id: String, val symbol: String, val price: String, val change: String, val direction: Int,
    val orderFlow: Boolean = false)

internal data class DesktopTitleTabs(
    val tabs: List<WorkspaceTabData>, val selected: String, val canDetach: Boolean, val touchSized: Boolean, val canAdd: Boolean = true,
    val guideAnchors: GuideAnchors? = null, val replaySymbol: String? = null, val launcher: WorkspaceLauncher? = null,
    val communityOpen: Boolean = false,
)

/** Publishes data to the native title row; its actions always point to the current workspace. */
internal class DesktopTitleBarSlot {
    var tabs: DesktopTitleTabs? by mutableStateOf(null)
        private set
    private var owner: Any? = null
    private var selectAction: (String) -> Unit = {}
    private var detachAction: (String) -> Unit = {}
    private var closeAction: (String) -> Unit = {}
    private var reorderAction: (List<String>) -> Unit = {}
    private var addAction: () -> Unit = {}

    fun publish(owner: Any, tabs: DesktopTitleTabs, onSelect: (String) -> Unit, onDetach: (String) -> Unit,
        onClose: (String) -> Unit, onReorder: (List<String>) -> Unit, onAdd: () -> Unit = {}) {
        this.owner = owner
        selectAction = onSelect; detachAction = onDetach; closeAction = onClose; reorderAction = onReorder
        addAction = onAdd
        this.tabs = tabs
    }

    fun clear(owner: Any) {
        if (this.owner !== owner) return
        this.owner = null
        selectAction = {}; detachAction = {}; closeAction = {}; reorderAction = {}; addAction = {}
        tabs = null
    }

    fun select(id: String) = selectAction(id)
    fun detach(id: String) = detachAction(id)
    fun close(id: String) = closeAction(id)
    fun reorder(ids: List<String>) = reorderAction(ids)
    fun add() = addAction()
}
internal val LocalDesktopTitleBarSlot = staticCompositionLocalOf<DesktopTitleBarSlot?> { null }

/** Never substitute a bid, ask or historical candle for a missing last trade. */
internal fun workspaceTabData(id: String, symbol: String, instrument: Instrument?, quote: Quote?, connected: Boolean): WorkspaceTabData {
    val live = quote.takeIf { connected }
    val price = live?.lastTrade?.let { instrument?.formatPrice(it) }?.let(::groupPriceDigits) ?: "—"
    val (change, direction) = marketChangePercent(live)
    return WorkspaceTabData(id, symbol, price, change, direction)
}

internal fun groupPriceDigits(price: String): String {
    val negative = price.startsWith('-')
    val unsigned = if (negative) price.drop(1) else price
    val parts = unsigned.split('.', limit = 2)
    val whole = parts[0].reversed().chunked(3).joinToString(",").reversed()
    return (if (negative) "-" else "") + whole + (if (parts.size == 2) ".${parts[1]}" else "")
}

private fun isDetachDrag(x: Float, y: Float, threshold: Float) = abs(y) > threshold && abs(y) > abs(x)

/** A desktop mouse can move a few pixels while clicking. Leave these changes to
 * clickable, including the close/detach buttons, until a deliberate drag starts. */
private suspend fun PointerInputScope.detectTabDrag(
    onDragStart: (Offset) -> Unit, onDragEnd: () -> Unit, onDragCancel: () -> Unit = {},
    onDrag: (PointerInputChange, Offset) -> Unit,
) {
    val mouseSlop = 5.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val slop = if (down.type == PointerType.Mouse) mouseSlop else viewConfiguration.touchSlop
        while (true) {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
            if (!change.pressed || change.isConsumed) return@awaitEachGesture
            val delta = change.position - down.position
            if (delta.getDistance() < slop) continue
            onDragStart(down.position)
            onDrag(change, delta)
            var dropped = false
            try {
                dropped = drag(down.id) { onDrag(it, it.positionChange()) }
            } finally {
                if (dropped) onDragEnd() else onDragCancel()
            }
            break
        }
    }
}

/** Snapshot tab positions at drag start; the list is committed only when a horizontal drag is released. */
private class WorkspaceTabDrag(
    val id: String, val ids: List<String>, val starts: List<Float>, val widths: List<Float>,
    val startScroll: Int, val grabX: Float,
) {
    var x by mutableFloatStateOf(0f)
    var y by mutableFloatStateOf(0f)
    val from = ids.indexOf(id)
    val pointerX get() = starts[from] + grabX + x
    fun detaching(threshold: Float) = isDetachDrag(x, y, threshold)
    fun target(scroll: Int, threshold: Float): Int {
        if (detaching(threshold)) return from
        val center = starts[from] + widths[from] / 2f + x + scroll - startScroll
        var to = from
        while (to < starts.lastIndex && center > starts[to + 1] + widths[to + 1] / 2f) to++
        if (to == from) while (to > 0 && center < starts[to - 1] + widths[to - 1] / 2f) to--
        return to
    }
}

/** Overflowing tablet strips scroll on swipe and reorder on long press. Only desktop tabs can detach. */
@Composable
internal fun WorkspaceTabStrip(
    tabs: List<WorkspaceTabData>, selected: String,
    onSelect: (String) -> Unit, onDetach: (String) -> Unit, onClose: (String) -> Unit,
    onReorder: (List<String>) -> Unit,
    modifier: Modifier = Modifier, canDetach: Boolean = true, touchSized: Boolean = false,
    onAdd: (() -> Unit)? = null, canAdd: Boolean = true, titleBarStyle: Boolean = false,
    guideAnchors: GuideAnchors? = null, replaySymbol: String? = null, launcher: WorkspaceLauncher? = null,
    communityOpen: Boolean = false,
) {
    val language = LocalLanguage.current
    val detach by rememberUpdatedState(onDetach)
    val reorder by rememberUpdatedState(onReorder)
    // Only legacy and tablet flow views are virtual. Desktop flow workspaces reorder like charts.
    val flows = tabs.filter { it.id.isFlowTab() }
    val copy = tabs.firstOrNull { it.id == COPY_TAB }
    val charts = tabs.filterNot { it.id.isFlowTab() || it.id == COPY_TAB }
    val currentTabs by rememberUpdatedState(charts)
    val colors = MaterialTheme.colorScheme
    val palette = TradingColors
    val density = LocalDensity.current
    val threshold = with(density) { 35.dp.toPx() }
    val spacing = with(density) { 4.dp.toPx() }
    val edgeZone = with(density) { 40.dp.toPx() }
    val speed = with(density) { 300.dp.toPx() }
    val scroll = rememberScrollState()
    val detachable = canDetach && !touchSized
    fun Modifier.detachableTab(id: String) = pointerInput(id, detachable, threshold) {
        if (!detachable) return@pointerInput
        var delta = Offset.Zero
        detectTabDrag(onDragStart = { delta = Offset.Zero }, onDragEnd = {
            if (isDetachDrag(delta.x, delta.y, threshold)) detach(id)
        }) { change, amount ->
            delta += amount
            change.consume()
        }
    }
    val windowWidth = if (touchSized) with(density) { LocalWindowInfo.current.containerSize.width.toDp() } else null
    val showPrice = windowWidth == null || windowWidth >= 950.dp
    val showChange = windowWidth == null || windowWidth >= 1240.dp
    val scrollOnSwipe = touchSized && scroll.maxValue > 0
    val selectedTab = remember { BringIntoViewRequester() }
    val trackSelection = touchSized || flows.isNotEmpty() || copy != null || charts.any { it.orderFlow }
    if (trackSelection) {
        // Keep the active tab visible on rotation or closing a tab to its left. Quote ticks
        // and manual scrolling must not snap the strip back to the current workspace.
        LaunchedEffect(selected, tabs.size, scroll.viewportSize, windowWidth) {
            withFrameNanos { }
            selectedTab.bringIntoView()
        }
    } else {
        LaunchedEffect(tabs.size, replaySymbol != null, communityOpen) {
            withFrameNanos { }
            scroll.animateScrollTo(scroll.maxValue)
        }
        LaunchedEffect(selected) {
            if (selected == REPLAY_TAB || selected == COMMUNITY_TAB || selected == FLOW_TAB) {
                withFrameNanos { }
                scroll.animateScrollTo(scroll.maxValue)
            }
        }
    }
    fun Modifier.activeTab(active: Boolean): Modifier = if (!trackSelection) this else
        semantics { this.selected = active }.then(if (active) Modifier.bringIntoViewRequester(selectedTab) else Modifier)
    val placements = remember { mutableMapOf<String, LayoutCoordinates>() }
    var viewport by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var drag by remember { mutableStateOf<WorkspaceTabDrag?>(null) }
    val held = drag
    val viewLeft = viewport?.positionInWindow()?.x ?: 0f
    val viewRight = viewLeft + (viewport?.size?.width ?: 0)
    val edge = if (held == null || held.detaching(threshold)) 0 else when {
        held.x < 0f && held.pointerX < viewLeft + edgeZone -> -1
        held.x > 0f && held.pointerX > viewRight - edgeZone -> 1
        else -> 0
    }
    LaunchedEffect(edge, held?.id) {
        val end = when (edge) { -1 -> 0; 1 -> scroll.maxValue; else -> return@LaunchedEffect }
        val duration = (abs(end - scroll.value) * 1000f / speed).roundToInt().coerceAtLeast(1)
        scroll.animateScrollTo(end, tween(duration, easing = LinearEasing))
    }
    val strip = modifier.fillMaxHeight().guideAnchor(GuideTarget.TABS, guideAnchors)
    val scrolling = Modifier.onGloballyPositioned { viewport = it }.horizontalScroll(scroll).testTag("chart-workspace-tabs")
    val content: @Composable RowScope.() -> Unit = {
        charts.forEachIndexed { index, tab -> key(tab.id) {
            val active = tab.id == selected
            val shape = if (titleBarStyle) RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp) else RoundedCornerShape(7.dp)
            val mine = held?.takeIf { it.id == tab.id }
            val target = held?.target(scroll.value, threshold) ?: index
            val shift = when {
                held == null -> 0f
                mine != null && !held.detaching(threshold) -> held.x + scroll.value - held.startScroll
                mine != null -> 0f
                index in (held.from + 1)..target -> -(held.widths[held.from] + spacing)
                index in target until held.from -> held.widths[held.from] + spacing
                else -> 0f
            }
            Row(Modifier.height(if (titleBarStyle) 40.dp else if (touchSized) 38.dp else 32.dp).widthIn(min = if (showPrice) 150.dp else 100.dp, max = 300.dp)
                .activeTab(active)
                .onGloballyPositioned { placements[tab.id] = it }.zIndex(if (mine != null) 1f else 0f)
                .graphicsLayer { translationX = shift; if (mine != null) shadowElevation = 5.dp.toPx() }
                .clip(shape).background(if (titleBarStyle) { if (active) colors.surface else colors.surfaceContainerHigh } else if (active) colors.secondaryContainer else colors.surfaceContainerHigh)
                .border(1.dp, if (titleBarStyle) { if (mine != null) colors.primary.copy(alpha = .6f) else androidx.compose.ui.graphics.Color.Transparent } else if (active || mine != null) colors.primary.copy(alpha = .6f) else colors.outlineVariant, shape)
                .pointerInput(tab.id, detachable, scrollOnSwipe) {
                    val start: (Offset) -> Unit = { position ->
                        val ids = currentTabs.map { it.id }
                        val rows = ids.mapNotNull { placements[it] }
                        if (rows.size == ids.size && tab.id in ids) drag = WorkspaceTabDrag(tab.id, ids,
                            rows.map { it.positionInWindow().x }, rows.map { it.size.width.toFloat() }, scroll.value, position.x)
                    }
                    val finish: () -> Unit = {
                        val finished = drag?.takeIf { it.id == tab.id }
                        drag = null
                        if (finished != null && finished.ids == currentTabs.map { it.id }) {
                            if (finished.detaching(threshold)) { if (detachable) detach(tab.id) }
                            else {
                                val to = finished.target(scroll.value, threshold)
                                if (to != finished.from) reorder(finished.ids.toMutableList().apply { add(to, removeAt(finished.from)) })
                            }
                        }
                    }
                    val move: (PointerInputChange, Offset) -> Unit = { change, amount ->
                        drag?.takeIf { it.id == tab.id }?.let { it.x += amount.x; it.y += amount.y }
                        change.consume()
                    }
                    if (scrollOnSwipe) {
                        detectDragGesturesAfterLongPress(onDragStart = start, onDragEnd = finish,
                            onDragCancel = { drag = null }, onDrag = move)
                    } else {
                        detectTabDrag(onDragStart = start, onDragEnd = finish,
                            onDragCancel = { drag = null }, onDrag = move)
                    }
                }.menuFeedback(enabled = !active).clickable(interactionSource = remember(tab.id) { MutableInteractionSource() },
                    indication = if (active) null else LocalIndication.current) { onSelect(tab.id) }.testTag("workspace-tab-${tab.id}")
                .semantics {
                    customActions = listOfNotNull(
                        CustomAccessibilityAction(language.render("向左移动 ${tab.symbol}")) {
                            reorder(currentTabs.map { it.id }.toMutableList().apply { add(index - 1, removeAt(index)) }); true
                        }.takeIf { index > 0 },
                        CustomAccessibilityAction(language.render("向右移动 ${tab.symbol}")) {
                            reorder(currentTabs.map { it.id }.toMutableList().apply { add(index + 1, removeAt(index)) }); true
                        }.takeIf { index < charts.lastIndex },
                    )
                }.padding(start = 8.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                val flowInk = if (active) colors.primary else colors.onSurfaceVariant
                if (tab.orderFlow) {
                    Icon(WorkspaceIcons.orderFlow, null, Modifier.size(17.dp), tint = flowInk)
                    Spacer(Modifier.width(6.dp))
                    Text("订单流", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = flowInk,
                        modifier = Modifier.testTag("workspace-flow-${tab.id}"))
                    Spacer(Modifier.width(6.dp))
                }
                androidx.compose.material3.Text(tab.symbol, Modifier.widthIn(max = 80.dp).testTag("workspace-symbol-${tab.id}"), maxLines = 1,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (tab.orderFlow) flowInk else if (active && !titleBarStyle) colors.onSecondaryContainer else colors.onSurfaceVariant)
                if (showPrice && !tab.orderFlow) {
                    Spacer(Modifier.width(5.dp))
                    Text(tab.price, Modifier.widthIn(max = 82.dp).testTag("workspace-price-${tab.id}"), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium, color = colors.onSurface)
                }
                if (showChange && !tab.orderFlow) {
                    Spacer(Modifier.width(5.dp))
                    val arrow = when { tab.direction > 0 -> "▲ "; tab.direction < 0 -> "▼ "; else -> "" }
                    Text(arrow + tab.change, Modifier.widthIn(max = 70.dp).testTag("workspace-change-${tab.id}"), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium,
                        color = when { tab.direction > 0 -> palette.UpText; tab.direction < 0 -> palette.DownText; else -> palette.Muted })
                }
                if (detachable) IconButton({ onDetach(tab.id) }, Modifier.size(25.dp)
                    .then(if (active) Modifier.guideAnchor(GuideTarget.TAB_DETACH, guideAnchors) else Modifier)
                    .testTag("detach-workspace-${tab.id}")) {
                    Icon(AppIcons.OpenInNew, "拖出图表布局", Modifier.size(15.dp))
                }
                IconButton({ onClose(tab.id) }, enabled = charts.size > 1,
                    modifier = Modifier.size(if (touchSized) 40.dp else 25.dp).testTag("close-workspace-${tab.id}")) {
                    Icon(AppIcons.Close, "关闭图表布局", Modifier.size(15.dp))
                }
            }
        } }
        for (flow in flows) androidx.compose.runtime.key(flow.id) {
            val active = selected == flow.id
            val ink = if (active) colors.primary else colors.onSurfaceVariant
            Row(Modifier.height(if (titleBarStyle || touchSized) 40.dp else 32.dp).activeTab(active)
                .clip(RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp))
                .background(if (active) colors.surface else colors.surfaceContainerHigh).menuFeedback(enabled = !active)
                .detachableTab(flow.id)
                .clickable { onSelect(flow.id) }.testTag("workspace-tab-${flow.id}")
                .padding(start = 10.dp, end = 3.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(WorkspaceIcons.orderFlow, null, Modifier.size(17.dp), tint = ink)
                Text(if (flows.size > 1) "订单流 ${flow.id.substringAfter("$FLOW_TAB-", "1")}" else "订单流", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = ink)
                Text(flow.symbol, Modifier.widthIn(max = 86.dp).testTag("workspace-symbol-${flow.id}"),
                    style = MaterialTheme.typography.labelMedium, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (detachable) IconButton({ onDetach(flow.id) }, Modifier.size(25.dp)
                    .testTag("detach-workspace-${flow.id}")) {
                    Icon(AppIcons.OpenInNew, "拖出图表布局", Modifier.size(15.dp), tint = colors.onSurfaceVariant)
                }
                IconButton({ onClose(flow.id) }, Modifier.size(if (touchSized) 40.dp else 25.dp)
                    .testTag("close-workspace-${flow.id}")) {
                    Icon(AppIcons.Close, "关闭订单流", Modifier.size(16.dp), tint = colors.onSurfaceVariant)
                }
            }
        }
        if (replaySymbol != null) {
            val active = selected == REPLAY_TAB
            val shape = if (titleBarStyle) RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp) else RoundedCornerShape(7.dp)
            Row(Modifier.height(if (titleBarStyle) 40.dp else 32.dp).activeTab(active).clip(shape)
                .background(if (active) colors.surface else colors.surfaceContainerHigh).menuFeedback(enabled = !active)
                .pointerInput(detachable) {
                    if (detachable) {
                        var dy = 0f
                        detectTabDrag(onDragStart = { dy = 0f }, onDragEnd = {
                            if (abs(dy) > threshold) detach(REPLAY_TAB)
                        }) { change, delta -> dy += delta.y; change.consume() }
                    }
                }.clickable { onSelect(REPLAY_TAB) }.testTag("workspace-tab-replay")
                .padding(start = 7.dp, end = 3.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ReplayBadge()
                androidx.compose.material3.Text(replaySymbol, Modifier.widthIn(max = 100.dp).testTag("workspace-symbol-replay"),
                    style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                    color = if (active) colors.primary else colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (detachable) IconButton({ onDetach(REPLAY_TAB) }, Modifier.size(25.dp).testTag("detach-workspace-replay")) {
                    Icon(AppIcons.OpenInNew, "拖出图表布局", Modifier.size(15.dp), tint = colors.onSurfaceVariant)
                }
                IconButton({ onClose(REPLAY_TAB) }, Modifier.size(if (touchSized) 40.dp else 25.dp).testTag("close-workspace-replay")) {
                    Icon(AppIcons.Close, "关闭回放", Modifier.size(16.dp), tint = colors.onSurfaceVariant)
                }
            }
        }
        // Virtual tabs never participate in chart ordering, persistence or limits.
        if (copy != null) {
            val active = selected == COPY_TAB
            val ink = if (active) colors.primary else colors.onSurfaceVariant
            Row(Modifier.height(if (titleBarStyle) 40.dp else 32.dp).activeTab(active)
                .clip(RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp))
                .background(if (active) colors.surface else colors.surfaceContainerHigh).menuFeedback(enabled = !active)
                .detachableTab(COPY_TAB)
                .clickable { onSelect(COPY_TAB) }.testTag("workspace-tab-copy")
                .padding(start = 13.dp, end = 5.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(AppIcons.CopyTrading, null, Modifier.size(17.dp), tint = ink)
                Text(reviewText("复制", "Copy"), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = ink)
                if (copy.direction != 0) StatusDot(if (copy.direction < 0) palette.Loss else palette.UpText, size = 7.dp)
                if (detachable) IconButton({ onDetach(COPY_TAB) }, Modifier.size(25.dp).testTag("detach-workspace-copy")) {
                    Icon(AppIcons.OpenInNew, reviewText("弹出复制窗口", "Open Copy in a separate window"),
                        Modifier.size(15.dp), tint = colors.onSurfaceVariant)
                }
                IconButton({ onClose(COPY_TAB) }, Modifier.size(if (touchSized) 40.dp else 25.dp)
                    .testTag("close-workspace-copy")) {
                    Icon(AppIcons.Close, reviewText("关闭复制标签页", "Close Copy tab"), Modifier.size(16.dp), tint = colors.onSurfaceVariant)
                }
            }
        }
        if (communityOpen) {
            val active = selected == COMMUNITY_TAB
            val ink = if (active) colors.primary else colors.onSurfaceVariant
            Row(Modifier.height(if (titleBarStyle) 40.dp else 32.dp).activeTab(active)
                .clip(RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp))
                .background(if (active) colors.surface else colors.surfaceContainerHigh).menuFeedback(enabled = !active)
                .clickable { onSelect(COMMUNITY_TAB) }.testTag("workspace-tab-community")
                .padding(start = 13.dp, end = 5.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(SettingsGlyph.group, null, Modifier.size(17.dp), tint = ink)
                Text("社区", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = ink)
                IconButton({ onClose(COMMUNITY_TAB) }, Modifier.size(if (touchSized) 40.dp else 25.dp)
                    .testTag("close-workspace-community")) {
                    Icon(AppIcons.Close, "关闭社区", Modifier.size(16.dp), tint = colors.onSurfaceVariant)
                }
            }
        }
    }
    val gap = Arrangement.spacedBy(4.dp)
    if (touchSized) {
        // Reserve the add action even when all of the available width is used by tabs.
        Row(strip, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = gap) {
            Row(Modifier.weight(1f, fill = false).fillMaxHeight().then(scrolling),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = gap, content = content)
            if (onAdd != null) WorkspaceAddButton(Modifier.size(40.dp).testTag("chart-new-workspace"), canAdd, launcher, onAdd)
        }
    } else {
        Row(strip.then(scrolling), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = gap) {
            content()
            if (onAdd != null) WorkspaceAddButton(Modifier.size(32.dp).testTag("chart-new-workspace"), canAdd, launcher, onAdd)
        }
    }
}

@Composable
internal fun ReplayBadge() {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.clip(RoundedCornerShape(5.dp)).background(colors.primary)
        .padding(horizontal = 7.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(AppIcons.ReplayEntry, null, Modifier.size(15.dp), tint = colors.onPrimary)
        Text("回放", color = colors.onPrimary, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
    }
}
