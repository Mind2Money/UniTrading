package com.unitrading.cloud

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.ui.CommunityActions
import com.unitrading.ui.DialogActions
import com.unitrading.ui.TradingColors
import com.unitrading.ui.WorkspaceMenuItem
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.brandButtonColors
import com.unitrading.ui.contentOn
import com.unitrading.ui.dialogButtonShape
import com.unitrading.ui.dialogButtonSize
import com.unitrading.ui.tabletDialogs
import com.unitrading.ui.workspaceDialogs
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json

/** A named point-in-time copy. No community credentials or transport are required. */
internal class DeviceLayouts(private val disk: SnapshotStore) {
    private val prefix = "device-layout-v1-"
    private val index = "device-tabs-v1"
    private fun key(name: String): String {
        require(name.isNotBlank() && name == name.trim() && name.matches(CloudArchive.name))
        return prefix + name
    }
    fun names() = disk.keys().filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
        .filter { it.isNotBlank() && it.matches(CloudArchive.name) }.sorted()
    fun links(): Map<String,String> = runCatching {
        val entries = disk.read(index)?.let { Json.decodeFromString<Map<String,String>>(it) }.orEmpty()
        val titles = names().toSet()
        entries.filterValues { it in titles }
    }.getOrDefault(emptyMap())
    private fun store(items: Map<String,String>) = items.also { disk.write(index,Json.encodeToString(it)) }
    fun forget(tab: String) = synchronized(disk) {
        val old = links()
        if (tab in old) store(old-tab) else old
    }
    fun bind(tab: String, name: String) = synchronized(disk) {
        require(name in names())
        store(links() + (tab to name))
    }
    fun delete(name: String) = synchronized(disk) {
        val old = links()
        disk.delete(key(name))
        check(disk.read(key(name)) == null)
        store(old.filterValues { it != name })
    }
    fun save(tab: String, title: String, phone: Boolean, replace: Boolean) {
        val data = synchronized(disk) { captureLayouts(disk,0) }
        val snapshot = CloudArchive(0,data).transplant(tab,"main",emptyMap(),phone)
        val payload = Json.encodeToString(snapshot)
        synchronized(disk) {
            val file = key(title)
            check(if (replace) title in names() else disk.read(file) == null && names().none { it.equals(title,true) })
            disk.write(file,payload)
        }
    }
    internal fun snapshot(title: String): CloudArchive {
        val text = checkNotNull(disk.read(key(title)))
        val data = Json.decodeFromString<Map<String,String>>(text)
        require(data.keys.all { CloudArchive.allowed(it,0) } && data.size in 1..2000)
        return CloudArchive(0,data)
    }
    fun open(tab: String, title: String, phone: Boolean): Pair<Map<String,String>,Map<String,String>> {
        val data = snapshot(title)
        val before = synchronized(disk) { captureLayouts(disk,0) }
        return before to data.transplant("main",tab,before,phone)
    }
}

@Composable
internal fun DeviceMenu(runtime: TradingRuntime, disk: DeviceLayouts, actions: CommunityActions, tab: String,
    dismiss: () -> Unit, cloud: () -> Unit, install: (Map<String,String>,Map<String,String>) -> Unit) {
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    fun t(zh: String, english: String) = if (en) english else zh
    val scope = rememberCoroutineScope()
    val saver = remember { runtime.desktopWorkspaceSaver }
    val phone = actions.mobile && LocalWindowInfo.current.containerSize.let {
        with(LocalDensity.current) { minOf(it.width,it.height).toDp() < 600.dp }
    }
    var list by remember { mutableStateOf<List<String>?>(null) }
    var name by remember { mutableStateOf(actions.localNames[tab] ?: actions.names[tab].orEmpty()) }
    var page by remember { mutableStateOf("list") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error=t("操作未完成，请检查当前标签和本地文件","Check the active tab and local files") }
            finally { busy=false }
        }
    }
    LaunchedEffect(Unit) { work { list = withContext(Dispatchers.IO) { disk.names() } } }
    fun current() = runtime.desktopLayoutTarget?.invoke() == tab && saver != null && runtime.desktopWorkspaceSaver === saver
    fun commit() = work {
        val title = name.trim()
        val op = page
        if (op == "delete") {
            actions.localNames = disk.delete(title)
        } else {
            check(current() && saver?.invoke() == true && current())
            if (op == "open") {
                val (before, after) = withContext(Dispatchers.IO) { disk.open(tab,title,phone) }
                check(current())
                install(before,after)
            } else {
                withContext(Dispatchers.IO) { disk.save(tab,title,phone,op=="replace") }
                check(current())
            }
            actions.localNames = disk.bind(tab,title)
        }
        dismiss()
    }
    val active = !busy && list != null
    val workspace = workspaceDialogs && !phone
    DropdownMenu(true,{ if(!busy)dismiss() },Modifier.width(if (workspace) 336.dp else 288.dp).heightIn(max=430.dp).testTag("device-layout-menu"),
        shape=RoundedCornerShape(12.dp),containerColor=TradingColors.Surface,border=BorderStroke(1.dp,TradingColors.Border),
        tonalElevation=0.dp,shadowElevation=8.dp) {
        @Composable fun row(label: String, tag: String, action: () -> Unit) {
            WorkspaceMenuItem({ Text(label,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium) },
                action,Modifier.height(if (workspace && tabletDialogs) 48.dp else 40.dp).testTag(tag),enabled=active)
        }
        if (page=="list") {
            row(t("保存到本地","Save locally"),"device-save") { page="name"; error="" }
            row(t("云布局与上传…","Cloud layouts and upload…"),"device-cloud",cloud)
            HorizontalDivider(color=TradingColors.Border)
            Text(t("本地布局","On this device"),Modifier.padding(horizontal=16.dp,vertical=8.dp),
                style=MaterialTheme.typography.labelMedium,color=TradingColors.Muted)
            if (list?.isEmpty()==true) Text(t("还没有保存的布局","No saved layouts"),Modifier.padding(16.dp),style=MaterialTheme.typography.bodySmall)
            list.orEmpty().forEach { title ->
                row(title,"device-item-$title") { name=title; page="open"; error="" }
            }
        } else {
            Column(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=6.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                val label = when(page) {
                    "open" -> t("打开并替换当前图表","Open and replace current chart")
                    "delete" -> t("删除本地布局","Delete local layout")
                    "replace" -> t("覆盖本地布局","Replace local layout")
                    else -> t("保存到本地","Save locally")
                }
                val warning = workspace && (page == "replace" || page == "delete")
                Text(label,style=if (workspace) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall)
                if (page=="name") OutlinedTextField(name,{name=it.take(48)},Modifier.fillMaxWidth().testTag("device-name"),
                    enabled=active,label={ Text(t("布局名称","Layout name")) },singleLine=true)
                else Text(name,style=if (workspace) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium)
                Text(t("仅操作本机副本，云端保持不变","Only this device is affected"),style=MaterialTheme.typography.bodySmall,color=TradingColors.Muted)
                val footer: @Composable () -> Unit = {
                    TextButton({ page="list"; error=""; name=actions.localNames[tab].orEmpty() },enabled=active,
                        modifier = if (workspace) Modifier.dialogButtonSize(false) else Modifier,
                        border = if (workspace) BorderStroke(1.dp, TradingColors.Border) else null,
                        shape = if (workspace) dialogButtonShape else ButtonDefaults.textShape,
                        colors = if (workspace) ButtonDefaults.textButtonColors(contentColor = TradingColors.Ink)
                            else ButtonDefaults.textButtonColors()) { Text(t("返回","Back")) }
                    if (page=="open") TextButton({ page="delete" },enabled=active,
                        shape = if (workspace) dialogButtonShape else ButtonDefaults.textShape) {
                        Text(t("删除","Delete"),color=if (workspace) TradingColors.Loss else MaterialTheme.colorScheme.error)
                    }
                    Button({
                        val matching=list.orEmpty().firstOrNull { it.equals(name.trim(),true) }
                        if (page=="name" && matching!=null) { name=matching;page="replace" } else commit()
                    },Modifier.testTag("device-confirm").then(if (workspace) Modifier.dialogButtonSize() else Modifier),
                        enabled=active && name.trim().matches(CloudArchive.name),
                        shape = if (workspace) dialogButtonShape else ButtonDefaults.shape,
                        colors = when {
                            warning -> ButtonDefaults.buttonColors(containerColor = TradingColors.Loss, contentColor = contentOn(TradingColors.Loss))
                            workspace -> brandButtonColors()
                            else -> ButtonDefaults.buttonColors()
                        }) {
                        Text(if(page=="name")t("保存","Save") else t("确认","Confirm"))
                    }
                }
                if (workspace) DialogActions(content = footer)
                else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { footer() }
            }
        }
        if(error.isNotBlank()) Text(error,Modifier.padding(12.dp),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
    }
}
