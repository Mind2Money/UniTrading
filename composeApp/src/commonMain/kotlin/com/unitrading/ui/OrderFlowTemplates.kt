package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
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
internal fun FlowTemplateDialog(store: FlowTemplates, controls: FlowControls, close: () -> Unit) {
    val c = TradingColors
    var book by remember(store) { mutableStateOf(runCatching { store.shelf() }.getOrNull()) }
    val legacy = remember(store) { runCatching { store.legacy() }.getOrDefault(emptyMap()) }
    val items = book?.items.orEmpty()
    var name by remember(store) { mutableStateOf("") }
    val key = name.trim()
    // A pending confirmation belongs to this shelf, even if another product uses the same name.
    var deleting by remember(store) { mutableStateOf<String?>(null) }
    var replacing by remember(store) { mutableStateOf(false) }
    val pending = deleting ?: key.takeIf { replacing }
    fun cancel() { deleting = null; replacing = false }
    fun write(target: String, value: FlowControls?) {
        val current = book ?: return
        book = runCatching { store.edit(current, target, value) }.getOrNull()
        if (book != null) name = ""
        cancel()
    }
    fun select(title: String?) {
        val current = book ?: return
        book = runCatching { store.select(current, title) }.getOrNull()
        if (title != null) book?.active?.let { store.applyTo(controls, it); close() }
    }
    TradingFormDialog(onDismissRequest = close,
        modifier = Modifier.testTag("flow-template-dialog"),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("本地订单流模板", Modifier.weight(1f, fill = false), color = c.Ink, fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold)
                Text(store.product.orEmpty(), Modifier.background(c.Selection, RoundedCornerShape(6.dp))
                    .padding(horizontal = 9.dp, vertical = 3.dp).testTag("flow-template-product"),
                    color = c.Accent, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (pending != null) {
                    ActionIcon(AppIcons.Close, "关闭", "flow-template-close", tint = c.Muted, iconSize = 18.dp, onClick = close)
                }
            }
        },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (book == null) {
                    Text("无法读写模板，请重新打开并检查本地存储。", color = c.Loss)
                } else if (pending != null) {
                    Text(if (replacing) "确认用当前设置覆盖模板？" else "确认删除本地模板？", color = c.Loss)
                    androidx.compose.material3.Text(pending, color = c.Ink, fontWeight = FontWeight.SemiBold)
                } else {
                    Text("保存或应用后，切回该品种时自动加载。周期和指标保持不变。",
                        color = c.Muted, fontSize = 12.sp, lineHeight = 18.sp)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(name, { if (it.length <= 40) name = it },
                            Modifier.weight(1f).testTag("flow-template-name"),
                            singleLine = true, label = { Text("模板名称") })
                        DialogActionButton({ if (key in items) replacing = true else write(key, controls) },
                            Modifier.testTag("flow-template-save"), enabled = key.isNotBlank(), danger = key in items) {
                            Text(if (key in items) "覆盖" else "保存")
                        }
                    }
                    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (book?.selected == null) "记住上次设置" else "自动加载",
                            Modifier.weight(1f), color = c.Muted, fontSize = 12.sp)
                        if (book?.selected != null) TextButton({ select(null) },
                            Modifier.testTag("flow-template-unbind")) { Text("改为记住上次设置") }
                    }
                    for ((title, view) in items.entries.sortedBy { it.key }) {
                        val active = title == book?.selected
                        Row(Modifier.fillMaxWidth().background(if (active) c.Selection else c.Shell, RoundedCornerShape(8.dp))
                            .padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (active) Icon(AppIcons.Check, "自动加载", Modifier.padding(end = 6.dp)
                                .size(16.dp).testTag("flow-template-default-$title"), c.Accent)
                            Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                                androidx.compose.material3.Text(title, color = if (active) c.Accent else c.Ink,
                                    fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                val min = (view["minimum"] as? JsonPrimitive)?.longOrNull
                                if (min != null) Text("≥ $min 张", color = c.Muted, fontSize = 12.sp)
                            }
                            TextButton({ select(title) }, Modifier.testTag("flow-template-apply-$title")) { Text("应用") }
                            TextButton({ deleting = title }, Modifier.testTag("flow-template-delete-$title")) {
                                Text("删除", color = c.Loss)
                            }
                        }
                    }
                    if (legacy.isNotEmpty()) {
                        DividerLine()
                        Text("旧版通用模板 · 载入后可另存到当前品种", color = c.Muted, fontSize = 12.sp)
                        for ((title, view) in legacy.entries.sortedBy { it.key }) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                androidx.compose.material3.Text(title, Modifier.weight(1f), color = c.Ink,
                                    fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                TextButton({ store.applyTo(controls, view); name = title },
                                    Modifier.testTag("flow-template-import-$title")) { Text("载入") }
                            }
                        }
                    }
                }
            }
        }, dismissButton = if (pending == null) null else ({
            DialogCancelButton(::cancel, Modifier.testTag("flow-template-cancel")) { Text("取消") }
        }), confirmButton = {
            if (pending != null) {
                DialogActionButton({ write(pending, if (replacing) controls else null) },
                    Modifier.testTag("flow-template-confirm"), danger = true) {
                    Text(if (replacing) "覆盖" else "删除")
                }
            } else DialogActionButton(close, Modifier.testTag("flow-template-close")) { Text("完成") }
        })
}
