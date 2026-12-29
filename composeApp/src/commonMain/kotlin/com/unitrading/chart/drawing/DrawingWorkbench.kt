package com.unitrading.chart.drawing

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.app.canAlert
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons
import com.unitrading.ui.reviewText
import com.unitrading.ui.ChartColorButton
import com.unitrading.ui.ChartSettingsSlider
import com.unitrading.ui.DialogActionButton
import com.unitrading.ui.DialogCancelButton
import com.unitrading.ui.TradingFormDialog
import com.unitrading.ui.workspaceDialogs
import kotlin.math.roundToInt

@Composable
internal fun ToolChip(title: String, tag: String, active: Boolean = false, dot: Color? = null, action: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.padding(2.dp).height(28.dp).clip(MaterialTheme.shapes.extraSmall)
        .background(if (active) colors.primaryContainer else colors.surfaceVariant.copy(alpha = .48f))
        .clickable(role = Role.Button, onClick = action).testTag(tag).padding(horizontal = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        if (dot != null) Box(Modifier.size(8.dp).background(dot, CircleShape))
        Text(title, maxLines = 1, style = MaterialTheme.typography.labelMedium,
            color = if (active) colors.onPrimaryContainer else colors.onSurface)
    }
}

@Composable
internal fun RectangleActions(drawings: ChartDrawings, d: Drawing, locked: Boolean, onAlert: ((Drawing) -> Unit)?) {
    var editing by remember(d.id) { mutableStateOf<Int?>(null) }
    val s = d.style
    fun extend(left: Boolean, right: Boolean) {
        val reset = s.extendLeft == left && s.extendRight == right
        drawings.update(d.copy(style = s.copy(extendLeft = left && !reset, extendRight = right && !reset)))
    }
    if (!locked || onAlert != null && d.canAlert()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 3.dp)) {
        if (!locked) {
            ToolChip("← 左延伸", "zone-left", s.extendLeft && !s.extendRight) { extend(true, false) }
            ToolChip("右延伸 →", "zone-right", s.extendRight && !s.extendLeft) { extend(false, true) }
            ToolChip("↔ 双向", "zone-both", s.extendRight && s.extendLeft) { extend(true, true) }
            ToolChip("中线", "zone-middle", s.showMiddle) { drawings.update(d.copy(style = s.copy(showMiddle = !s.showMiddle))) }
        }
        if (onAlert != null && d.canAlert()) ToolChip("区域提醒", "zone-alert") { onAlert(d) }
    }
    if (locked) return
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(start = 3.dp, end = 3.dp, bottom = 3.dp)) {
        drawings.presets.forEachIndexed { index, p ->
            ToolChip(p.name, "zone-preset-$index", s.fill == p.color && d.text == p.text, colorOf(p.color)) {
                drawings.applyPreset(p)
            }
        }
        ToolChip("编辑预设", "zone-edit") { editing = 0 }
    }
    editing?.let { index ->
        val source = drawings.presets.getOrNull(index) ?: return@let
        var draft by remember(index, source) { mutableStateOf(source) }
        val body: @Composable () -> Unit = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    drawings.presets.forEachIndexed { i, p ->
                        ToolChip(p.name, "zone-choose-$i", index == i, colorOf(p.color)) { editing = i }
                    }
                }
                OutlinedTextField(draft.name, { draft = draft.copy(name = it.take(12)) }, Modifier.fillMaxWidth(),
                    singleLine = true, label = { Text("预设名称") })
                OutlinedTextField(draft.text, { draft = draft.copy(text = it) }, Modifier.fillMaxWidth(),
                    label = { Text("应用时替换为以下文字") }, maxLines = 4)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("边框与填充", Modifier.weight(1f))
                    ChartColorButton("区域颜色", draft.color, "zone-color", showHex = true, showAlpha = false) {
                        draft = draft.copy(color = it)
                    }
                }
                Text("填充透明度 ${100 - draft.opacity}%")
                ChartSettingsSlider(1f - draft.opacity / 100f, { draft = draft.copy(opacity = ((1f - it) * 100).roundToInt()) },
                    Modifier.fillMaxWidth().testTag("zone-alpha"))
                TextButton({ draft = zonePresets[index] }) { Text("恢复本项默认值") }
            }
        }
        fun close() { editing = null }
        fun save() { drawings.setPreset(index, draft.copy(name = draft.name.trim())); close() }
        if (workspaceDialogs) TradingFormDialog(onDismissRequest = ::close, title = { Text("矩形预设") }, text = body,
            confirmButton = { DialogActionButton(::save, enabled = draft.name.isNotBlank()) { Text("保存预设") } },
            dismissButton = { DialogCancelButton(::close) { Text("取消") } })
        else AlertDialog(onDismissRequest = ::close, title = { Text("矩形预设") }, text = body,
            confirmButton = { Button(::save, enabled = draft.name.isNotBlank()) { Text("保存预设") } },
            dismissButton = { TextButton(::close) { Text("取消") } })
    }
}

@Composable
internal fun BatchActions(drawings: ChartDrawings, d: Drawing) {
    val ids = drawings.selection
    val members = drawings.drawings.filter { it.id in ids }
    val groups = members.map { it.groupId }.distinct()
    val singleGroup = groups.size == 1 && groups.first() != null
    val colors = MaterialTheme.colorScheme
    Text(reviewText("已选 ${ids.size}", "${ids.size} selected"), style = MaterialTheme.typography.labelMedium,
        color = colors.onPrimaryContainer, modifier = Modifier.padding(end = 4.dp).clip(MaterialTheme.shapes.small)
            .background(colors.primaryContainer).padding(horizontal = 8.dp, vertical = 5.dp))
    if (!drawings.lockDrawings && members.none { it.locked }) {
        if (!singleGroup) ToolChip(reviewText("组合", "Group"), "drawing-group") { drawings.groupSelection(true) }
        if (groups.any { it != null }) ToolChip(reviewText("取消组合", "Ungroup"), "drawing-ungroup") { drawings.groupSelection(false) }
    }
    ActionIcon(AppIcons.VisibilityOff, "隐藏", "drawing-batch-hide", Modifier.size(32.dp), iconSize = 18.dp) { drawings.hide(d.id) }
}

@Composable
internal fun BoxScope.DrawingModeBanner(drawings: ChartDrawings) {
    if (drawings.peek) return
    val paste = drawings.pasting.isNotEmpty()
    if (!paste && !drawings.multiMode) return
    Surface(Modifier.align(Alignment.BottomCenter).padding(bottom = 46.dp), shape = MaterialTheme.shapes.small,
        tonalElevation = 4.dp, shadowElevation = 2.dp) {
        Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (paste) "单击放置 ${drawings.pasting.size} 个副本" else "依次点击图形多选 · 已选 ${drawings.selection.size}",
                style = MaterialTheme.typography.labelMedium)
            TextButton({ if (paste) drawings.cancelTool() else drawings.multiMode = false }) {
                Text(if (paste) "取消" else "完成")
            }
        }
    }
}
