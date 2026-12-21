package com.unitrading.chart

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.unitrading.app.alertTime
import com.unitrading.broker.Candle
import com.unitrading.ui.AppIcons
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.TradingColors
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

data class ChartAlertHit(val id: String, val name: String, val time: Long, val price: Long, val message: String)

class ChartAlertActions(
    val move: suspend (String, Long, Long) -> Boolean,
    val pause: (String) -> Unit,
    val duplicate: (String) -> Unit,
    val remove: (String) -> Unit,
)

internal data class AlertMove(val level: ChartAlertLevel, val scale: PriceScale, val price: Long = level.price)

internal class AlertGestures {
    var drag by mutableStateOf<AlertMove?>(null)
    var confirm by mutableStateOf<AlertMove?>(null)
    var menu by mutableStateOf<List<ChartAlertLevel>>(emptyList())
    var remove by mutableStateOf<ChartAlertLevel?>(null)
    var details by mutableStateOf<List<ChartAlertHit>>(emptyList())
    fun finish() {
        confirm = drag?.takeIf { it.price != it.level.price }
        drag = null
    }
}

internal fun List<AlertMark>.atLine(y: Float, tolerance: Float) =
    minByOrNull { abs(it.y - y) }?.takeIf { abs(it.y - y) <= tolerance }

/** Ignore empty time buckets, including session breaks. Do not snap an old alert to the current bar. */
internal fun alertHitIndex(bars: List<Candle>, periodMs: Long, time: Long): Int? {
    val found = bars.binarySearchBy(time) { it.timeMs }
    val index = if (found >= 0) found else -found - 2
    return index.takeIf { it >= 0 && time - bars[it].timeMs < periodMs }
}

@Composable
internal fun AlertHistoryMarks(hits: List<ChartAlertHit>, bars: List<Candle>, periodMs: Long,
    start: Double, step: Float, plot: Rect, scale: PriceScale, reserved: List<Rect>, gestures: AlertGestures) {
    val density = LocalDensity.current
    val ink = alertTint(TradingColors.Chart)
    val radius = with(density) { 9.dp.toPx() }
    val grouped = remember(hits, bars, periodMs) {
        hits.mapNotNull { hit -> alertHitIndex(bars, periodMs, hit.time)?.let { it to hit } }
            .groupBy({ it.first }, { it.second })
    }
    if (plot.width < 2 * radius || plot.height < 2 * radius) return
    val occupied = reserved.toMutableList()
    for ((index, events) in grouped) {
        val center = plot.left + (index - start + .5).toFloat() * step
        val priceY = scale.y(events.first().price)
        if (center !in plot.left..plot.right || priceY !in plot.top..plot.bottom) continue
        // The latest candle often has less than half an icon of free space before the price axis.
        val x = center.coerceIn(plot.left + radius, plot.right - radius)
        val y = priceY.coerceIn(plot.top + radius, plot.bottom - radius)
        val box = listOf(0, -1, 1, -2, 2).firstNotNullOfOrNull { row ->
            val cy = y + row * radius * 2.2f
            val rect = Rect(x - radius, cy - radius, x + radius, cy + radius)
            rect.takeIf { rect.top >= plot.top && rect.bottom <= plot.bottom && occupied.none { it.overlaps(rect) } }
        } ?: continue
        occupied += box
        Box(Modifier.offset { IntOffset(box.left.roundToInt(), box.top.roundToInt()) }.size(18.dp)
            .clip(RoundedCornerShape(50)).background(ink).testTag("alert-hit-${events.first().id}")
            .clickable(role = Role.Button) { gestures.details = events }, contentAlignment = Alignment.Center) {
            Icon(AppIcons.Notifications, "警报历史", Modifier.size(13.dp), TradingColors.Chart)
        }
    }
}

@Composable
internal fun AlertDialogs(gestures: AlertGestures, actions: ChartAlertActions?, format: (Long) -> String) {
    val scope = rememberCoroutineScope()
    gestures.confirm?.let { move ->
        var busy by remember(move) { mutableStateOf(false) }
        var failed by remember(move) { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { if (!busy) gestures.confirm = null },
            title = { Text("修改警报价格？") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text(move.level.name)
                Text("${format(move.level.price)}   →   ${format(move.price)}", color = TradingColors.Accent,
                    style = MaterialTheme.typography.titleLarge)
                if (failed) Text("无法移动，请检查警报状态或区间上下限。", color = TradingColors.Loss)
            } },
            confirmButton = { TextButton({
                busy = true
                scope.launch {
                    if (actions?.move?.invoke(move.level.id, move.level.price, move.price) == true) gestures.confirm = null
                    else failed = true
                    busy = false
                }
            }, Modifier.testTag("alert-move-confirm"), enabled = !busy) { Text("确认") } },
            dismissButton = { TextButton({ gestures.confirm = null }, enabled = !busy) { Text("取消") } })
    }
    gestures.remove?.let { level ->
        AlertDialog(onDismissRequest = { gestures.remove = null }, title = { Text("删除这条警报？") },
            text = { Text(level.name) },
            confirmButton = { TextButton({ actions?.remove?.invoke(level.id); gestures.remove = null },
                Modifier.testTag("alert-chart-remove-confirm")) { Text("删除") } },
            dismissButton = { TextButton({ gestures.remove = null }) { Text("取消") } })
    }
    if (gestures.details.isNotEmpty()) AlertDialog(onDismissRequest = { gestures.details = emptyList() },
        title = { Text("警报历史") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            gestures.details.forEach { hit ->
                Text(hit.name, style = MaterialTheme.typography.titleMedium)
                Text("${alertTime(hit.time)}  ·  ${format(hit.price)}", color = TradingColors.Accent)
                Text(hit.message)
                HorizontalDivider()
            }
        } },
        confirmButton = { TextButton({ gestures.details = emptyList() }) { Text("关闭") } })
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AlertMarkLabels(marks: List<AlertMark>, style: TextStyle, onEdit: (String) -> Unit,
    actions: ChartAlertActions?, gestures: AlertGestures, scale: PriceScale, tick: Long, hover: Offset?) {
    val density = LocalDensity.current
    val back = TradingColors.Chart
    val ink = alertTint(back)
    val shape = RoundedCornerShape(6.dp)
    val currentScale by rememberUpdatedState(scale)
    val hoveredLine = hover?.let { marks.atLine(it.y, 5 * density.density) }
    marks.forEach { mark ->
        val box = mark.bounds ?: return@forEach
        val first = mark.levels.first()
        key(first.price) {
            val interaction = remember { MutableInteractionSource() }
            val hovered by interaction.collectIsHoveredAsState()
            val shortcuts = remember { MutableInteractionSource() }
            val overShortcuts by shortcuts.collectIsHoveredAsState()
            val single = mark.levels.singleOrNull()
            val movable = single?.movable == true && actions != null
            val width = with(density) { box.width.toDp() }
            val height = with(density) { box.height.toDp() }
            Box(Modifier.offset { IntOffset(box.left.roundToInt(), box.top.roundToInt()) }) {
                Row(Modifier.size(width, height)
                    .clip(shape).background(lerp(back, ink, .12f)).border(1.dp, ink.copy(alpha = .65f), shape)
                    .testTag("chart-alert-${first.price}").hoverable(interaction)
                    .pointerInput(mark.levels) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                                    event.changes.forEach { it.consume() }
                                    gestures.menu = mark.levels
                                }
                            }
                        }
                    }
                    .then(if (!movable) Modifier else Modifier.pointerInput(first, tick) {
                        var delta = 0f
                        detectDragGestures(onDragStart = {
                            delta = 0f
                            gestures.drag = AlertMove(first, currentScale)
                        }, onDragCancel = { gestures.drag = null }, onDragEnd = gestures::finish) { change, amount ->
                            change.consume()
                            delta += amount.y
                            gestures.drag?.let { move ->
                                gestures.drag = move.copy(price = move.scale.price(move.scale.y(first.price) + delta, tick))
                            }
                        }
                    })
                    .combinedClickable(role = Role.Button, onLongClick = { gestures.menu = mark.levels },
                        onClick = { if (single != null) onEdit(single.id) else gestures.menu = mark.levels }),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
                    Icon(AppIcons.Notifications, "警报", Modifier.size(15.dp), ink)
                    Text(mark.label, style = style, color = ink, maxLines = 1)
                }
                com.unitrading.ui.DesktopContextScale {
                    if (gestures.menu == mark.levels) DropdownMenu(true, { gestures.menu = emptyList() }) {
                        mark.levels.forEach { level ->
                            DropdownMenuItem(text = { Text(level.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                leadingIcon = { Icon(AppIcons.Edit, "编辑") },
                                onClick = { gestures.menu = emptyList(); onEdit(level.id) }, modifier = Modifier.testTag("chart-alert-edit-${level.id}"))
                            if (actions != null) {
                                DropdownMenuItem({ Text("暂停") }, { gestures.menu = emptyList(); actions.pause(level.id) },
                                    leadingIcon = { Icon(AppIcons.Pause, null) },
                                    modifier = Modifier.testTag("chart-alert-pause-${level.id}"))
                                DropdownMenuItem({ Text("复制警报") }, { gestures.menu = emptyList(); actions.duplicate(level.id) },
                                    leadingIcon = { Icon(AppIcons.Add, null) },
                                    modifier = Modifier.testTag("chart-alert-copy-${level.id}"))
                                DropdownMenuItem({ Text("删除") }, { gestures.menu = emptyList(); gestures.remove = level },
                                    leadingIcon = { Icon(AppIcons.Delete, null) },
                                    modifier = Modifier.testTag("chart-alert-delete-${level.id}"))
                                if (single == null) HorizontalDivider()
                            }
                        }
                    }
                }
            }
            if ((hovered || overShortcuts || hoveredLine == mark) && gestures.drag == null && gestures.menu.isEmpty()) {
                val available = with(density) { (box.left - 8.dp.toPx()).coerceAtLeast(0f).toDp() }
                val w = minOf(available, 266.dp)
                if (w > 48.dp) Row(Modifier.offset {
                    IntOffset((box.left - w.toPx()).roundToInt(), box.top.roundToInt())
                }.width(w).height(height).hoverable(shortcuts).background(lerp(back, ink, .12f), shape).padding(start = 7.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(first.name, Modifier.weight(1f), style = style, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (w >= 196.dp && actions != null && single != null && (hovered || overShortcuts)) {
                        @Composable fun shortcut(icon: androidx.compose.ui.graphics.vector.ImageVector, name: String, click: () -> Unit) {
                            Box(Modifier.width(26.dp).fillMaxHeight().clickable(role = Role.Button, onClick = click),
                                contentAlignment = Alignment.Center) { Icon(icon, name, Modifier.size(15.dp), ink) }
                        }
                        shortcut(AppIcons.Edit, "编辑") { onEdit(first.id) }
                        shortcut(AppIcons.Pause, "暂停") { actions.pause(first.id) }
                        shortcut(AppIcons.Add, "复制警报") { actions.duplicate(first.id) }
                        shortcut(AppIcons.Delete, "删除") { gestures.remove = first }
                    }
                }
            }
        }
    }
}
