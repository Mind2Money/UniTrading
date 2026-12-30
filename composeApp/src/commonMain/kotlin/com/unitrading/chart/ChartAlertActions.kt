package com.unitrading.chart

import com.unitrading.ui.WorkspaceDropdown
import com.unitrading.ui.WorkspaceMenuItem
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
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.unitrading.app.AlertRule
import com.unitrading.ui.DeleteAlertDialog
import com.unitrading.ui.MoveAlertDialog
import com.unitrading.ui.AppIcons
import com.unitrading.ui.WorkspaceIcons
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.TradingColors
import kotlin.math.abs
import kotlin.math.roundToInt

class ChartAlertActions internal constructor(
    internal val rule: (String) -> AlertRule?,
    val move: suspend (String, Long, Long) -> Boolean,
    val pause: (String) -> Unit,
    val duplicate: (String) -> Unit,
    val remove: suspend (String) -> Boolean,
)

internal data class AlertMove(val level: ChartAlertLevel, val scale: PriceScale, val price: Long = level.price)

internal class AlertGestures {
    var drag by mutableStateOf<AlertMove?>(null)
    var confirm by mutableStateOf<AlertMove?>(null)
    var menu by mutableStateOf<List<ChartAlertLevel>>(emptyList())
    var remove by mutableStateOf<ChartAlertLevel?>(null)
    fun finish() {
        confirm = drag?.takeIf { it.price != it.level.price }
        drag = null
    }
}

internal fun List<AlertMark>.atLine(y: Float, tolerance: Float) =
    minByOrNull { abs(it.y - y) }?.takeIf { abs(it.y - y) <= tolerance }

@Composable
internal fun AlertDialogs(gestures: AlertGestures, actions: ChartAlertActions?) {
    val move = gestures.confirm
    val remove = gestures.remove
    val level = move?.level ?: remove ?: return
    val rule = actions?.rule?.invoke(level.id)
    if (rule == null || actions == null) {
        LaunchedEffect(level) {
            gestures.confirm = null
            gestures.remove = null
        }
        return
    }
    if (move != null) {
        MoveAlertDialog(rule, level.price, move.price, dismiss = { gestures.confirm = null }) {
            actions.move(level.id, level.price, move.price)
        }
    } else {
        DeleteAlertDialog(rule, "alert-chart-remove-confirm", dismiss = { gestures.remove = null }) {
            actions.remove(level.id)
        }
    }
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
                    if (gestures.menu == mark.levels) AlertLevelMenu({ gestures.menu = emptyList() }) {
                        mark.levels.forEach { level ->
                            WorkspaceMenuItem(text = { Text(level.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                leadingIcon = { Icon(AppIcons.Edit, "编辑") },
                                onClick = { gestures.menu = emptyList(); onEdit(level.id) }, modifier = Modifier.testTag("chart-alert-edit-${level.id}"))
                            if (actions != null) {
                                WorkspaceMenuItem({ Text("暂停") }, { gestures.menu = emptyList(); actions.pause(level.id) },
                                    leadingIcon = { Icon(AppIcons.Pause, null) },
                                    modifier = Modifier.testTag("chart-alert-pause-${level.id}"))
                                WorkspaceMenuItem({ Text("复制警报") }, { gestures.menu = emptyList(); actions.duplicate(level.id) },
                                    leadingIcon = { Icon(AppIcons.Add, null) },
                                    modifier = Modifier.testTag("chart-alert-copy-${level.id}"))
                                WorkspaceMenuItem({ Text("删除") }, { gestures.menu = emptyList(); gestures.remove = level },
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
                        shortcut(WorkspaceIcons.copy, "复制警报") { actions.duplicate(first.id) }
                        shortcut(AppIcons.Delete, "删除") { gestures.remove = first }
                    }
                }
            }
        }
    }
}

@Composable
private fun AlertLevelMenu(dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    if (com.unitrading.ui.LocalTabletWorkspace.current) {
        TabletChartMenu(Modifier, dismiss, rememberScrollState(), content)
    } else {
        WorkspaceDropdown(true, dismiss, content = content)
    }
}
