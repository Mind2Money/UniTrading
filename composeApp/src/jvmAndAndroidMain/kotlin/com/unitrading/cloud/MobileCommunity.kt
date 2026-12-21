package com.unitrading.cloud

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.SnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.app.UiLanguage
import com.unitrading.ui.*
import kotlinx.coroutines.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class AndroidLayouts(disk: SnapshotStore) {
    internal val storage = MobileLayoutStore(disk)
    val snapshots: SnapshotStore get() = storage
    internal val client = CommunityClient(CommunityHttp)
    internal val revisions = mutableMapOf<String, Pair<String,String>>()
}

/** Inside the license gate. Never create a community session from a broker login. */
@Composable
fun AndroidLayoutHost(runtime: TradingRuntime, layouts: AndroidLayouts, content: @Composable () -> Unit) {
    var tab by remember { mutableStateOf<String?>(null) }
    val actions = remember(runtime) {
        CommunityActions({ tab = runtime.desktopLayoutTarget?.invoke() ?: "main" }, { tab = it }).apply { mobile = true }
    }
    CompositionLocalProvider(LocalCommunity provides actions) { content() }
    tab?.let { id ->
        val theme by runtime.theme.settings.collectAsState()
        TradingTheme(theme) {
            CloudDialog(runtime, layouts.storage, layouts.client, layouts.revisions, id) { tab = null }
        }
    }
}

private enum class Page { LOGIN, REGISTER, LIST, SAVE, OPEN }

@Composable
internal fun CloudDialog(runtime: TradingRuntime, store: MobileLayoutStore, client: CommunityClient,
    revisions: MutableMap<String, Pair<String,String>>, tab: String, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    fun t(cn: String, english: String) = if (en) english else cn
    val palette = TradingColors
    val type = MaterialTheme.typography
    var page by remember { mutableStateOf(if (client.user.isBlank()) Page.LOGIN else Page.LIST) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var account by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf(emptyList<RemoteLayout>()) }
    var selected by remember { mutableStateOf<RemoteLayout?>(null) }
    var pending by remember { mutableStateOf<CloudArchive?>(null) }
    var title by remember { mutableStateOf("") }
    var library by remember { mutableStateOf(false) }
    var theme by remember { mutableStateOf(false) }
    val storeView = remember(runtime) { runtime.desktopWorkspaceSaver }
    fun current() = tab == runtime.desktopLayoutTarget?.invoke() && storeView != null && storeView === runtime.desktopWorkspaceSaver
    val ready = t("请先完成当前操作，重新打开布局设置。", "Finish the active operation and reopen layouts.")
    fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        note = ""
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: UnsupportedRange) { note = t("手机不支持 Range，此布局未应用。", "Range layouts cannot be applied on a phone.") }
            catch (e: CloudFailure) {
                note = when (e.status) {
                    401 -> {
                        client.clear(); revisions.clear(); entries = emptyList(); pending = null; page = Page.LOGIN
                        t("登录失效或账号密码不正确。", "Session expired or incorrect credentials.")
                    }
                    403 -> t("社区授权未开通或已到期。", "Community access is unavailable or expired.")
                    409 -> t("名称已存在或版本已更新，请刷新后重试。", "Name taken or version changed. Refresh first.")
                    429 -> t("请求过于频繁，请稍后再试。", "Too many requests. Try again later.")
                    else -> t("社区请求失败", "Community request failed") + " (HTTP ${e.status})"
                }
            } catch (_: IllegalStateException) { note = ready }
            catch (_: Exception) { note = t("操作未完成，请检查网络、布局大小及版本。", "Action incomplete. Check network, layout size and version.") }
            finally { busy = false }
        }
    }
    suspend fun index() {
        entries = withContext(Dispatchers.IO) { client.list() }
    }
    LaunchedEffect(client) { if (client.user.isNotEmpty()) work { index() } }
    val auth = page == Page.LOGIN || page == Page.REGISTER
    val register = page == Page.REGISTER
    val compact = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.let {
        with(androidx.compose.ui.platform.LocalDensity.current) { minOf(it.width,it.height).toDp() < 600.dp }
    }
    fun dismiss() {
        if (busy) return
        if (page == Page.SAVE || page == Page.OPEN) { page = Page.LIST; pending = null; note = "" } else close()
    }
    Dialog(::dismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(Modifier.imePadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Surface(Modifier.widthIn(max = if (compact) 390.dp else 490.dp).fillMaxWidth()
                .heightIn(max = minOf(552.dp, maxHeight * .94f)).testTag("community-dialog"),
                color = palette.Surface, contentColor = palette.Ink, shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp,palette.Border)) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp).heightIn(min = 50.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        ChartPanelIcon(if (auth) AppIcons.AccountCircle else AppIcons.Folder)
                        Text(when(page) {
                            Page.LOGIN -> t("社区登录","Community sign in")
                            Page.REGISTER -> t("注册社区账号","Create community account")
                            Page.SAVE -> t("保存布局","Save layout")
                            Page.OPEN -> t("打开布局","Open layout")
                            Page.LIST -> t("云端布局","Cloud layouts")
                        },Modifier.weight(1f), style = type.titleMedium)
                        if (page == Page.LIST) ActionIcon(AppIcons.Sync,"刷新","cloud-refresh",enabled = !busy) { work { index() } }
                        ActionIcon(AppIcons.Close,"关闭","cloud-close",enabled = !busy,onClick = ::dismiss)
                    }
                    HorizontalDivider(color = palette.Border)
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    Column(Modifier.weight(1f, fill = false).verticalScroll(key(page) { rememberScrollState() }).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (note.isNotEmpty()) Text(note, color = palette.Accent, style = type.bodySmall, modifier = Modifier.testTag("cloud-notice"))
                        if (auth) {
                            Text(t("使用 Windows 社区账号，请勿输入交易密码。","Use your Windows community login. Never enter a broker password."),
                                color = palette.Muted, style = type.bodySmall)
                            OutlinedTextField(account,{ account = it.take(32) },Modifier.fillMaxWidth().testTag("cloud-user"),
                                enabled = !busy, singleLine = true, label = { Text(t("社区账号","Username")) })
                            @Composable fun secret(text: String, label: String, tag: String, update: (String) -> Unit) {
                                OutlinedTextField(text,{ update(it.take(128)) },Modifier.fillMaxWidth().testTag(tag),
                                    enabled = !busy, singleLine = true, label = { Text(label) },
                                    visualTransformation = PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                            }
                            secret(password, t("密码","Password"), "cloud-password") { password = it }
                            if (register) secret(repeat,t("确认密码","Confirm password"),"cloud-repeat") { repeat = it }
                            Button({
                                val user = account.trim()
                                val value = password
                                if (register && (value != repeat || value.length < 12)) {
                                    note = t("两次输入需一致，至少 12 个字符。","Use matching passwords of at least 12 characters.")
                                } else {
                                    password = ""; repeat = ""
                                    work {
                                        withContext(Dispatchers.IO) { client.authenticate(user,value,register) }
                                        if (register) { page = Page.LOGIN; note = t("注册成功，请登录。","Registered. Sign in now.") }
                                        else { page = Page.LIST; index() }
                                    }
                                }
                            },Modifier.fillMaxWidth().testTag("cloud-login"),enabled = !busy && password.isNotEmpty() && account.isNotBlank()) {
                                Text(if (register) t("注册","Create account") else t("登录","Sign in"))
                            }
                            TextButton({ password = ""; repeat = ""; note = ""; page = if (register) Page.LOGIN else Page.REGISTER },
                                enabled = !busy) { Text(if (register) t("返回登录","Back to sign in") else t("注册账号","Create account")) }
                        } else if (page == Page.LIST) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(client.user,Modifier.weight(1f),style = type.labelLarge)
                                TextButton({ work {
                                    revisions.clear(); entries = emptyList(); page = Page.LOGIN
                                    withContext(Dispatchers.IO) { client.logout() }
                                } },enabled = !busy) { Text(t("退出登录","Sign out")) }
                            }
                            Button({
                                title = ""; selected = null; page = Page.SAVE; note = ""
                            }, Modifier.fillMaxWidth().testTag("cloud-new"), enabled = !busy) { Text(t("保存为新布局","Save as new layout")) }
                            if (entries.isEmpty() && !busy) Text(t("暂无云端布局","No saved layouts"),style = type.bodySmall,color = palette.Muted)
                            entries.forEachIndexed { index, item ->
                                HorizontalDivider(color = palette.Border)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TextButton({ work {
                                        check(current())
                                        pending = withContext(Dispatchers.IO) { client.download(item) }
                                        selected = item; page = Page.OPEN
                                    } }, Modifier.weight(1f).testTag("cloud-open-$index"),enabled = !busy) {
                                        Column(Modifier.fillMaxWidth()) {
                                            Text(item.title,style = type.titleSmall,color = palette.Ink,maxLines = 1,overflow = TextOverflow.Ellipsis)
                                            val date = Instant.ofEpochSecond(item.date).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                                            Text(listOf(item.caption,date).filter { it.isNotEmpty() }.joinToString(" · "),
                                                style = type.bodySmall,color = palette.Muted,maxLines = 1,overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    TextButton({ selected = item; title = item.title; page = Page.SAVE; note = "" },
                                        Modifier.testTag("cloud-overwrite-$index"), enabled = !busy) { Text(t("覆盖","Replace")) }
                                }
                            }
                        } else {
                            val item = selected
                            val opening = page == Page.OPEN
                            if (opening || item != null) Text(title.takeUnless { opening } ?: item!!.title, style = type.titleSmall)
                            else OutlinedTextField(title,{ title = it.take(48) },Modifier.fillMaxWidth().testTag("cloud-title"),
                                enabled = !busy, singleLine = true, label = { Text(t("布局名称","Layout name")) })
                            Text(if (opening) t("将替换当前图表、绘图、指标、共享视图和全局绘图。","Replace this chart, drawings, indicators, shared views and global drawings.")
                                else t("包含当前标签页、指标、绘图、共享视图和全局绘图。覆盖后旧分享码失效。","Includes this tab, indicators, drawings and shared views. Replacing invalidates old share codes."),
                                style = type.bodySmall,color = palette.Muted)
                            @Composable fun option(label: String, bit: Int, enabled: Boolean, update: (Boolean) -> Unit) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(if (opening) ((pending?.flags ?: 0) and bit) != 0 else enabled,
                                        onCheckedChange = if (opening || busy) null else update)
                                    Text(label,style = type.bodyMedium)
                                }
                            }
                            option(t("指标收藏、模板和 Pine 源码","Indicator library, templates and Pine source"),1,library) { library = it }
                            option(t("自选和主题","Watchlist and theme"),2,theme) { theme = it }
                            Button({ work {
                                check(current() && storeView?.invoke() == true && current())
                                if (opening) {
                                    val incoming = checkNotNull(pending)
                                    val (before, after) = withContext(Dispatchers.Default) {
                                        val before = store.capture(incoming.flags)
                                        before to incoming.transplant("main",tab,before,compact)
                                    }
                                    check(current())
                                    store.install(incoming.flags,before,after) { runtime.reloadChartWorkspace("theme-v1.json" in after) }
                                    revisions[tab] = item!!.title to item.rev
                                    close()
                                } else {
                                    val name = title.trim()
                                    val bound = revisions[tab]
                                    if (item != null && bound?.first == name && bound.second != item.rev) {
                                        note = t("云端版本已变化，请重新打开或另存。","Cloud version changed. Reopen or save as new.")
                                        return@work
                                    }
                                    val flags = (if (library) 1 else 0) + (if (theme) 2 else 0)
                                    val archive = withContext(Dispatchers.Default) {
                                        val data = CloudArchive(flags,store.capture(flags))
                                        CloudArchive(flags,data.transplant(tab,"main", emptyMap(),compact))
                                    }
                                    check(current())
                                    val rev = withContext(Dispatchers.IO) { client.save(name,item?.rev.orEmpty(),archive) }
                                    revisions[tab] = name to rev
                                    page = Page.LIST; note = t("布局已保存。","Layout saved.")
                                    index()
                                }
                            } },Modifier.fillMaxWidth().testTag("cloud-confirm"),
                                enabled = !busy && (opening || title.trim().matches(CloudArchive.name))) {
                                Text(if (opening) t("确认应用","Apply layout") else if (item == null) t("保存","Save") else t("确认覆盖","Confirm replace"))
                            }
                        }
                    }
                }
            }
        }
    }
}
