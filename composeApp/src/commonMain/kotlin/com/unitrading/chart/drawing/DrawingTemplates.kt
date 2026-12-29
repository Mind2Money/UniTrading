package com.unitrading.chart.drawing

import com.unitrading.ui.WorkspaceDropdown
import com.unitrading.ui.WorkspaceMenuItem
import androidx.compose.foundation.layout.*
import com.unitrading.ui.DialogActions
import com.unitrading.ui.DialogActionButton
import com.unitrading.ui.workspaceDialogs
import com.unitrading.ui.DialogCancelButton
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.unitrading.app.SnapshotStore
import com.unitrading.ui.LocalCommunity
import com.unitrading.ui.AppIcons
import com.unitrading.ui.TradingColors
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/** The default settings and a user's named presets have separate lifetimes. */
internal class DrawingTemplates(private val store: SnapshotStore) {
    val captions by lazy { CaptionLibrary(store) }
    private val lock = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private fun key(tool: DrawingTool) = "drawing-templates-v1-" + tool.name
    private fun read(tool: DrawingTool): Map<String,DrawingDefaults> =
        store.read(key(tool))?.let { json.decodeFromString<Map<String,DrawingDefaults>>(it) }.orEmpty()

    suspend fun list(tool: DrawingTool) = withContext(Dispatchers.Default) { lock.withLock { read(tool) } }

    suspend fun rename(tool: DrawingTool, old: String, name: String, expected: DrawingDefaults) =
        withContext(Dispatchers.Default) {
            require(name.isNotBlank() && name == name.trim() && name.length <= 48 && name.none { it.isISOControl() })
            lock.withLock {
                val items = read(tool)
                check(items[old] == expected && items.keys.none { it.equals(name,true) })
                val next = (items - old) + (name to expected)
                val encoded = json.encodeToString(next)
                store.write(key(tool),encoded)
                check(store.read(key(tool)) == encoded)
                next
            }
        }

    suspend fun edit(tool: DrawingTool, name: String, expected: DrawingDefaults?, value: DrawingDefaults?) =
        withContext(Dispatchers.Default) {
            require(name.isNotBlank() && name == name.trim() && name.length <= 48 && name.none { it.isISOControl() })
            lock.withLock {
                val old = read(tool)
                val existing = old.keys.firstOrNull { it.equals(name,ignoreCase = true) }
                check(existing == null || existing == name)
                check(old[name] == expected && (value != null || expected != null))
                val next = if (value == null) old - name else old + (name to value)
                val encoded = json.encodeToString(next)
                store.write(key(tool),encoded)
                check(store.read(key(tool)) == encoded)
                next
            }
        }
}

@Composable
internal fun DrawingTemplateDialog(
    templates: DrawingTemplates, draft: Drawing, valid: Boolean, english: Boolean,
    close: () -> Unit, apply: (String,DrawingDefaults) -> Unit,
) {
    TemplateEditor(templates,draft,valid,english,close,apply,null)
}

@Composable
private fun TemplateEditor(templates: DrawingTemplates, draft: Drawing, valid: Boolean, english: Boolean,
    close: () -> Unit, apply: (String,DrawingDefaults) -> Unit, target: Pair<Boolean,String>?) {
    val remote = LocalCommunity.current?.drawingTemplates
    val epoch = remember(remote) { remote?.session?.invoke() }
    var account by remember(remote,epoch) { mutableStateOf(epoch != null && target?.first != false) }
    var writing by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = { if (!writing) close() }) {
        key(account,remote,epoch,draft.tool) {
            TemplateSheet(templates,draft,valid,english,close,apply,remote,epoch,account,
                writing,{ writing = it },{ account = it },target?.takeIf { it.first == account }?.second.orEmpty())
        }
    }
}

@Composable
private fun TemplateSheet(
    templates: DrawingTemplates, draft: Drawing, valid: Boolean, english: Boolean,
    close: () -> Unit, apply: (String,DrawingDefaults) -> Unit,
    remote: AccountDrawingTemplates?, epoch: Long?, account: Boolean,
    writing: Boolean, setWriting: (Boolean) -> Unit, switch: (Boolean) -> Unit, focus: String,
) {
    fun t(zh: String,en: String) = if (english) en else zh
    val tool = draft.tool
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<Map<String,DrawingDefaults>>(emptyMap()) }
    var revisions by remember { mutableStateOf<Map<String,String>>(emptyMap()) }
    var input by remember { mutableStateOf("") }
    var renaming by remember { mutableStateOf<String?>(null) }
    var highlighted by remember { mutableStateOf(focus) }
    var pending by remember { mutableStateOf<Pair<String,Boolean>?>(null) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf("") }
    fun receive(page: AccountDrawingTemplates.Page) {
        check(epoch != null && remote?.session?.invoke() == epoch)
        revisions = page.entries.associate { it.name to it.revision }
        items = page.entries.associate { it.name to it.settings }
    }
    fun failure(e: Exception) {
        if (e is CancellationException) throw e
        error = when ((e as? TemplateFailure)?.status) {
            401,403 -> t("社区登录已失效，请重新登录。","Sign in again to use account templates.")
            404 -> t("请升级社区服务后再同步模板。","Update the community server to sync templates.")
            409 -> t("同名模板已存在或已在其他设备更改，请刷新核对。","Name taken or changed on another device. Refresh to review.")
            413,422 -> t("模板过大或已达到账号容量上限。","Template or account storage limit reached.")
            429 -> t("请求过于频繁，请稍后刷新。","Too many requests. Refresh later.")
            else -> if (account || e is TemplateFailure) t("同步未确认，请刷新后核对。","Sync unconfirmed. Refresh to verify.")
                else t("未能确认保存结果，请重新读取。","Could not verify the result. Reload to check.")
        }
    }
    suspend fun load() {
        busy = true
        pending = null
        saved = ""
        error = ""
        try {
            if (account) receive(checkNotNull(remote).list(checkNotNull(epoch),tool))
            else items = templates.list(tool)
        } catch (e: Exception) { failure(e) }
        finally { busy = false }
    }
    fun edit(name: String, delete: Boolean, upload: Boolean = false) {
        if (busy) return
        pending = null
        busy = true
        setWriting(true)
        saved = ""
        scope.launch {
            try {
                val value = when {
                    upload -> items.getValue(name)
                    delete -> null
                    else -> DrawingDefaults.of(draft)
                }
                if (account || upload) {
                    val expected = if (upload) "" else revisions[name].orEmpty()
                    val page = checkNotNull(remote).edit(checkNotNull(epoch),tool,name,expected,value)
                    if (account) receive(page)
                } else items = templates.edit(tool,name,items[name],value)
                input = ""
                saved = when {
                    upload -> t("已上传，保留本机副本","Uploaded. Local copy retained.")
                    delete -> t("已删除","Deleted")
                    account -> t("已保存到社区账号","Saved to your account")
                    else -> t("已保存到本机","Saved locally")
                }
            } catch (e: Exception) { failure(e) }
            finally { busy = false; setWriting(false) }
        }
    }
    fun rename(old: String, next: String) {
        if (busy) return
        busy = true
        setWriting(true)
        saved = ""
        scope.launch {
            var copied = false
            try {
                val value = items.getValue(old)
                if (account) {
                    val api = checkNotNull(remote)
                    val session = checkNotNull(epoch)
                    val revision = revisions.getValue(old)
                    // Legacy servers support conditional create/delete only. Never remove the old
                    // revision until the newly named copy has been verified by AccountDrawingTemplates.
                    receive(api.edit(session,tool,next,"",value))
                    copied = true
                    receive(api.edit(session,tool,old,revision,null))
                } else items = templates.rename(tool,old,next,value)
                highlighted = next
                saved = t("已重命名","Renamed")
            } catch (e: Exception) {
                failure(e)
                if (copied) error = t("新名称已保存，旧名称删除未确认，请刷新核对。","Copy saved. Refresh to verify the old name.")
            } finally { busy = false; setWriting(false); renaming = null; input = "" }
        }
    }
    val name = input.trim()
    val colors = TradingColors
    LaunchedEffect(templates,tool) { load() }
    val tablet = com.unitrading.ui.LocalTabletWorkspace.current
    val workspace = workspaceDialogs
    val toolSize = if (tablet) 48.dp else 40.dp
    val bounds = if (tablet) Modifier.safeDrawingPadding().imePadding().padding(12.dp) else Modifier
    Surface(bounds.widthIn(max = if (tablet) 512.dp else 408.dp).fillMaxWidth().testTag("drawing-template-list"),
        color = colors.Surface, shape = if (workspace) RoundedCornerShape(12.dp) else MaterialTheme.shapes.large,
        border = if (workspace) BorderStroke(1.dp, colors.Border) else null, shadowElevation = if (workspace) 8.dp else 0.dp) {
        val scroll = rememberScrollState()
        LaunchedEffect(pending) { if (pending != null) scroll.scrollTo(0) }
        Column(Modifier.padding(16.dp).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t("绘图模板","Drawing templates"),Modifier.weight(1f),style = MaterialTheme.typography.titleMedium,color = colors.Ink)
                IconButton(close,Modifier.size(if (workspace) toolSize else 36.dp).testTag("template-close"),enabled = !writing) {
                    Icon(AppIcons.Close,t("关闭","Close"),Modifier.size(18.dp),tint = colors.Muted)
                }
            }
            if (epoch != null) {
                Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(account,{ if (!account) switch(true) },{ Text(t("云端","Cloud")) },
                        Modifier.testTag("templates-account"),enabled = !writing)
                    FilterChip(!account,{ if (account) switch(false) },{ Text(t("本机","Local")) },
                        Modifier.testTag("templates-local"),enabled = !writing)
                    Spacer(Modifier.weight(1f))
                    IconButton({ scope.launch { load() } },Modifier.size(if (workspace) toolSize else 36.dp).testTag("templates-refresh"),enabled = !busy) {
                        Icon(AppIcons.Sync,t("刷新","Refresh"),Modifier.size(18.dp),tint = colors.Muted)
                    }
                }
            }
            Text(if (account) t("仅本人可见，跨设备同步，不随布局分享。","Private across your devices. Excluded from layout sharing.")
                else t("保留原图形坐标和文字，模板仅存本机。","Keeps anchors and text. Templates stay on this device."),
                style = MaterialTheme.typography.bodySmall,color = colors.Muted)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error.isNotEmpty()) {
                Text(error,Modifier.testTag("templates-error"),color = MaterialTheme.colorScheme.error)
                TextButton({ scope.launch { load() } }) { Text(t("重新读取","Reload")) }
            } else {
                val action = pending
                val old = renaming
                if (old != null) {
                    OutlinedTextField(input,{ input = it.take(48) },Modifier.fillMaxWidth().testTag("template-rename-input"),
                        label = { Text(t("新名称","New name")) },singleLine = true,enabled = !busy)
                    val canRename = !busy && name.isNotEmpty() && items.keys.none { it.equals(name,true) }
                    if (workspace) DialogActions {
                        DialogCancelButton({ renaming = null; input = "" }, enabled = !busy) { Text(t("取消","Cancel")) }
                        DialogActionButton({ rename(old,name) }, enabled = canRename) { Text(t("重命名","Rename")) }
                    } else Row {
                        TextButton({ renaming = null; input = "" },enabled = !busy) { Text(t("取消","Cancel")) }
                        Button({ rename(old,name) },enabled = canRename) {
                            Text(t("重命名","Rename"))
                        }
                    }
                } else if (action == null) {
                    Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(input, { input = it.take(48); saved = "" },
                            Modifier.weight(1f).testTag("template-name"),singleLine = true,enabled = !busy,
                            placeholder = { Text(t("模板名称","Template name"), maxLines = 1) })
                        fun save() {
                            val existing = items.keys.firstOrNull { it.equals(name,ignoreCase = true) }
                            if (existing == null) edit(name,false) else pending = existing to false
                        }
                        val canSave = valid && name.isNotEmpty() && !busy
                        val overwrite = workspace && items.keys.any { it.equals(name,ignoreCase = true) }
                        if (workspace) DialogActionButton(::save, Modifier.testTag("template-save"),
                            enabled = canSave, danger = overwrite) {
                            Text(if (overwrite) t("覆盖","Replace") else t("保存","Save"))
                        } else Button(::save,Modifier.testTag("template-save"),enabled = canSave,shape = MaterialTheme.shapes.small) {
                            Text(t("保存","Save"))
                        }
                    }
                    if (saved.isNotEmpty()) Text(saved,style = MaterialTheme.typography.bodySmall,color = colors.Accent)
                } else {
                    val (target,delete) = action
                    Text(if (delete && account) t("从账号及同步设备删除「$target」？","Delete “$target” across devices?")
                            else if (delete) t("删除本机模板「$target」？","Delete local template “$target”?") else if (account) t("覆盖账号模板「$target」？","Replace account template “$target”?")
                            else t("覆盖本机模板「$target」？","Replace local template “$target”?"),color = colors.Ink)
                    if (workspace) DialogActions {
                        DialogCancelButton({ pending = null }, Modifier.testTag("template-cancel")) { Text(t("取消","Cancel")) }
                        DialogActionButton({ edit(target,delete) }, Modifier.testTag("template-confirm"), danger = true) {
                            Text(if (delete) t("删除","Delete") else t("覆盖","Replace"))
                        }
                    } else Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.End) {
                        TextButton({ pending = null },Modifier.testTag("template-cancel")) { Text(t("取消","Cancel")) }
                        TextButton({ edit(target,delete) },Modifier.testTag("template-confirm")) {
                            Text(if (delete) t("删除","Delete") else t("覆盖","Replace"),color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                HorizontalDivider(color = colors.Border)
                if (!busy && items.isEmpty()) Text(t("此工具暂无模板","No templates for this tool"),style = MaterialTheme.typography.bodySmall,color = colors.Muted)
                for ((index, entry) in items.entries.toList().asReversed().sortedBy { it.key != highlighted }.withIndex()) {
                    if (old != null) continue
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton({
                            if (account && remote?.session?.invoke() != epoch) failure(TemplateFailure(401))
                            else apply(entry.key,entry.value)
                        },Modifier.weight(1f).testTag("template-apply-$index"),enabled = !busy && action == null) {
                            Text(entry.key,Modifier.weight(1f),color = colors.Ink,maxLines = 1,overflow = TextOverflow.Ellipsis)
                            Text(t("应用","Apply"))
                        }
                        TextButton({ pending = entry.key to false },Modifier.width(if (workspace && english) 66.dp else 46.dp).testTag("template-overwrite-$index"),
                            contentPadding = PaddingValues(0.dp),enabled = valid && !busy && action == null) {
                            Text(t("覆盖",if (workspace) "Replace" else "Save"),maxLines = 1,
                                color = if (workspace && valid && !busy && action == null) colors.Loss else androidx.compose.ui.graphics.Color.Unspecified)
                        }
                        if (!account && epoch != null) TextButton({ edit(entry.key,false,upload = true) },
                            Modifier.testTag("template-upload-$index"),enabled = !busy && action == null) {
                            Text(t("上传","Upload"))
                        }
                        IconButton({ renaming = entry.key; input = entry.key; scope.launch { scroll.scrollTo(0) } },
                            Modifier.size(if (workspace) toolSize else 34.dp).testTag("template-rename-$index"),enabled = !busy && action == null) {
                            Icon(AppIcons.Edit,t("重命名","Rename"),Modifier.size(16.dp))
                        }
                        IconButton({ pending = entry.key to true },Modifier.size(if (workspace) toolSize else 40.dp).testTag("template-delete-$index"),enabled = !busy && action == null) {
                            Icon(AppIcons.Delete,t("删除","Delete"),Modifier.size(17.dp),tint = colors.Muted)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DrawingTemplateMenu(drawings: ChartDrawings, draft: Drawing, valid: Boolean, english: Boolean,
    onApply: (String,DrawingDefaults) -> Unit, onDefault: () -> Unit, onReset: () -> Unit) {
    fun t(zh: String,en: String) = if (english) en else zh
    var open by remember { mutableStateOf(false) }
    var manage by remember { mutableStateOf<Pair<Boolean,String>?>(null) }
    val community = LocalCommunity.current
    val remote = community?.drawingTemplates
    val templates = drawings.templates
    val tool = draft.tool
    val colors = TradingColors
    manage?.let { target ->
        TemplateEditor(templates,draft,valid,english,{ manage = null },{ name,item ->
            manage = null
            onApply(name,item)
        },target)
    }
    Box {
        OutlinedButton({ open = true }, Modifier.testTag("drawing-templates"),shape = MaterialTheme.shapes.small,
            contentPadding = PaddingValues(horizontal = 10.dp)) {
            Text(t("模板","Templates"))
            Spacer(Modifier.width(6.dp))
            Icon(if (open) AppIcons.ExpandLess else AppIcons.ExpandMore,null,Modifier.size(16.dp))
        }
        if (open) {
            var refresh by remember { mutableIntStateOf(0) }
            val epoch = remember(remote,refresh) { remote?.session?.invoke() }
            val tablet = com.unitrading.ui.LocalTabletWorkspace.current
            WorkspaceDropdown(true,{ open = false },Modifier.width(if (tablet) 316.dp else 258.dp)
                .heightIn(max = if (tablet) com.unitrading.ui.tabletMenuHeight() else 444.dp).testTag("drawing-template-menu"),
                containerColor = colors.Surface) {
                @Composable fun action(name: String,tag: String,icon: androidx.compose.ui.graphics.vector.ImageVector, enabled: Boolean = true, run: () -> Unit) {
                    WorkspaceMenuItem({ Text(name) },{ open = false; run() }, Modifier.height(if (tablet) 48.dp else 38.dp).testTag(tag),
                        leadingIcon = { Icon(icon,null,Modifier.size(17.dp)) },enabled = enabled)
                }
                action(t("保存为…","Save as…"),"template-save-as",AppIcons.Add,valid) { manage = (epoch != null) to "" }
                action(t("应用默认","Apply default"),"settings-apply-default",AppIcons.Undo) {
                    onApply(t("默认","Default"),DrawingDefaults.of(drawings.applyDefault(draft)))
                }
                action(t("设为默认","Set as default"),"settings-make-default",AppIcons.StarBorder,valid,onDefault)
                for (cloud in listOf(true,false)) key(cloud,refresh,epoch,tool) {
                    var entries by remember { mutableStateOf<Map<String,DrawingDefaults>?>(null) }
                    var failed by remember { mutableStateOf(false) }
                    val signedOut = cloud && epoch == null
                    LaunchedEffect(Unit) {
                        if (!signedOut) try {
                            entries = if (cloud) checkNotNull(remote).list(checkNotNull(epoch),tool).entries.associate { it.name to it.settings }
                                else templates.list(tool)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { failed = true }
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 12.dp,vertical = 4.dp),color = colors.Border)
                    Row(Modifier.fillMaxWidth().height(if (tablet) 48.dp else 32.dp).padding(start = 16.dp,end = 8.dp),verticalAlignment = Alignment.CenterVertically) {
                        Text(if (cloud) t("云端模板","Cloud templates") else t("本机模板","Local templates"),
                            Modifier.weight(1f),style = MaterialTheme.typography.labelMedium,color = colors.Muted)
                        if (cloud) IconButton({ refresh++ },Modifier.size(if (tablet) 48.dp else 32.dp)) { Icon(AppIcons.Sync,t("刷新","Refresh"),Modifier.size(16.dp)) }
                    }
                    when {
                        signedOut -> action(t("登录社区后查看","Sign in to view"),"template-sign-in",AppIcons.AccountCircle,community != null) { community?.account?.invoke() }
                        failed -> TextButton({ refresh++ }) { Text(t("加载失败，点击重试","Unable to load. Retry")) }
                        entries == null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(12.dp))
                        entries.isNullOrEmpty() -> Text(t("此工具暂无模板","No templates for this tool"),Modifier.padding(horizontal = 16.dp,vertical = 5.dp),
                            style = MaterialTheme.typography.bodySmall,color = colors.Muted)
                        else -> for ((i,item) in entries.orEmpty().entries.toList().asReversed().withIndex()) {
                            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                                WorkspaceMenuItem({
                                    Text(item.key,maxLines = 1,overflow = TextOverflow.Ellipsis)
                                },{
                                    if (cloud && remote?.session?.invoke() != epoch) refresh++
                                    else { open = false; onApply(item.key,item.value) }
                                },Modifier.weight(1f).height(if (tablet) 48.dp else 39.dp).testTag("template-quick-$cloud-$i"),
                                    leadingIcon = {
                                        val style = item.value.style
                                        com.unitrading.ui.LineSample(Modifier.width(25.dp),com.unitrading.chart.IndicatorLinePattern.valueOf(style.dash.name),
                                            colorOf(style.color),style.width.toInt().coerceIn(1,5))
                                    })
                                TextButton({
                                    if (cloud && remote?.session?.invoke() != epoch) refresh++
                                    else { open = false; manage = cloud to item.key }
                                },Modifier.size(40.dp).testTag("template-more-$cloud-$i"),contentPadding = PaddingValues(0.dp)) { Text("•••") }
                            }
                        }
                    }
                }
                if (drawings.hasDefault(tool)) {
                    HorizontalDivider(color = colors.Border)
                    action(t("恢复初始默认","Restore factory defaults"),"settings-reset-default",AppIcons.RestartAlt,run = onReset)
                }
            }
        }
    }
}
