package com.unitrading.chart.drawing

import androidx.compose.foundation.layout.*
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
    private val lock = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private fun key(tool: DrawingTool) = "drawing-templates-v1-" + tool.name
    private fun read(tool: DrawingTool): Map<String,DrawingDefaults> =
        store.read(key(tool))?.let { json.decodeFromString<Map<String,DrawingDefaults>>(it) }.orEmpty()

    suspend fun list(tool: DrawingTool) = withContext(Dispatchers.Default) { lock.withLock { read(tool) } }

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
    val remote = LocalCommunity.current?.drawingTemplates
    val epoch = remember(remote) { remote?.session?.invoke() }
    var account by remember(remote,epoch) { mutableStateOf(epoch != null) }
    var writing by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = { if (!writing) close() }) {
        key(account,remote,epoch,draft.tool) {
            TemplateSheet(templates,draft,valid,english,close,apply,remote,epoch,account,
                writing,{ writing = it },{ account = it })
        }
    }
}

@Composable
private fun TemplateSheet(
    templates: DrawingTemplates, draft: Drawing, valid: Boolean, english: Boolean,
    close: () -> Unit, apply: (String,DrawingDefaults) -> Unit,
    remote: AccountDrawingTemplates?, epoch: Long?, account: Boolean,
    writing: Boolean, setWriting: (Boolean) -> Unit, switch: (Boolean) -> Unit,
) {
    fun t(zh: String,en: String) = if (english) en else zh
    val tool = draft.tool
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<Map<String,DrawingDefaults>>(emptyMap()) }
    var revisions by remember { mutableStateOf<Map<String,String>>(emptyMap()) }
    var input by remember { mutableStateOf("") }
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
    val name = input.trim()
    val colors = TradingColors
    LaunchedEffect(templates,tool) { load() }
    Surface(Modifier.widthIn(max = 408.dp).fillMaxWidth().testTag("drawing-template-list"),
        color = colors.Surface, shape = MaterialTheme.shapes.large) {
        val scroll = rememberScrollState()
        LaunchedEffect(pending) { if (pending != null) scroll.scrollTo(0) }
        Column(Modifier.padding(16.dp).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t("绘图模板","Drawing templates"),Modifier.weight(1f),style = MaterialTheme.typography.titleMedium,color = colors.Ink)
                IconButton(close,Modifier.size(36.dp).testTag("template-close"),enabled = !writing) {
                    Icon(AppIcons.Close,t("关闭","Close"),Modifier.size(18.dp),tint = colors.Muted)
                }
            }
            if (epoch != null) {
                Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(account,{ if (!account) switch(true) },{ Text(t("我的账号","Account")) },
                        Modifier.testTag("templates-account"),enabled = !writing)
                    FilterChip(!account,{ if (account) switch(false) },{ Text(t("本机","Local")) },
                        Modifier.testTag("templates-local"),enabled = !writing)
                    Spacer(Modifier.weight(1f))
                    IconButton({ scope.launch { load() } },Modifier.size(36.dp).testTag("templates-refresh"),enabled = !busy) {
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
                if (action == null) {
                    Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(input, { input = it.take(48); saved = "" },
                            Modifier.weight(1f).testTag("template-name"),singleLine = true,enabled = !busy,
                            placeholder = { Text(t("模板名称","Template name"), maxLines = 1) })
                        Button({
                            val existing = items.keys.firstOrNull { it.equals(name,ignoreCase = true) }
                            if (existing == null) edit(name,false) else pending = existing to false
                        },Modifier.testTag("template-save"),enabled = valid && name.isNotEmpty() && !busy,shape = MaterialTheme.shapes.small) {
                            Text(t("保存","Save"))
                        }
                    }
                    if (saved.isNotEmpty()) Text(saved,style = MaterialTheme.typography.bodySmall,color = colors.Accent)
                } else {
                    val (target,delete) = action
                    Text(if (delete && account) t("从账号及同步设备删除「$target」？","Delete “$target” across devices?")
                            else if (delete) t("删除本机模板「$target」？","Delete local template “$target”?") else if (account) t("覆盖账号模板「$target」？","Replace account template “$target”?")
                            else t("覆盖本机模板「$target」？","Replace local template “$target”?"),color = colors.Ink)
                    Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.End) {
                        TextButton({ pending = null },Modifier.testTag("template-cancel")) { Text(t("取消","Cancel")) }
                        TextButton({ edit(target,delete) },Modifier.testTag("template-confirm")) {
                            Text(if (delete) t("删除","Delete") else t("覆盖","Replace"),color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                HorizontalDivider(color = colors.Border)
                if (!busy && items.isEmpty()) Text(t("此工具暂无模板","No templates for this tool"),style = MaterialTheme.typography.bodySmall,color = colors.Muted)
                for ((index, entry) in items.entries.toList().asReversed().withIndex()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton({
                            if (account && remote?.session?.invoke() != epoch) failure(TemplateFailure(401))
                            else apply(entry.key,entry.value)
                        },Modifier.weight(1f).testTag("template-apply-$index"),enabled = !busy && action == null) {
                            Text(entry.key,Modifier.weight(1f),color = colors.Ink,maxLines = 1,overflow = TextOverflow.Ellipsis)
                            Text(t("应用","Apply"))
                        }
                        TextButton({ pending = entry.key to false },Modifier.width(46.dp).testTag("template-overwrite-$index"),
                            contentPadding = PaddingValues(0.dp),enabled = valid && !busy && action == null) {
                            Text(t("覆盖","Save"),maxLines = 1)
                        }
                        if (!account && epoch != null) TextButton({ edit(entry.key,false,upload = true) },
                            Modifier.testTag("template-upload-$index"),enabled = !busy && action == null) {
                            Text(t("上传","Upload"))
                        }
                        IconButton({ pending = entry.key to true },Modifier.size(40.dp).testTag("template-delete-$index"),enabled = !busy && action == null) {
                            Icon(AppIcons.Delete,t("删除","Delete"),Modifier.size(17.dp),tint = colors.Muted)
                        }
                    }
                }
            }
        }
    }
}
