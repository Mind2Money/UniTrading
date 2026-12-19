package com.unitrading.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal enum class GuideTarget(val preferBeside: Boolean = false, val preferAbove: Boolean = false) {
    ACCOUNT, MARKET, CONTRACT_BINDING(true), INTERVAL, CHART, ALERTS(true), DRAWINGS(true), DRAWING_TOGGLE(true), FAVORITES, TABS, TAB_DETACH, PANELS(true),
    REPLAY_PRODUCTS(preferAbove = true), REPLAY_DATES, REPLAY_CLOCK, REPLAY_PLAY, REPLAY_PACE, REPLAY_LAYOUT, REPLAY_RESTART, REPLAY_CONTROLS,
    SETTINGS_ACCOUNT(true), SETTINGS_TRADING(true), SETTINGS_RISK(true), SETTINGS_APPEARANCE(true), SETTINGS_LAYOUT,
    SETTINGS_NOTIFICATIONS(true), SETTINGS_LOGINS(true), SETTINGS_DEMO(true), SETTINGS_UPDATES(true), SETTINGS_OTHER(true),
}

internal val GuideAnchorTargetKey = SemanticsPropertyKey<GuideTarget>("GuideAnchorTarget")

internal data class GuideLocation(val target: GuideTarget, val root: LayoutCoordinates, val bounds: Rect)

/** Registrations belong to their compose root so a detached window cannot take over the main window's highlight. */
@Stable
internal class GuideAnchors {
    private val locations = mutableStateMapOf<Any, GuideLocation>()
    var highlight by mutableStateOf<Any?>(null)
    var activeTarget by mutableStateOf<GuideTarget?>(null)

    fun update(id: Any, target: GuideTarget, coordinates: LayoutCoordinates) {
        if (coordinates.isAttached) {
            locations[id] = GuideLocation(target, coordinates.findRootCoordinates(), coordinates.boundsInWindow())
        }
    }

    fun remove(id: Any) { locations.remove(id) }

    fun find(root: LayoutCoordinates?, targets: List<GuideTarget>): Map.Entry<Any, GuideLocation>? = targets.firstNotNullOfOrNull { target ->
        locations.entries.firstOrNull { (_, anchor) ->
            anchor.root === root && anchor.target == target && anchor.bounds.width > 1f && anchor.bounds.height > 1f
        }
    }
}

internal val LocalGuideAnchors = staticCompositionLocalOf<GuideAnchors?> { null }

internal fun Modifier.guideAnchor(
    target: GuideTarget, registry: GuideAnchors? = null, revealInScroll: Boolean = false,
): Modifier = composed {
    val anchors = registry ?: LocalGuideAnchors.current ?: return@composed Modifier
    val id = remember(anchors, target) { Any() }
    val color = MaterialTheme.colorScheme.primary
    DisposableEffect(anchors, id) { onDispose { anchors.remove(id) } }
    val reveal = if (revealInScroll) {
        val requester = remember { BringIntoViewRequester() }
        val active = anchors.activeTarget == target
        LaunchedEffect(active, requester) {
            if (active) {
                withFrameNanos { }
                requester.bringIntoView()
            }
        }
        Modifier.bringIntoViewRequester(requester)
    } else Modifier
    val measured = reveal.onGloballyPositioned { anchors.update(id, target, it) }
        .semantics { this[GuideAnchorTargetKey] = target }
    // The native title row is outside the workspace overlay. Its tab strip draws its own outline.
    if (registry == null) measured else measured.drawWithContent {
        drawContent()
        if (anchors.highlight === id) {
            val stroke = 2.dp.toPx()
            drawRoundRect(color, Offset(stroke / 2, stroke / 2),
                Size((size.width - stroke).coerceAtLeast(0f), (size.height - stroke).coerceAtLeast(0f)),
                CornerRadius(6.dp.toPx()), style = Stroke(stroke))
        }
    }
}

internal data class GuideStep(val title: String, val text: String, val targets: List<GuideTarget>)

internal fun workspaceGuideSteps(tabs: Boolean, detachable: Boolean, range: Boolean, tablet: Boolean, compact: Boolean) = buildList {
    add(GuideStep("切换交易账户",
        if (tablet) "点右上方账户栏。「选择账户」切换已连接的平台登录，「子账户」选择该登录下的交易子账户。"
        else if (compact) "用上方账户栏切换已连接的平台登录和交易子账户。"
        else "顶部「平台」切换已连接的登录，「子账户」选择该登录下的交易子账户。两处显示当前选择。",
        listOf(GuideTarget.ACCOUNT, GuideTarget.CHART)))
    add(GuideStep("行情与自选",
        (if (compact) "打开导航栏的「行情」。" else "从右侧打开「行情」。") +
            "点 + 搜索并添加品种，点铅笔编辑自选。刷新按钮会重新核对自选中连续合约的报价月份。",
        listOf(GuideTarget.MARKET, GuideTarget.PANELS)))
    add(GuideStep("修改绑定合约",
        "在「行情」自选列表中，右键点击或长按 Tradovate 连续合约（如 @ES）。核对合约代码和到期日，选择未到期的合约，点击「确认绑定」。报价和新订单将使用所选合约，已有持仓和挂单不变。",
        listOf(GuideTarget.CONTRACT_BINDING, GuideTarget.MARKET, GuideTarget.PANELS)))
    add(GuideStep("周期与 Range K",
        "点 1m、5m 等切换时间周期，周期菜单可管理收藏。" + if (range)
            "Range 按价格范围成柱，10r 表示 10 个最小价格跳动。可选预设值，也可自定义。" else
            "支持 Range 的行情源可按价格范围成柱，10r 表示 10 个最小价格跳动。",
        listOf(GuideTarget.INTERVAL, GuideTarget.CHART)))
    add(GuideStep("图表工具",
        "顶部可切换图表样式、管理指标和图层。「布局」设置同一标签页显示几张图，也可设置实时分屏同步。回放与图表全屏也在这一栏。",
        listOf(GuideTarget.CHART)))
    add(GuideStep("创建和管理警报",
        "给 MNQ 设置 26600 的价格警报后，可拖动图表上的铃铛价签改价。点指标旁的铃铛可创建指标警报。在「监控时段」选择星期、时间和时区。点实心铃铛查看触发详情。关闭图表后仍在本机监控，请保持应用运行并连接行情。",
        listOf(GuideTarget.ALERTS, GuideTarget.CHART)))
    add(GuideStep("绘图工具",
        "在图表左侧打开绘图工具。展开分类可选择工具，点工具旁的星标可加入收藏。",
        listOf(GuideTarget.DRAWINGS, GuideTarget.DRAWING_TOGGLE)))
    add(GuideStep("收藏工具栏",
        "点绘图工具旁的星标后，可在图上的收藏栏快速使用。拖动收藏栏的手柄可换位置。",
        listOf(GuideTarget.FAVORITES, GuideTarget.DRAWINGS, GuideTarget.DRAWING_TOGGLE)))
    if (tabs) add(GuideStep("图表标签页",
        "点顶部 + 新建标签，点标签切换整套图表，左右拖动可排序。每个标签可保留自己的品种、周期和分屏。",
        listOf(GuideTarget.TABS)))
    if (tabs && detachable) add(GuideStep("弹出与收回标签",
        "点弹出图标或拖离标签栏，把布局移到独立窗口。只剩一个标签时，主窗口会保留相同的图表副本。点独立窗口的「收回标签」可返回主窗口。",
        listOf(GuideTarget.TAB_DETACH, GuideTarget.TABS)))
    add(GuideStep(if (compact) "紧凑窗口导航" else "展开与收起面板",
        if (compact) "用导航栏切换账户、行情、图表和设置。"
        else "最右侧图标用来展开或收起行情、下单、持仓、分析等面板。底部箭头展开或收起交易区，齿轮打开设置。",
        listOf(GuideTarget.PANELS)))
}

internal val replaySetupGuideSteps = listOf(
    GuideStep("选择连续合约",
        "展开列表，选择一个或多个支持回放的连续合约。多选时，最早日期以所选品种都可用的历史为准。",
        listOf(GuideTarget.REPLAY_PRODUCTS)),
    GuideStep("选择回放日期",
        "填写起止日期，或点「随机开始」生成日期。准备好后点「开始回放」。",
        listOf(GuideTarget.REPLAY_DATES)),
)

internal val replayGuideSteps = listOf(
    GuideStep("回放时间",
        "时钟显示回放推进到的历史时间。分屏图表共用这个时间。",
        listOf(GuideTarget.REPLAY_CLOCK)),
    GuideStep("播放和单步",
        "点播放或暂停控制自动推进。点击右侧箭头或按空格键，按当前步长推进一次。",
        listOf(GuideTarget.REPLAY_PLAY, GuideTarget.REPLAY_CONTROLS)),
    GuideStep("速度和步长",
        "倍速控制自动推进的快慢，步长控制每次推进多少历史时间。回放控制栏也可收起或浮动。",
        listOf(GuideTarget.REPLAY_PACE, GuideTarget.REPLAY_CONTROLS)),
    GuideStep("回放布局",
        "在「布局」选择分屏，设置是否同步商品代码、周期、十字线、时间和日期范围。各图始终共用回放时钟。向左查看更早的历史。",
        listOf(GuideTarget.REPLAY_LAYOUT, GuideTarget.CHART)),
    GuideStep("重新开始与保存",
        "点「重新开始」可选择是否保存本次记录，再回到原选定的开始日期。",
        listOf(GuideTarget.REPLAY_RESTART, GuideTarget.REPLAY_CONTROLS)),
)

@Composable
internal fun InterfaceGuideHost(
    offer: Boolean,
    steps: List<GuideStep>,
    tag: String,
    onFinish: () -> Unit,
    modifier: Modifier = Modifier,
    visible: Boolean = true,
    content: @Composable () -> Unit,
) {
    val anchors = remember { GuideAnchors() }
    CompositionLocalProvider(LocalGuideAnchors provides anchors.takeIf { offer }) {
        Box(modifier) {
            content()
            if (offer) InterfaceGuideOverlay(anchors, steps, tag, offer = true, visible = visible,
                welcome = false, onFinish = onFinish)
        }
    }
}

internal fun guideCardPosition(
    target: Rect?, viewport: IntSize, card: IntSize, inset: Int, gap: Int, preferSide: Boolean = false,
    preferAbove: Boolean = false,
): IntOffset {
    val maxX = (viewport.width - card.width - inset).coerceAtLeast(inset)
    val maxY = (viewport.height - card.height - inset).coerceAtLeast(inset)
    if (target == null) return IntOffset(
        ((viewport.width - card.width) / 2).coerceIn(inset, maxX),
        ((viewport.height - card.height) / 2).coerceIn(inset, maxY),
    )
    val x = target.left.roundToInt().coerceIn(inset, maxX)
    val y = target.top.roundToInt().coerceIn(inset, maxY)
    // Native Windows tabs sit just above the workspace's coordinate origin.
    if (target.bottom <= 0) return IntOffset(x, inset)
    val below = IntOffset(x, target.bottom.roundToInt() + gap)
    val above = IntOffset(x, target.top.roundToInt() - gap - card.height)
    val right = IntOffset(target.right.roundToInt() + gap, y)
    val left = IntOffset(target.left.roundToInt() - gap - card.width, y)
    val candidates = when {
        preferSide -> listOf(right, left, below, above)
        preferAbove -> listOf(above, below, right, left)
        else -> listOf(below, above, right, left)
    }
    candidates.firstOrNull { it.x in inset..maxX && it.y in inset..maxY }?.let { return it }
    // In a cramped window, keep navigation on screen and cover as little of the control as possible.
    return candidates.map { IntOffset(it.x.coerceIn(inset, maxX), it.y.coerceIn(inset, maxY)) }.minBy { offset ->
        val overlap = target.intersect(Rect(offset.x.toFloat(), offset.y.toFloat(),
            (offset.x + card.width).toFloat(), (offset.y + card.height).toFloat()))
        overlap.width.coerceAtLeast(0f) * overlap.height.coerceAtLeast(0f)
    }
}

/** The callout is confined to its window and leaves the highlighted controls available. */
@Composable
internal fun BoxScope.InterfaceGuideOverlay(
    anchors: GuideAnchors,
    steps: List<GuideStep>,
    tag: String,
    offer: Boolean,
    onFinish: () -> Unit,
    request: Int = 0,
    visible: Boolean = true,
    welcome: Boolean = true,
) {
    var index by remember(request, welcome) { mutableIntStateOf(if (welcome && request == 0) -1 else 0) }
    var dismissed by remember(request) { mutableStateOf(false) }
    val showing = visible && !dismissed && (offer || request > 0) && steps.isNotEmpty()
    val step = steps.getOrNull(index.coerceAtMost(steps.lastIndex))
    var origin by remember { mutableStateOf(Offset.Zero) }
    var root by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val anchor = if (showing) anchors.find(root, step?.targets ?: listOf(GuideTarget.CHART)) else null
    SideEffect {
        anchors.highlight = anchor?.key
        anchors.activeTarget = if (showing) step?.targets?.firstOrNull() else null
    }
    DisposableEffect(anchors) {
        onDispose {
            anchors.highlight = null
            anchors.activeTarget = null
        }
    }
    if (!showing) return

    val outline = MaterialTheme.colorScheme.primary
    Box(Modifier.matchParentSize().onGloballyPositioned {
        origin = it.positionInWindow()
        root = it.findRootCoordinates()
    }) {
        val location = anchor?.value
        val target = location?.bounds?.translate(-origin)
        if (target != null) Canvas(Modifier.matchParentSize()) {
            val rect = target.intersect(Rect(Offset.Zero, size))
            if (rect.width > 2f && rect.height > 2f)
                drawRoundRect(outline, rect.topLeft, rect.size, CornerRadius(6.dp.toPx()), style = Stroke(2.dp.toPx()))
        }
        if (step != null && target == null) return@Box
        fun finish() { dismissed = true; onFinish() }
        val shape = MaterialTheme.shapes.large
        Layout(modifier = Modifier.matchParentSize(), content = {
            Column(Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite }
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, shape)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
                .pointerInput(Unit) { }
                .padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(step?.title ?: "认识主界面", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                Text(step?.text ?: "快速查看图表、自选、绘图和工作区常用入口。",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(::finish, Modifier.testTag("$tag-skip"), contentPadding = PaddingValues(horizontal = 8.dp)) { Text("跳过") }
                    Spacer(Modifier.weight(1f))
                    if (index > 0) TextButton({ index = index.coerceAtMost(steps.lastIndex) - 1 }, Modifier.testTag("$tag-back"),
                        contentPadding = PaddingValues(horizontal = 8.dp)) { Text("上一步") }
                    Button(onClick = {
                        if (step != null && index >= steps.lastIndex) finish() else index++
                    }, Modifier.testTag("$tag-next"), contentPadding = PaddingValues(horizontal = 12.dp)) {
                        Text(when { step == null -> "开始引导"; index >= steps.lastIndex -> "完成"; else -> "下一步" })
                    }
                }
            }
        }) { measurables, constraints ->
            val viewport = IntSize(constraints.maxWidth, constraints.maxHeight)
            val inset = minOf(8.dp.roundToPx(), viewport.width / 2, viewport.height / 2)
            val maxWidth = minOf(356.dp.roundToPx(), viewport.width - 2 * inset)
            val width = if (location?.target == GuideTarget.MARKET && target != null && target.width >= 224.dp.toPx())
                minOf(maxWidth, target.width.roundToInt()) else maxWidth
            val card = measurables.single().measure(constraints.copy(minWidth = width, maxWidth = width,
                minHeight = 0, maxHeight = viewport.height - 2 * inset))
            val offset = guideCardPosition(target, viewport, IntSize(card.width, card.height), inset, 8.dp.roundToPx(),
                preferSide = location?.target?.preferBeside == true, preferAbove = location?.target?.preferAbove == true)
            layout(viewport.width, viewport.height) { card.place(offset.x, offset.y) }
        }
    }
}
