package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import com.unitrading.app.UiLanguage
import kotlinx.coroutines.*

internal data class AliasChange(val key: Pair<String,String>, val local: String, val cloud: String)
internal typealias AliasSelector = suspend (List<AliasChange>) -> Set<Pair<String,String>>?

internal enum class AliasRequest { LOAD, SAVE }

@Composable
internal fun AliasManager(actions: CommunityActions, request: AliasRequest) {
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    fun t(zh: String, en: String) = if (english) en else zh
    val scope = rememberCoroutineScope()
    val session = remember(actions) { actions.drawingTemplates?.session?.invoke() }
    var preview by remember { mutableStateOf(emptyList<AliasChange>()) }
    var selected by remember { mutableStateOf(emptySet<Pair<String,String>>()) }
    var answer by remember { mutableStateOf<CompletableDeferred<Set<Pair<String,String>>?>?>(null) }
    var confirm by remember { mutableStateOf(request == AliasRequest.SAVE && session != null) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    fun close() {
        if (!busy || answer != null) {
            answer?.complete(null)
            actions.aliasRequest = null
        }
    }
    fun sync(save: Boolean) {
        if (busy || session == null) return
        note = ""
        confirm = false
        busy = true
        scope.launch {
            try {
                val count = checkNotNull(actions.aliasSync)(session,save) { changes ->
                    val pending = CompletableDeferred<Set<Pair<String,String>>?>()
                    withContext(Dispatchers.Main) {
                        preview = changes
                        selected = changes.map { it.key }.toSet()
                        answer = pending
                    }
                    pending.await()
                }
                note = when {
                    count < 0 -> ""
                    count > 0 -> t("已${if (save) "保存" else "加载"} $count 个别名", "${if (save) "Saved" else "Loaded"} $count aliases")
                    save -> t("没有可保存的别名","No aliases to save")
                    else -> t("没有需要更新的匹配别名","No matching aliases need updates")
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { note = t("同步失败，请检查登录状态和子账户后重试","Sync failed. Check your sign-in and subaccounts.") }
            finally { busy = false; preview = emptyList(); answer = null }
        }
    }
    val colors = TradingColors
    val type = MaterialTheme.typography
    val reviewing = answer != null
    val shape = RoundedCornerShape(9.dp)
    val canDismiss = !busy || reviewing
    LaunchedEffect(request, session) {
        if (request == AliasRequest.LOAD && session != null) sync(false)
    }
    fun back() = close()
    Dialog(::back, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(12.dp).widthIn(max = 458.dp).fillMaxWidth().testTag("alias-dialog"),
            shape = RoundedCornerShape(if (workspaceDialogs) 12.dp else 16.dp), color = colors.Surface,
            border = BorderStroke(1.dp,colors.Border), shadowElevation = 8.dp) {
            Column(Modifier.padding(horizontal = 18.dp,vertical = 14.dp),verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(shape = shape,color = colors.Selection) {
                        Icon(AppIcons.AccountCircle,null,Modifier.padding(8.dp).size(21.dp),tint = colors.Accent)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(when {
                            request == AliasRequest.SAVE -> t("保存子账户别名","Save aliases")
                            else -> t("加载子账户别名","Load aliases")
                        },Modifier.semantics { heading() },style = type.titleMedium,color = colors.Ink)
                        Text(if (reviewing) t("已选 ${selected.size} / ${preview.size}","Selected ${selected.size} / ${preview.size}")
                            else "TDV · Rithmic · TL",style = type.bodySmall,color = colors.Muted)
                    }
                    IconButton(::close,Modifier.size(40.dp).testTag("alias-close"),enabled = canDismiss) {
                        Icon(AppIcons.Close,t("关闭","Close"),Modifier.size(19.dp),tint = colors.Muted)
                    }
                }
                Surface(Modifier.fillMaxWidth().weight(1f,fill = false),color = colors.Raised,
                    shape = RoundedCornerShape(11.dp),border = BorderStroke(1.dp,colors.Border)) {
                    LazyColumn(Modifier.heightIn(max = 330.dp)) {
                        when {
                            reviewing -> {
                                item {
                                    Row(Modifier.fillMaxWidth().padding(start = 14.dp,end = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Text(t("本机 → 云端别名","Local → cloud alias"),Modifier.weight(1f),color = colors.Muted,style = type.bodySmall)
                                        val all = selected.size == preview.size
                                        TextButton({ selected = if (all) emptySet() else preview.map { it.key }.toSet() },
                                            Modifier.testTag("aliases-select-all")) {
                                            Text(if (all) t("取消全选","Clear all") else t("全选","Select all"))
                                        }
                                    }
                                }
                                items(preview) { item ->
                                    val checked = item.key in selected
                                    HorizontalDivider(color = colors.Border)
                                    Row(Modifier.fillMaxWidth().toggleable(checked,role = Role.Checkbox) {
                                        selected = if (it) selected + item.key else selected - item.key
                                    }.padding(14.dp),verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked,null)
                                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                            Text(item.key.first + " · " + item.key.second,style = type.bodySmall,color = colors.Muted)
                                            Text(item.local.ifEmpty { "—" } + " → " + item.cloud,style = type.bodyMedium,color = colors.Ink)
                                        }
                                    }
                                }
                            }
                            busy -> item {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text(t("正在同步别名…","Syncing aliases…"),style = type.bodyMedium,color = colors.Ink)
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                }
                            }
                            session == null || confirm -> item {
                                Text(if (session == null) t("登录社区账户后，可在不同设备间同步子账户别名。","Sign in to sync aliases across devices.")
                                    else t("将本机非空别名保存到云端，同一子账户的云端别名将被覆盖。","Replace matching cloud aliases with non-empty local names?"),
                                    Modifier.padding(16.dp),style = type.bodyMedium,color = colors.Ink)
                            }
                            else -> item {
                                Text(note.ifEmpty { t("正在检查…", "Checking…") }, Modifier.padding(16.dp), color = colors.Ink)
                            }
                        }
                    }
                }
                if (!busy && session != null && !confirm) {
                    if (workspaceDialogs) DialogActionButton(::close, Modifier.align(Alignment.End)) { Text(t("关闭", "Close")) }
                    else TextButton(::close, Modifier.align(Alignment.End)) { Text(t("关闭","Close")) }
                }
                if (session == null || confirm || reviewing) {
                    fun applySelection() {
                        answer?.complete(selected)
                        answer = null
                        preview = emptyList()
                    }
                    if (workspaceDialogs) DialogActions {
                        DialogCancelButton(::back, Modifier.testTag("alias-cancel")) {
                            LocalizedText(if (session == null) "关闭" else "取消")
                        }
                        when {
                            session == null -> DialogActionButton({ close(); actions.account() }) { Text(t("登录社区", "Sign in")) }
                            confirm -> DialogActionButton({ sync(true) }, Modifier.testTag("alias-confirm"), danger = true) {
                                Text(t("确认保存", "Confirm save"))
                            }
                            else -> DialogActionButton(::applySelection, Modifier.testTag("alias-apply"), enabled = selected.isNotEmpty()) {
                                Text(t("加载所选", "Load selected"))
                            }
                        }
                    } else FlowRow(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(8.dp,Alignment.End)) {
                        OutlinedButton(::back,Modifier.testTag("alias-cancel"),shape = shape) {
                            LocalizedText(if (session == null) "关闭" else "取消",color = colors.Ink)
                        }
                        when {
                            session == null -> Button({ close(); actions.account() },shape = shape) { Text(t("登录社区","Sign in")) }
                            confirm -> Button({ sync(true) },Modifier.testTag("alias-confirm"),shape = shape) { LocalizedText("保存") }
                            else -> Button(::applySelection,Modifier.testTag("alias-apply"),enabled = selected.isNotEmpty(),shape = shape) {
                                Text(t("加载所选","Load selected"))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AliasActions(phone: Boolean, select: (AliasRequest) -> Unit) {
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    val colors = TradingColors
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 5.dp).testTag("alias-management"),
        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        for (action in AliasRequest.entries) {
            val save = action == AliasRequest.SAVE
            val title = if (en) { if (save) "Save aliases" else "Load aliases" }
                else if (save) "保存子账户别名" else "加载子账户别名"
            val hint = if (en) { if (save) "Upload to cloud" else "Preview & select" }
                else if (save) "将本机别名保存到云端" else "预览云端别名，选择更新"
            Surface(onClick = { select(action) }, Modifier.weight(1f).testTag("aliases-$save"),
                shape = RoundedCornerShape(8.dp), color = colors.Raised) {
                Row(Modifier.heightIn(min = if (phone) 48.dp else 58.dp)
                    .padding(horizontal = if (phone) 5.dp else 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(AppIcons.Download, null, Modifier.size(if (phone) 15.dp else 18.dp)
                        .rotate(if (save) 180f else 0f), tint = colors.Accent)
                    Column(Modifier.weight(1f)) {
                        Text(title, fontSize = if (phone) 12.sp else 13.sp, lineHeight = 17.sp,
                            fontWeight = FontWeight.SemiBold, color = colors.Ink)
                        Text(hint, fontSize = if (phone) 10.sp else 11.sp, lineHeight = 14.sp, color = colors.Muted)
                    }
                }
            }
        }
    }
}
