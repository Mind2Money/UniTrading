package com.unitrading.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.unitrading.app.BeginnerGuide
import kotlin.math.roundToInt

private class GuideAnchors {
    val bounds = mutableStateMapOf<String, Rect>()
}

private val LocalGuideAnchors = staticCompositionLocalOf<GuideAnchors?> { null }

@Composable
internal fun Modifier.guideAnchor(name: String): Modifier {
    val anchors = LocalGuideAnchors.current ?: return this
    DisposableEffect(anchors, name) {
        onDispose { anchors.bounds.remove(name) }
    }
    return onGloballyPositioned { coordinates ->
        val next = coordinates.boundsInWindow()
        if (anchors.bounds[name] != next) anchors.bounds[name] = next
    }
}

private data class GuideStep(val anchor: String, val title: String, val description: String, val unavailable: String)

private val guideSteps = listOf(
    GuideStep("chart", "图表与周期", "查看 K 线，切换周期和交易时段，使用指标或绘图工具。", "进入图表页面即可查看。"),
    GuideStep("market", "行情与品种", "在行情列表中选择品种，添加自选，并查看买卖报价。", "打开行情栏或行情页面即可查看。"),
    GuideStep("order", "下单", "选择下单方式、方向和数量，设置止损与止盈后检查订单。", "打开下单栏或点击图表下方的下单按钮。"),
    GuideStep("positions", "持仓与订单", "查看持仓和挂单，并在这里管理止盈止损、撤单或平仓。", "打开交易区或持仓页面即可查看。"),
    GuideStep("chart", "历史回放", "在图表工具栏打开回放，选择起点和更新周期，在模拟账户中练习。", "进入图表页面即可查看回放入口。"),
    GuideStep("chart", "设置", "在设置中调整图表、交易和风控选项，也可以随时重新打开新手引导。", "打开设置即可重新查看引导。"),
)

/** Kept in the workspace window so the highlight follows resized and split panels. */
@Composable
internal fun GuideWorkspace(guide: BeginnerGuide, onStep: (String) -> Unit, content: @Composable () -> Unit) {
    val anchors = remember { GuideAnchors() }
    val showing by guide.showing.collectAsState()
    var step by remember { mutableIntStateOf(0) }
    LaunchedEffect(guide) { guide.showFirstTime() }
    LaunchedEffect(showing) {
        if (showing) { step = 0; onStep(guideSteps[0].anchor) }
    }
    CompositionLocalProvider(LocalGuideAnchors provides anchors) {
        Box(Modifier.fillMaxSize()) {
            content()
            if (showing) {
                BeginnerGuideOverlay(guideSteps[step], step, anchors, onSkip = guide::finish,
                    onPrevious = { if (step > 0) { step--; onStep(guideSteps[step].anchor) } },
                    onNext = {
                        if (step == guideSteps.lastIndex) guide.finish()
                        else { step++; onStep(guideSteps[step].anchor) }
                    })
            }
        }
    }
}

@Composable
private fun BeginnerGuideOverlay(step: GuideStep, index: Int, anchors: GuideAnchors,
    onSkip: () -> Unit, onPrevious: () -> Unit, onNext: () -> Unit) {
    var host by remember { mutableStateOf(Rect.Zero) }
    var cardSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val target = anchors.bounds[step.anchor]?.let {
        Rect(it.left - host.left, it.top - host.top, it.right - host.left, it.bottom - host.top)
    }
    BoxWithConstraints(Modifier.fillMaxSize().onGloballyPositioned { host = it.boundsInWindow() }.testTag("beginner-guide")) {
        val width = with(density) { maxWidth.toPx() }
        val height = with(density) { maxHeight.toPx() }
        val cut = target?.let { Rect(it.left.coerceIn(0f, width), it.top.coerceIn(0f, height),
            it.right.coerceIn(0f, width), it.bottom.coerceIn(0f, height)) }
            ?.takeIf { it.width > 1 && it.height > 1 }
        Canvas(Modifier.matchParentSize().pointerInput(Unit) {
            awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
        }) {
            val shade = Color.Black.copy(alpha = .55f)
            if (cut == null) drawRect(shade)
            else {
                drawRect(shade, Offset.Zero, Size(size.width, cut.top))
                drawRect(shade, Offset(0f, cut.bottom), Size(size.width, size.height - cut.bottom))
                drawRect(shade, Offset(0f, cut.top), Size(cut.left, cut.height))
                drawRect(shade, Offset(cut.right, cut.top), Size(size.width - cut.right, cut.height))
                drawRoundRect(Color.White, Offset(cut.left, cut.top), Size(cut.width, cut.height),
                    cornerRadius = CornerRadius(8.dp.toPx()), style = Stroke(width = 2.dp.toPx()))
            }
        }
        val cardWidth = minOf(maxWidth - 24.dp, 330.dp).coerceAtLeast(0.dp)
        val cardPx = with(density) { cardWidth.toPx() }
        val gap = with(density) { 12.dp.toPx() }
        val x = if (cut != null && cut.left >= cardPx + gap * 2) (cut.left - cardPx - gap)
            else if (cut != null && width - cut.right >= cardPx + gap * 2) cut.right + gap else gap
        val desiredY = if (cut != null && cut.top > height / 2) gap else (height * .55f).coerceAtLeast(gap)
        val y = desiredY.coerceAtMost((height - cardSize.height - gap).coerceAtLeast(gap))
        Surface(Modifier.offset { IntOffset(x.roundToInt(), y.roundToInt()) }.width(cardWidth)
            .heightIn(max = (maxHeight - 24.dp).coerceAtLeast(0.dp))
            .onGloballyPositioned { cardSize = it.size }.testTag("beginner-guide-card"),
            shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface, shadowElevation = 8.dp) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${index + 1} / ${guideSteps.size}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(step.title, style = MaterialTheme.typography.titleMedium)
                Text(step.description, style = MaterialTheme.typography.bodyMedium)
                if (cut == null) Text(step.unavailable, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onSkip, Modifier.testTag("beginner-guide-skip")) { Text("跳过") }
                    Spacer(Modifier.weight(1f))
                    if (index > 0) TextButton(onPrevious, Modifier.testTag("beginner-guide-previous")) { Text("上一步") }
                    Button(onNext, Modifier.testTag("beginner-guide-next")) { Text(if (index == guideSteps.lastIndex) "完成" else "下一步") }
                }
            }
        }
    }
}
