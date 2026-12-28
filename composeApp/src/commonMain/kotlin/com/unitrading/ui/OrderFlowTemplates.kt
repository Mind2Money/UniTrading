package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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

/** A shared local shelf, separate from the automatic per-tab snapshot. No instrument, timeframe,
 * account, Pine instance, drawing or trading state crosses tabs. */
internal class FlowTemplates(private val store: SnapshotStore) {
    private val key = "templates-v1"

    fun read(): Map<String, JsonObject> {
        val json = store.read(key) ?: return emptyMap()
        return Json.parseToJsonElement(json).jsonObject.mapValues { (_, value) -> value.jsonObject }
    }

    // A dialog open in another window must not silently overwrite a newer edit.
    fun update(name: String, expected: JsonObject?, controls: FlowControls?): Map<String, JsonObject> {
        require(name.isNotBlank() && name.length <= 40 && name == name.trim())
        val all = read().toMutableMap()
        check(all[name] == expected)
        if (controls == null) all.remove(name) else {
            val view = controls.viewSettings()
            all[name] = buildJsonObject {
                for ((field, value) in view) when {
                    field == "tab" || field == "seconds" -> continue
                    field.startsWith("panes-") -> {
                        val pane = value.jsonObject
                        val folded = pane.getValue("folded").jsonArray.filter { it.jsonPrimitive.content in studyKeys }
                        put(field, JsonObject(pane + ("folded" to JsonArray(folded))))
                    }
                    else -> put(field, value)
                }
            }
        }
        store.write(key, JsonObject(all).toString())
        return all
    }

    fun applyTo(controls: FlowControls, data: JsonObject) {
        val localFolds = FlowTool.entries.associateWith { tool ->
            controls.studiesFor(tool).collapsed.filterKeys { it !in studyKeys }
        }
        controls.restoreSettings(JsonObject(data - "tab" - "seconds"))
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
    var items by remember(store) { mutableStateOf(runCatching { store.read() }.getOrNull()) }
    var name by remember { mutableStateOf("") }
    val key = name.trim()
    var deleting by remember { mutableStateOf<String?>(null) }
    var replacing by remember { mutableStateOf(false) }
    val pending = deleting ?: key.takeIf { replacing }
    fun cancel() { deleting = null; replacing = false }
    fun write(target: String, value: FlowControls?) {
        val current = items ?: return
        items = runCatching { store.update(target, current[target], value) }.getOrNull()
        if (items != null) name = ""
        cancel()
    }
    AlertDialog(onDismissRequest = close, containerColor = c.Surface, titleContentColor = c.Ink,
        modifier = Modifier.testTag("flow-template-dialog"),
        title = { Text("本地订单流模板", fontSize = 17.sp) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (items == null) {
                    Text("无法读写模板，请重新打开并检查本地存储。", color = c.Loss)
                } else if (pending != null) {
                    Text(if (replacing) "确认用当前设置覆盖模板？" else "确认删除本地模板？", color = c.Ink)
                    androidx.compose.material3.Text(pending, color = c.Accent)
                    Row(Modifier.align(Alignment.End)) {
                        TextButton(::cancel, Modifier.testTag("flow-template-cancel")) { Text("取消") }
                        TextButton({ write(pending, if (replacing) controls else null) },
                            Modifier.testTag("flow-template-confirm")) {
                            Text(if (replacing) "覆盖" else "删除", color = if (replacing) c.Accent else c.Loss)
                        }
                    }
                } else {
                    Text("保存气泡、足迹、过滤和副图设置。应用时保留当前品种和周期。",
                        color = c.Muted, fontSize = 12.sp, lineHeight = 18.sp)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(name, { if (it.length <= 40) name = it },
                            Modifier.weight(1f).testTag("flow-template-name"),
                            singleLine = true, label = { Text("模板名称") })
                        TextButton({ if (items.orEmpty().containsKey(key)) replacing = true else write(key, controls) },
                            Modifier.testTag("flow-template-save"), enabled = key.isNotBlank()) {
                            Text(if (key in items.orEmpty()) "覆盖" else "保存")
                        }
                    }
                    for ((title, view) in items.orEmpty().entries.sortedBy { it.key }) {
                        DividerLine()
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            androidx.compose.material3.Text(title, Modifier.weight(1f), color = c.Ink,
                                fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            TextButton({ store.applyTo(controls, view); close() },
                                Modifier.testTag("flow-template-apply-$title")) { Text("应用") }
                            TextButton({ deleting = title }, Modifier.testTag("flow-template-delete-$title")) {
                                Text("删除", color = c.Loss)
                            }
                        }
                    }
                }
            }
        }, confirmButton = {
            TextButton(close, Modifier.testTag("flow-template-close")) { Text("完成") }
        })
}
