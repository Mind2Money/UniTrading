package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text as RawText
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import com.unitrading.broker.orderflow.BubbleWindow
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.SnapshotStore
import com.unitrading.ui.LocalizedText as Text
import kotlinx.serialization.json.*

// Product shelves are local and shared across tabs. Keep the old, unscoped shelf readable.
internal data class FlowShelf(val items: Map<String, JsonObject> = emptyMap(), val selected: String? = null) {
    val active get() = selected?.let(items::get)
}

internal class FlowTemplates(private val store: SnapshotStore, val product: String? = null) {
    private val key = if (product == null) "templates-v1" else "templates-v2-" +
        product.encodeToByteArray().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    fun forProduct(code: String) = FlowTemplates(store, code)
    fun legacy() = FlowTemplates(store).read()

    fun shelf(): FlowShelf {
        val json = store.read(key) ?: return FlowShelf()
        val root = Json.parseToJsonElement(json).jsonObject
        val views = if (product == null) root else root.getValue("items").jsonObject
        val items = views.mapValues { (_, value) -> value.jsonObject }
        val selected = if (product == null) null else root["selected"]?.jsonPrimitive?.contentOrNull
        return FlowShelf(items, selected?.takeIf { it in items })
    }

    fun read() = shelf().items

    private fun persist(next: FlowShelf): FlowShelf {
        val views = JsonObject(next.items)
        val content = if (product == null) views else buildJsonObject {
            put("items", views)
            next.selected?.let { put("selected", it) }
        }
        store.write(key, content.toString())
        return next
    }

    fun select(before: FlowShelf, name: String?): FlowShelf {
        check(product != null && shelf() == before && (name == null || name in before.items))
        return persist(before.copy(selected = name))
    }

    fun update(name: String, expected: JsonObject?, controls: FlowControls?): Map<String, JsonObject> {
        val before = shelf()
        check(before.items[name] == expected)
        return edit(before, name, controls).items
    }

    // Save the selection and contents in one write. Never replace a change from a stale dialog.
    fun edit(before: FlowShelf, name: String, controls: FlowControls?): FlowShelf {
        require(name.isNotBlank() && name.length <= 40 && name == name.trim())
        check(shelf() == before)
        val items = before.items.toMutableMap()
        if (controls == null) items.remove(name) else items[name] = template(controls.viewSettings())
        val selected = if (controls != null && product != null) name else before.selected?.takeIf { it in items }
        return persist(FlowShelf(items, selected))
    }

    fun template(view: JsonObject): JsonObject = buildJsonObject {
        for ((field, value) in view) when {
            field == "tab" || field == "seconds" -> continue
            field.startsWith("panes-") -> {
                val pane = value as? JsonObject ?: continue
                val folded = (pane["folded"] as? JsonArray).orEmpty().filter {
                    (it as? JsonPrimitive)?.contentOrNull in studyKeys
                }
                put(field, JsonObject(pane + ("folded" to JsonArray(folded))))
            }
            else -> put(field, value)
        }
    }

    fun applyTo(controls: FlowControls, data: JsonObject) {
        val localFolds = FlowTool.entries.associateWith { tool ->
            controls.studiesFor(tool).collapsed.filterKeys { it !in studyKeys }
        }
        controls.restoreSettings(template(data))
        for ((tool, folds) in localFolds) with(controls.studiesFor(tool)) {
            collapsed.putAll(folds)
            expanded = null
            solo = null
        }
        controls.frozen = null
    }

    private val studyKeys = setOf(FlowPane.CVD.name, FlowPane.DELTA.name)
}

@Composable
internal fun FlowSettingsTool(icon: ImageVector, title: String, tag: String, modifier: Modifier, click: () -> Unit) {
    val c = TradingColors
    Row(modifier.height(if (LocalTabletWorkspace.current) 42.dp else 32.dp)
        .clip(RoundedCornerShape(6.dp)).menuFeedback().testTag(tag).clickable(role = Role.Button, onClick = click),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Icon(icon, null, Modifier.size(15.dp), c.Muted)
        Spacer(Modifier.width(6.dp))
        Text(title, color = c.Muted, fontSize = 12.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun TemplateAction(label: String, tag: String, enabled: Boolean = true, primary: Boolean = false,
                           danger: Boolean = false, click: () -> Unit) {
    val c = TradingColors
    val shape = RoundedCornerShape(7.dp)
    val fg = when { !enabled -> c.Muted; danger -> c.Loss; primary -> c.OnBrand; else -> c.Accent }
    val bg = when { !enabled -> c.Shell; primary -> c.Brand; else -> c.Surface }
    Box(Modifier.height(if (LocalTabletWorkspace.current) 40.dp else 33.dp).clip(shape)
        .background(bg).then(if (primary || danger) Modifier else Modifier.border(1.dp, c.Border, shape))
        .menuFeedback(enabled = enabled).testTag(tag).clickable(enabled = enabled, role = Role.Button, onClick = click)
        .padding(horizontal = if (primary) 13.dp else 10.dp), contentAlignment = Alignment.Center) {
        Text(label, color = fg, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
internal fun FlowTemplateSelector(book: FlowShelf?, controls: FlowControls, store: FlowTemplates,
                                  open: (replace: FlowShelf?) -> Unit) {
    val c = TradingColors
    val active = book?.selected
    val changed = active != null && book.active != store.template(controls.viewSettings())
    val shape = RoundedCornerShape(9.dp)
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        .background(c.Shell, shape).border(1.dp, c.Border, shape).padding(6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.weight(1f).clip(RoundedCornerShape(6.dp)).menuFeedback().testTag("flow-templates")
            .clickable(role = Role.Button, onClickLabel = reviewText("管理模板", "Manage templates")) { open(null) }
            .padding(horizontal = 6.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(SettingsGlyph.template, null, Modifier.size(17.dp), c.Accent)
            Column(Modifier.weight(1f)) {
                Text(if (changed) reviewText("本地模板 · 已修改", "Template · Edited") else "本地模板",
                    color = if (changed) c.Accent else c.Muted, fontSize = 11.sp, lineHeight = 16.sp, maxLines = 1)
                RawText(active ?: reviewText("记住上次设置", "Last settings"), color = c.Ink,
                    fontSize = 13.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(AppIcons.ChevronRight, null, Modifier.size(16.dp), c.Muted)
        }
        if (active != null) TemplateAction(reviewText("覆盖保存", "Overwrite"), "flow-template-overwrite",
            primary = changed) { open(book) }
        else TemplateAction(reviewText("保存模板", "Save as"), "flow-template-new") { open(null) }
    }
}

@Composable
private fun templateSummary(view: JsonObject): String {
    val minimum = (view["minimum"] as? JsonPrimitive)?.longOrNull
    val merge = (view["merge"] as? JsonPrimitive)?.booleanOrNull
    val sweep = (view["sweep"] as? JsonPrimitive)?.booleanOrNull
    val window = BubbleWindow.entries.firstOrNull { it.name == (view["window"] as? JsonPrimitive)?.contentOrNull }
    val gap = (view["adjacentMs"] as? JsonPrimitive)?.longOrNull
    val mode = when {
        merge == false -> reviewText("单笔", "Single")
        sweep == true -> reviewText("跨价扫单", "Sweep")
        merge == true -> reviewText("同价聚合", "Same price")
        else -> null
    }
    val time = when {
        merge != true || window == null -> null
        sweep == true && window == BubbleWindow.MS_5 ->
            if ((view["autoGap"] as? JsonPrimitive)?.booleanOrNull == true) reviewText("自动", "Auto")
            else "${gap ?: window.millis} ms"
        else -> "${window.millis} ms"
    }
    val size = minimum?.let { reviewText("≥ $it 张", "≥ $it lots") }
    return listOfNotNull(size, mode, time).joinToString("  ·  ")
}

@Composable
private fun TemplateComparison(saved: JsonObject, current: JsonObject) {
    val c = TradingColors
    val previous = templateSummary(saved)
    val updated = templateSummary(current)
    val oldBubble = saved["bubble"] as? JsonObject
    val newBubble = current["bubble"] as? JsonObject
    val oldOpacity = (oldBubble?.get("transparency") as? JsonPrimitive)?.intOrNull
    val newOpacity = (newBubble?.get("transparency") as? JsonPrimitive)?.intOrNull
    val opacityChanged = oldOpacity != null && newOpacity != null && oldOpacity != newOpacity
    val changed = (saved.keys + current.keys).filter { saved[it] != current[it] }
    val groups = mutableListOf<String>()
    if (oldBubble?.minus("transparency") != newBubble?.minus("transparency"))
        groups += reviewText("气泡显示", "Bubble display")
    if (BubbleZone.entries.any { it.name in changed }) groups += reviewText("分区规则", "Zone rules")
    if ("footprint" in changed || "grid" in changed) groups += reviewText("足迹", "Footprint")
    if (changed.any { it.startsWith("panes-") }) groups += reviewText("副图", "Panes")
    if (changed.any { it in listOf("threshold", "tapeSide", "bySize") }) groups += reviewText("逐笔", "Tape")
    if ("net" in changed || "ticks" in changed) groups += reviewText("分布", "Profile")
    if (changed.any { it in listOf("metric", "sliding", "placement", "bubbleSide", "details") })
        groups += reviewText("聚合筛选", "Aggregation and filters")
    Column(Modifier.fillMaxWidth().background(c.Shell, RoundedCornerShape(8.dp)).padding(12.dp)
        .testTag("flow-template-comparison"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (previous != updated) {
            RawText(reviewText("原设置  ", "Saved   ") + previous, color = c.Muted, fontSize = 13.sp)
            RawText(reviewText("新设置  ", "Current   ") + updated, color = c.Accent, fontSize = 13.sp)
        }
        if (opacityChanged) RawText(reviewText("气泡透明度", "Bubble transparency") + "   $oldOpacity% → $newOpacity%",
            color = c.Accent, fontSize = 13.sp)
        if (groups.isNotEmpty()) RawText(reviewText("变更项  ", "Changed   ") + groups.joinToString(" · "),
            color = c.Ink, fontSize = 13.sp)
        if (previous == updated && !opacityChanged && groups.isEmpty()) {
            RawText(if (changed.isEmpty()) reviewText("设置与此模板相同", "Settings match this template")
                else reviewText("其他订单流参数已更改", "Other order flow settings changed"), color = c.Muted, fontSize = 13.sp)
        }
    }
}

private data class TemplateChange(val name: String, val replace: Boolean)

@Composable
internal fun FlowTemplateDialog(
    store: FlowTemplates, controls: FlowControls, quickReplace: FlowShelf? = null,
    onApplied: (FlowShelf) -> Unit = {}, close: () -> Unit,
) {
    val c = TradingColors
    var book by remember(store) { mutableStateOf(quickReplace ?: runCatching { store.shelf() }.getOrNull()) }
    val legacy = remember(store) { runCatching { store.legacy() }.getOrDefault(emptyMap()) }
    val items = book?.items.orEmpty()
    var name by remember(store) { mutableStateOf("") }
    val key = name.trim()
    var change by remember(store) { mutableStateOf(quickReplace?.selected?.let { TemplateChange(it, true) }) }
    var message by remember(store) { mutableStateOf<String?>(null) }
    var error by remember(store) { mutableStateOf(false) }
    val pending = change
    val savedText = reviewText("已保存", "Saved")
    val removedText = reviewText("已删除", "Deleted")
    val changedText = reviewText("模板已在其他窗口更新，请核对后重试。", "Templates changed in another window. Review and retry.")
    val failedText = reviewText("保存失败，请检查本地存储后重试。", "Save failed. Check local storage and retry.")
    fun commit(update: (FlowShelf) -> FlowShelf): FlowShelf? {
        val before = book ?: return null
        change = null
        val next = runCatching { update(before) }.getOrNull()
        error = next == null
        if (next == null) {
            book = runCatching { store.shelf() }.getOrNull()
            message = if (book != before) changedText else failedText
        } else {
            book = next
            onApplied(next)
            message = null
        }
        return next
    }
    fun write(target: String, save: Boolean) {
        commit { store.edit(it, target, if (save) controls else null) } ?: return
        if (save) name = ""
        message = (if (save) savedText else removedText) + " · " + target
    }
    fun select(title: String?) {
        val next = commit { store.select(it, title) } ?: return
        if (title != null) next.active?.let { store.applyTo(controls, it); close() }
    }
    TradingFormDialog(onDismissRequest = close, modifier = Modifier.testTag("flow-template-dialog"),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Icon(SettingsGlyph.template, null, Modifier.size(19.dp), c.Accent)
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    Text(when {
                        pending == null -> "本地订单流模板"
                        pending.replace -> reviewText("覆盖模板", "Overwrite template")
                        else -> reviewText("删除模板", "Delete template")
                    }, Modifier.weight(1f, fill = false), color = c.Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    RawText(store.product.orEmpty(), Modifier.background(c.Selection, RoundedCornerShape(6.dp))
                        .padding(horizontal = 9.dp, vertical = 3.dp).testTag("flow-template-product"),
                        color = c.Accent, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (pending != null) {
                    ActionIcon(AppIcons.Close, "关闭", "flow-template-close", tint = c.Muted, iconSize = 18.dp, onClick = close)
                }
            }
        },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (book == null) {
                    Text("无法读写模板，请重新打开并检查本地存储。", color = c.Loss)
                } else if (pending != null) {
                    RawText(pending.name, Modifier.testTag("flow-template-target"), color = c.Ink,
                        fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    if (pending.replace) {
                        items[pending.name]?.let { TemplateComparison(it, store.template(controls.viewSettings())) }
                        Text(reviewText("用当前设置替换该模板，并在切回此品种时自动加载。周期和指标保持不变。",
                            "Replace this template and load it automatically for this product. Timeframe and indicators stay unchanged."),
                            color = c.Muted, fontSize = 13.sp, lineHeight = 20.sp)
                    } else Text("确认删除本地模板？", color = c.Loss)
                } else {
                    Text("保存或应用后，切回该品种时自动加载。周期和指标保持不变。",
                        color = c.Muted, fontSize = 12.sp, lineHeight = 18.sp)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val shape = RoundedCornerShape(7.dp)
                        BasicTextField(name, { if (it.length <= 40) { name = it; message = null } },
                            Modifier.weight(1f).height(if (LocalTabletWorkspace.current) 40.dp else 35.dp)
                                .testTag("flow-template-name").background(c.Shell, shape)
                                .border(1.dp, c.Border, shape).padding(horizontal = 10.dp),
                            textStyle = TextStyle(color = c.Ink, fontSize = 13.sp), cursorBrush = SolidColor(c.Accent),
                            singleLine = true, decorationBox = { field ->
                                Box(contentAlignment = Alignment.CenterStart) {
                                    if (name.isEmpty()) Text(reviewText("输入新模板名称", "New template name"),
                                        color = c.Muted, fontSize = 13.sp, maxLines = 1)
                                    field()
                                }
                            })
                        TemplateAction(if (key in items) reviewText("覆盖保存", "Overwrite") else reviewText("另存为", "Save as"),
                            "flow-template-save", enabled = key.isNotBlank(), primary = true) {
                            if (key in items) change = TemplateChange(key, true) else write(key, true)
                        }
                    }
                    message?.let { RawText(it, Modifier.testTag("flow-template-result"),
                        color = if (error) c.Loss else c.Profit, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    DividerLine()
                    Row(Modifier.fillMaxWidth().heightIn(min = 34.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(reviewText("本地模板", "Local templates") + "  ·  " + items.size,
                            Modifier.weight(1f), color = c.Ink, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        if (book?.selected != null) TemplateAction(reviewText("改为记住上次设置", "Use last settings"),
                            "flow-template-unbind") { select(null) }
                        else Text("记住上次设置", color = c.Muted, fontSize = 12.sp)
                    }
                    if (items.isEmpty()) Text(reviewText("该品种还没有模板。输入名称可保存当前设置。",
                        "No templates yet. Enter a name to save your current settings."), color = c.Muted, fontSize = 13.sp)
                    for ((title, view) in items.entries.sortedWith(compareBy({ it.key != book?.selected }, { it.key }))) {
                        TemplateRow(title, view, title == book?.selected,
                            { select(title) }, { change = TemplateChange(title, true) }, { change = TemplateChange(title, false) })
                    }
                    if (legacy.isNotEmpty()) {
                        DividerLine()
                        Text("旧版通用模板 · 载入后可另存到当前品种", color = c.Muted, fontSize = 12.sp)
                        for ((title, view) in legacy.entries.sortedBy { it.key }) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                RawText(title, Modifier.weight(1f), color = c.Ink, fontSize = 14.sp, maxLines = 2,
                                    overflow = TextOverflow.Ellipsis)
                                TemplateAction("载入", "flow-template-import-$title") {
                                    store.applyTo(controls, view)
                                    name = title
                                    message = null
                                }
                            }
                        }
                    }
                }
            }
        }, dismissButton = if (pending == null) null else ({
            DialogCancelButton({ change = null }, Modifier.testTag("flow-template-cancel")) { Text("取消") }
        }), confirmButton = {
            if (pending != null) {
                DialogActionButton({ write(pending.name, pending.replace) },
                    Modifier.testTag("flow-template-confirm"), danger = !pending.replace) {
                    Text(if (pending.replace) reviewText("确认覆盖", "Overwrite") else "删除")
                }
            } else DialogActionButton(close, Modifier.testTag("flow-template-close")) { Text("完成") }
        })
}

@Composable
private fun TemplateRow(title: String, view: JsonObject, active: Boolean, apply: () -> Unit,
                        replace: () -> Unit, delete: () -> Unit) {
    val c = TradingColors
    val shape = RoundedCornerShape(9.dp)
    BoxWithConstraints(Modifier.fillMaxWidth().background(if (active) c.Selection else c.Surface, shape)
        .border(1.dp, if (active) c.Accent.copy(.3f) else c.Border, shape).padding(10.dp)) {
        val stacked = maxWidth < 376.dp
        @Composable fun info(modifier: Modifier) {
            Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RawText(title, Modifier.weight(1f, fill = false), color = c.Ink, fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (active) Text("自动加载", Modifier.testTag("flow-template-default-$title"),
                        color = c.Accent, fontSize = 11.sp, maxLines = 1)
                }
                RawText(templateSummary(view), color = c.Muted, fontSize = 12.sp, lineHeight = 17.sp, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
            }
        }
        @Composable fun actions() {
            TemplateAction("应用", "flow-template-apply-$title", click = apply)
            TemplateAction("覆盖", "flow-template-overwrite-$title", click = replace)
            TemplateAction("删除", "flow-template-delete-$title", danger = true, click = delete)
        }
        if (stacked) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            info(Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) { actions() }
        } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            info(Modifier.weight(1f))
            actions()
        }
    }
}
