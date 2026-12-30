package com.unitrading.cloud

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import com.unitrading.chart.TabletPopupFrame
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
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
    internal val recent = RecentTabletLayouts()
    val snapshots: SnapshotStore get() = storage
    internal val client = CommunityClient(CommunityHttp)
    internal val revisions = mutableMapOf<String, Pair<String,String>>()
}

/** Inside the license gate. Never create a community session from a broker login. */
@Composable
fun AndroidLayoutHost(runtime: TradingRuntime, layouts: AndroidLayouts, content: @Composable () -> Unit) {
    var tab by remember { mutableStateOf<String?>(null) }
    var fromChart by remember { mutableStateOf(false) }
    val compact = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.let {
        with(androidx.compose.ui.platform.LocalDensity.current) { minOf(it.width,it.height).toDp() < 600.dp }
    }
    var menuOpen by remember { mutableStateOf(false) }
    val actions = remember(runtime, layouts, compact) {
        CommunityActions({ fromChart=false;tab = runtime.desktopLayoutTarget?.invoke() ?: "main" }, { fromChart=true;tab = it }).apply {
            mobile = true
            aliasSync = { epoch, save, select ->
                syncSelectedAliases(runtime, layouts.client.user, save, { layouts.client.sessionId() == epoch },
                    select) { layouts.client.aliases(epoch,it) }
            }
            observe = { id,notify -> layouts.storage.marks.observe(id,{ layouts.client.user },notify) }
            authorName = { layouts.client.user }
            pine = layouts.client.pine
            drawingTemplates = layouts.client.drawingTemplates
            val device = DeviceLayouts(layouts.storage)
            localNames = device.links()
            if (!compact) {
                val owner = this
                catalog = tabletCatalog(runtime, layouts, owner)
                menu = { id, dismiss, _ ->
                    DisposableEffect(owner) {
                        menuOpen = true
                        onDispose { menuOpen = false }
                    }
                    CloudDialog(runtime, layouts.storage, layouts.client, layouts.revisions, id, true, owner, dismiss)
                }
            }
            forgetLocal = { id ->
                layouts.revisions.remove(id)
                runCatching { localNames = device.forget(id) }.onFailure { linkWarning = true }
                runCatching { LocalLayoutLinks(layouts.storage).forget(id) }.onFailure { linkWarning = true }
            }
        }
    }
    LaunchedEffect(actions) {
        if (!compact && layouts.client.sessionId() != null) {
            actions.names = LocalLayoutLinks(layouts.storage).load(layouts.client.user).mapValues { it.value.title }
        }
    }
    val monitor = remember(layouts, actions) { CloudAutoSave(layouts.storage,layouts.client).also { it.report = actions::layoutSaving } }
    LaunchedEffect(runtime,monitor,compact) { monitor.run(runtime,compact) { tab == null && !menuOpen } }
    CompositionLocalProvider(LocalCommunity provides actions, LocalRecentLayouts provides layouts.recent) { content() }
    tab?.let { id ->
        val theme by runtime.theme.settings.collectAsState()
        TradingTheme(theme) {
            // This dialog is hosted above TradingScreen. Keep layout confirmations on the same
            // tablet scale, without applying it to the chart or to the phone's settings.
            CompositionLocalProvider(LocalTabletWorkspace provides !compact, LocalRecentLayouts provides layouts.recent) {
                CloudDialog(runtime, layouts.storage, layouts.client, layouts.revisions, id, fromChart, actions) { tab = null }
            }
        }
    }
}

private val LocalRecentLayouts = staticCompositionLocalOf<RecentTabletLayouts?> { null }

private enum class Page { SETTINGS, LOCAL, LOGIN, CHANGE, LIST, SAVE, OPEN, OPTIONS, IMPORT, DEVICES, HISTORY, RENAME, COPY }

@Composable
internal fun CloudDialog(runtime: TradingRuntime, store: MobileLayoutStore, client: CommunityClient,
    revisions: MutableMap<String, Pair<String,String>>, tab: String, fromChart: Boolean = false, actions: CommunityActions? = null, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    fun t(cn: String, english: String) = if (en) english else cn
    val palette = TradingColors
    val type = MaterialTheme.typography
    var page by remember { mutableStateOf(if (fromChart) Page.SETTINGS else if (client.user.isBlank()) Page.LOGIN else Page.LIST) }
    var working by remember { mutableStateOf(false) }
    var indexing by remember { mutableStateOf(false) }
    var indexFailed by remember { mutableStateOf(false) }
    var fetching by remember { mutableStateOf(false) }
    val busy = working || indexing || fetching
    var note by remember { mutableStateOf("") }
    var account by remember { mutableStateOf("") }
    var initial by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("") }
    var onlyStars by remember { mutableStateOf(false) }
    var shareInput by remember { mutableStateOf("") }
    var devices by remember { mutableStateOf(emptyList<CommunityDevice>()) }
    var versions by remember { mutableStateOf(emptyList<LayoutVersion>()) }
    class Review(val action: String, val message: String, val destructive: Boolean, val accept: () -> Unit)
    var confirm by remember { mutableStateOf<Review?>(null) }
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf(emptyList<RemoteLayout>()) }
    var selected by remember { mutableStateOf<RemoteLayout?>(null) }
    var pending by remember { mutableStateOf<CloudArchive?>(null) }
    var title by remember { mutableStateOf("") }
    var library by remember { mutableStateOf(false) }
    var theme by remember { mutableStateOf(false) }
    val storeView = remember(runtime) { runtime.desktopWorkspaceSaver }
    val links = remember(store) { LocalLayoutLinks(store) }
    val device = remember(store) { DeviceLayouts(store) }
    var locals by remember { mutableStateOf(emptyList<String>()) }
    var bindings by remember { mutableStateOf<Map<String,LocalLink>>(emptyMap()) }
    var consent by remember { mutableStateOf(false) }
    fun persistLinks(replacement: LocalLink? = null) {
        val changed = revisions.mapValues { (id, v) ->
            if (id==tab && replacement!=null) replacement
            else bindings[id]?.copy(title=v.first,revision=v.second) ?: LocalLink(v.first,v.second)
        }
        links.save(client.user,changed)
        bindings=changed
        actions?.names=changed.mapValues { it.value.title }
    }
    suspend fun restoreLinks() {
        val owner = client.user
        val loaded = withContext(Dispatchers.IO) { links.load(owner) }
        if (owner != client.user) return
        bindings=loaded
        revisions.clear()
        revisions.putAll(bindings.mapValues { (_, v) -> v.title to v.revision })
        actions?.names=bindings.mapValues { it.value.title }
    }
    fun current() = tab == runtime.desktopLayoutTarget?.invoke() && storeView != null && storeView === runtime.desktopWorkspaceSaver
    val ready = t("请先完成当前操作，重新打开布局设置。", "Finish the active operation and reopen layouts.")
    fun date(time: Long) = if (time == 0L) t("旧版登录","Legacy session") else
        Instant.ofEpochSecond(time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
    fun reset() {
        actions?.names=emptyMap();bindings=emptyMap();consent=false
        revisions.clear(); entries = emptyList(); devices = emptyList(); versions = emptyList()
        pending = null; selected = null; title = ""; shareInput = ""; initial = ""; password = ""; repeat = ""
        filter = ""; onlyStars = false; page = Page.LOGIN
    }
    fun replace(updated: RemoteLayout) {
        entries = entries.map { if (it.title == updated.title) updated else it }
        if (selected?.title == updated.title) selected = updated
    }
    fun work(readingIndex: Boolean = false, block: suspend () -> Unit) {
        if (working || (readingIndex && indexing)) return
        if (readingIndex) { indexing = true; indexFailed = true } else working = true
        note = ""
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: ChangeRequired) { page = Page.CHANGE }
            catch (_: UnsupportedRange) { note = t("手机不支持 Range，此布局未应用。", "Range layouts cannot be applied on a phone.") }
            catch (e: CloudFailure) {
                note = when (e.status) {
                    401 -> {
                        val prior = page
                        val draft = title
                        client.clear(); reset()
                        if (readingIndex) { page = prior; title = draft }
                        t("登录失效或账号密码不正确。", "Session expired or incorrect credentials.")
                    }
                    400 -> t("请检查输入内容及密码长度。","Check the input and password length.")
                    404 -> t("分享码已失效、记录不存在或社区服务需升级。","Code expired, item missing or service update required.")
                    422 -> t("云端空间已满，请先清理不用的布局。","Cloud storage is full. Remove unused layouts first.")
                    403 -> t("社区授权未开通或已到期。", "Community access is unavailable or expired.")
                    409 -> t("名称已存在或版本已更新，请刷新后重试。", "Name taken or version changed. Refresh first.")
                    429 -> t("请求过于频繁，请稍后再试。", "Too many requests. Try again later.")
                    else -> t("社区请求失败", "Community request failed") + " (HTTP ${e.status})"
                }
            } catch (_: IllegalStateException) { note = ready }
            catch (_: Exception) { note = t("操作未完成，请检查网络、布局大小及版本。", "Action incomplete. Check network, layout size and version.") }
            finally { if (readingIndex) indexing = false else working = false }
        }
    }
    suspend fun index() {
        val session = checkNotNull(client.sessionId())
        val fresh = withContext(Dispatchers.IO) { client.list() }
        check(client.sessionId() == session)
        entries = fresh
        indexFailed = false
    }
    LaunchedEffect(client) {
        launch { locals = withContext(Dispatchers.IO) { device.names() } }
        if (client.user.isNotEmpty()) {
            restoreLinks()
            work(readingIndex = true) { index() }
        }
    }
    fun enable(target: RemoteLayout?) {
        val linked=bindings[tab]
        title = target?.title.orEmpty(); selected = target
        library = target!=null && linked?.title==target.title && linked.flags and 1 != 0
        theme = target!=null && linked?.title==target.title && linked.flags and 2 != 0
        consent = true; page = Page.SAVE; note = ""
    }
    val auth = page == Page.LOGIN || page == Page.CHANGE
    val changing = page == Page.CHANGE
    val compact = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.let {
        with(androidx.compose.ui.platform.LocalDensity.current) { minOf(it.width,it.height).toDp() < 600.dp }
    }
    // Display the confirmation immediately. Navigating back cancels this effect,
    // and a late reply can never apply to a subsequent selection.
    LaunchedEffect(page,selected) {
        val item = selected
        if (page != Page.OPEN || item == null || pending != null) return@LaunchedEffect
        fetching = true
        try {
            pending = withContext(Dispatchers.IO) { client.download(item) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (e is CloudFailure && e.status == 401) { client.clear(); reset() }
            else { page = Page.LIST; selected = null }
            note = t("布局未下载，请刷新列表后重试。","Could not download layout. Refresh and try again.")
        } finally { fetching = false }
    }
    fun dismiss() {
        if (working) return
        if (page == Page.SETTINGS || page == Page.LIST || page == Page.LOGIN) { close(); return }
        note = ""; pending = null
        page = when (page) {
            Page.CHANGE -> { initial = ""; password = ""; repeat = ""; Page.LOGIN }
            Page.COPY, Page.RENAME, Page.HISTORY -> Page.OPTIONS
            else -> { selected = null; shareInput = ""; Page.LIST }
        }
    }
    val tabletLayout = !compact && !auth && LocalTabletWorkspace.current
    val menu = tabletLayout && page == Page.SETTINGS
    val workspace = workspaceDialogs && !auth
    val primary = if (workspace) brandButtonColors() else ButtonDefaults.buttonColors()
    val textShape = if (workspace) dialogButtonShape else ButtonDefaults.textShape
    val rowHeight = if (tabletDialogs) 48.dp else 40.dp
    val recent = LocalRecentLayouts.current ?: remember { RecentTabletLayouts() }
    val panelWidth = when {
        compact -> 390.dp
        auth -> 490.dp
        menu -> 310.dp
        page == Page.LIST || page == Page.HISTORY -> 720.dp
        else -> 568.dp
    }
    @Composable fun shareAction(item: RemoteLayout) {
        val shared = item.code.isNotEmpty()
        Row(Modifier.fillMaxWidth().heightIn(min = 46.dp).testTag("cloud-share")
            .toggleable(shared,!busy,Role.Switch) {
                confirm = Review(if (shared) t("关闭分享", "Revoke sharing") else t("开启分享", "Share layout"), item.title + "\n" + (if (shared) t("关闭分享？已获取的副本不会被删除。","Revoke code? Downloaded copies remain.")
                else t("持码的社区用户可获取完整副本，可能包含自选、绘图及私人 Pine 源码。仅分享给可信用户。","Anyone signed in with the code can download a full copy, potentially including your watchlist and private Pine source.")), destructive = shared) {
                    work { replace(withContext(Dispatchers.IO) { client.share(item) }) }
                }
            },verticalAlignment = Alignment.CenterVertically) {
            if (menu) {
                Icon(AppIcons.Link, null, Modifier.padding(start = 4.dp).size(19.dp), tint = palette.Muted)
                Spacer(Modifier.width(12.dp))
            }
            Text(t("分享布局","Share layout"), Modifier.weight(1f),
                style = if (menu) type.bodyMedium else LocalTextStyle.current)
            CompactSwitch(shared,null,enabled = !busy)
        }
    }
    @Composable fun window(content: @Composable () -> Unit) {
        if (menu) {
            TabletPopupFrame(::dismiss, compact = true, menuDesignWidth = panelWidth, content = content)
        } else {
            TabletLargeDialog(::dismiss, DialogProperties(usePlatformDefaultWidth = false), tabletLayout,
                width = panelWidth + 24.dp, height = 796.dp, content = content)
        }
    }
    window {
        val safe = if (compact || tabletLayout) Modifier else Modifier.safeDrawingPadding()
        BoxWithConstraints(if (menu) Modifier else safe.imePadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
            val panelHeight = if (compact) minOf(552.dp, maxHeight * .94f) else minOf(780.dp, maxHeight)
            Surface(Modifier.widthIn(max = panelWidth).fillMaxWidth()
                .heightIn(max = panelHeight).testTag("community-dialog"),
                color = palette.Surface, contentColor = palette.Ink, shape = RoundedCornerShape(if (workspace) 12.dp else 14.dp),
                shadowElevation = if (workspace && !menu) 8.dp else 0.dp,
                border = BorderStroke(1.dp,palette.Border)) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp).heightIn(min = 50.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        ChartPanelIcon(if (auth) AppIcons.AccountCircle else AppIcons.Folder)
                        Text(when(page) {
                            Page.SETTINGS -> t("布局设置","Layout settings")
                            Page.LOCAL -> t("保存到本地","Save locally")
                            Page.LOGIN -> t("社区登录","Community sign in")
                            Page.CHANGE -> t("首次登录 · 修改密码","Change temporary password")
                            Page.OPTIONS -> t("管理布局","Manage layout")
                            Page.DEVICES -> t("登录设备","Signed-in devices")
                            Page.IMPORT -> t("使用分享码","Import shared layout")
                            Page.HISTORY -> t("版本历史","Version history")
                            Page.COPY -> t("复制布局","Copy layout")
                            Page.RENAME -> t("重命名","Rename layout")
                            Page.SAVE -> t("保存布局","Save layout")
                            Page.OPEN -> t("打开布局","Open layout")
                            Page.LIST -> t("打开布局","Open layout")
                        },Modifier.weight(1f), style = type.titleMedium)
                        if (page == Page.LIST && client.user.isNotBlank()) ActionIcon(AppIcons.Sync,"刷新","cloud-refresh",enabled = !busy) { work { index() } }
                        ActionIcon(if (auth || page == Page.SETTINGS || page == Page.LIST) AppIcons.Close else AppIcons.ArrowBack,t("返回","Back"),"cloud-close",enabled = !working,onClick = ::dismiss)
                    }
                    HorizontalDivider(color = palette.Border)
                    Box(Modifier.fillMaxWidth().height(4.dp)) {
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    Column(Modifier.weight(1f, fill = false).verticalScroll(key(page) { rememberScrollState() })
                        .padding(if (menu) 8.dp else 14.dp),
                        verticalArrangement = Arrangement.spacedBy(if (menu) 1.dp else 10.dp)) {
                        if (note.isNotEmpty()) Text(note, color = palette.Accent, style = type.bodySmall, modifier = Modifier.testTag("cloud-notice"))
                        if (page==Page.SETTINGS) {
                            val linked = bindings[tab]
                            val auto = linked?.automatic==true
                            val target = entries.firstOrNull { it.title == linked?.title }
                            fun start() {
                                if (client.user.isBlank()) page=Page.LOGIN
                                else if (linked!=null && target?.rev!=linked.revision) note=t("云端已变化，请重新打开或另存","Reopen or save as new")
                                else enable(target)
                            }
                            @Composable fun menuRow(cn: String, label: String, tag: String, enabled: Boolean = !busy, run: () -> Unit) {
                                if (menu) {
                                    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = run)
                                        .testTag(tag).heightIn(min = rowHeight).menuFeedback(enabled = enabled)
                                        .padding(horizontal = 4.dp, vertical = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        val icon = when (tag) {
                                            "sync-now" -> AppIcons.Sync
                                            "cloud-view-code" -> AppIcons.Link
                                            "cloud-copy" -> WorkspaceIcons.copy
                                            "cloud-rename" -> AppIcons.Edit
                                            "overwrite-local" -> AppIcons.Download
                                            "sync-new" -> AppIcons.Add
                                            "open-layouts" -> AppIcons.Folder
                                            else -> AppIcons.History
                                        }
                                        val tint = if (enabled) palette.Muted else palette.Muted.copy(alpha = .55f)
                                        Icon(icon, null, Modifier.size(19.dp), tint = tint)
                                        Spacer(Modifier.width(12.dp))
                                        Text(t(cn,label), Modifier.weight(1f), style = type.bodyMedium,
                                            color = if (!enabled) tint else if (tag == "overwrite-local") palette.Loss else palette.Ink)
                                        if (tag == "open-layouts") {
                                            Icon(AppIcons.ChevronRight, null, Modifier.size(17.dp), tint = tint)
                                        }
                                    }
                                } else if (workspace) {
                                    WorkspaceMenuItem({
                                        Text(t(cn,label), style = type.bodyMedium,
                                            color = if (!enabled) palette.Muted else if (tag == "overwrite-local") palette.Loss else palette.Ink)
                                    }, run, Modifier.testTag(tag).heightIn(min = rowHeight), enabled = enabled)
                                } else TextButton(run,Modifier.fillMaxWidth().heightIn(min=if (compact) 38.dp else 48.dp).testTag(tag),enabled=enabled,
                                    contentPadding=PaddingValues(horizontal=4.dp,vertical=2.dp)) {
                                    Text(t(cn,label),Modifier.fillMaxWidth(),style=type.bodyMedium,color=palette.Ink)
                                }
                            }
                            Row(Modifier.fillMaxWidth().heightIn(min=if (compact) 40.dp else 48.dp).testTag("cloud-auto")
                                .toggleable(auto,!busy,Role.Switch) {
                                    if (auto && linked!=null) work {
                                        check(links.replace(client.user,tab,linked,linked.copy(automatic=false)))
                                        restoreLinks()
                                    } else start()
                                },verticalAlignment=Alignment.CenterVertically) {
                                if (menu) {
                                    Icon(AppIcons.History, null, Modifier.padding(start = 4.dp).size(19.dp), tint = palette.Muted)
                                    Spacer(Modifier.width(12.dp))
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(t("自动保存到云端","Cloud autosave"),style=type.bodyMedium)
                                    (linked?.title ?: actions?.localNames?.get(tab))?.let { Text(it,style=type.bodySmall,color=palette.Muted) }
                                }
                                CompactSwitch(auto,null,enabled=!busy)
                            }
                            if (linked != null || (!menu && actions?.names?.get(tab) != null)) {
                                menuRow(if (menu) "立即保存" else "立即保存到云端","Save to cloud now","sync-now",!busy && linked != null) {
                                    work {
                                        val link = checkNotNull(linked)
                                        val epoch = checkNotNull(client.sessionId())
                                        val owner = client.user
                                        actions?.layoutSaving(tab,link.title,epoch,"saving")
                                        try {
                                        check(current() && storeView?.invoke() == true && current())
                                        val flags = link.flags
                                        val rev = withContext(Dispatchers.IO) {
                                            val data = CloudArchive(flags,store.capture(flags))
                                            val archive = CloudArchive(flags,data.transplant(tab,"main",emptyMap(),compact))
                                            val saved = client.save(link.title,link.revision,archive,epoch,immediate=true) {
                                                current() && links.load(owner)[tab] == link
                                            }
                                            check(client.sessionId()==epoch && links.replace(owner,tab,link,link.copy(revision=saved)))
                                            store.marks.saved(saved,archive)
                                            saved
                                        }
                                        check(client.sessionId() == epoch)
                                        restoreLinks()
                                        target?.let { replace(it.copy(rev=rev,code="",date=System.currentTimeMillis()/1000,history=it.history+1)) }
                                        actions?.layoutSaving(tab,link.title,epoch,"")
                                        note=t("已保存到云端","Saved to cloud")
                                        } catch (e: Exception) {
                                            actions?.layoutSaving(tab,link.title,epoch,"failed")
                                            throw e
                                        }
                                    }
                                }
                                if (!menu) menuRow("分享与管理布局","Share and manage","manage-linked",!busy && target != null) { selected=target;page=Page.OPTIONS }
                            }
                            actions?.localNames?.get(tab)?.let { local ->
                                menuRow("覆盖本地 · $local","Overwrite local · $local","overwrite-local") {
                                    confirm = Review(t("覆盖本地布局", "Replace local layout"), t("覆盖本地布局「$local」？","Replace local layout $local?"), destructive = true) {
                                        work {
                                            check(current() && storeView?.invoke()==true && current())
                                            withContext(Dispatchers.IO) { device.save(tab,local,compact,true) }
                                            note=t("已保存到本地","Saved locally")
                                        }
                                    }
                                }
                            }
                            if (menu && target != null) {
                                shareAction(target)
                                if (target.code.isNotEmpty()) menuRow("查看分享码","View code","cloud-view-code") {
                                    selected = target; page = Page.OPTIONS
                                }
                                if (target.history > 0) menuRow("版本历史…","Version history…","cloud-history") {
                                    work {
                                        versions = withContext(Dispatchers.IO) { client.history(target) }
                                        selected = target; page = Page.HISTORY
                                    }
                                }
                                menuRow("复制…","Duplicate…","cloud-copy") {
                                    selected = target; title = ""; page = Page.COPY
                                }
                                menuRow("重命名…","Rename…","cloud-rename") {
                                    selected = target; title = target.title; page = Page.RENAME
                                }
                                HorizontalDivider(color = palette.Border)
                            }
                            if(client.user.isNotBlank()) menuRow("新建并开启自动保存…","New and sync…","sync-new") { enable(null) }
                            if (menu && client.user.isNotBlank() && entries.isNotEmpty()) {
                                HorizontalDivider(color = palette.Border)
                                Text(t("最近使用","Recent"), Modifier.padding(start = 6.dp, top = 6.dp),
                                    style = type.labelMedium, color = palette.Muted)
                                val shortcuts = recent.ordered(client.sessionId(), entries, linked?.title).take(4)
                                shortcuts.forEachIndexed { i, item ->
                                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                                        val active = linked?.title == item.title
                                        Row(Modifier.weight(1f).clickable(enabled = !busy) {
                                            if (!current()) note = ready else {
                                                note = ""; pending = null; selected = item; page = Page.OPEN
                                            }
                                        }.testTag("layout-shortcut-$i").padding(horizontal = 4.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically) {
                                            Icon(if (active) AppIcons.Check else AppIcons.ViewQuilt, null, Modifier.size(18.dp),
                                                tint = if (active) palette.Accent else palette.Muted)
                                            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                                Text(item.title, style = type.bodyMedium, color = if (active) palette.Accent else palette.Ink)
                                                Text(item.caption.ifBlank { date(item.date) }, style = type.bodySmall, color = palette.Muted)
                                            }
                                        }
                                        ActionIcon(if (item.favorite) AppIcons.Star else AppIcons.StarBorder,
                                            if (item.favorite) t("取消收藏","Unfavorite") else t("收藏","Favorite"),"layout-star-$i",
                                            enabled = !busy, iconSize = 18.dp, tint = if (item.favorite) palette.Accent else palette.Muted) {
                                            work { replace(withContext(Dispatchers.IO) { client.favorite(item) }) }
                                        }
                                    }
                                }
                            }
                            HorizontalDivider(color=palette.Border)
                            menuRow("打开布局…","Open layout…","open-layouts", enabled = !working) { page=Page.LIST }
                        } else if (page==Page.LOCAL) {
                            val key=title.trim()
                            OutlinedTextField(title,{ title=it.take(48) }, Modifier.fillMaxWidth().testTag("device-name"),singleLine=true,
                                enabled=!working,label={Text(t("布局名称","Layout name"))})
                            fun saveLocal(name:String,replace:Boolean) = work {
                                check(current() && storeView?.invoke()==true && current())
                                withContext(Dispatchers.IO) { device.save(tab,name,compact,replace) }
                                check(current())
                                val labels=device.bind(tab,name)
                                actions?.localNames=labels
                                locals=device.names();filter="";onlyStars=false;page=Page.LIST
                            }
                            Button({
                                val match=locals.firstOrNull{it.equals(key,true)}
                                if(match==null) saveLocal(key,false)
                                else confirm = Review(t("覆盖本地布局", "Replace local layout"), t("覆盖本地布局「$match」？","Replace local layout $match?"), destructive = true) { saveLocal(match,true) }
                            },Modifier.testTag("device-confirm").dialogButtonSize().then(if (workspace) Modifier.align(Alignment.End) else Modifier),
                                shape = dialogButtonShape, colors = primary, enabled=!working && key.matches(CloudArchive.name)) { Text(t("保存","Save")) }
                        } else if (auth) {
                            Text(if (changing) t("为 $account 设置新密码，至少 12 个字符。","Set a new password for $account, at least 12 characters.")
                                else t("使用管理员提供的社区账号和密码，请勿输入交易密码。","Use your community credentials from the administrator. Never enter a broker password."),
                                color = palette.Muted, style = type.bodySmall)
                            if (!changing) OutlinedTextField(account,{ account = it.take(32) },Modifier.fillMaxWidth().testTag("cloud-user"),
                                enabled = !busy, singleLine = true, label = { Text(t("社区账号","Username")) })
                            @Composable fun secret(text: String, label: String, tag: String, update: (String) -> Unit) {
                                OutlinedTextField(text,{ update(it.take(128)) },Modifier.fillMaxWidth().testTag(tag),
                                    enabled = !busy, singleLine = true, label = { Text(label) },
                                    visualTransformation = PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                            }
                            secret(password, if (changing) t("新密码","New password") else t("密码","Password"), "cloud-password") { password = it }
                            if (changing) secret(repeat,t("确认密码","Confirm password"),"cloud-repeat") { repeat = it }
                            Button({
                                val user = account.trim()
                                val value = password
                                if (changing && (value != repeat || value.codePointCount(0,value.length) < 12 ||
                                        value.isBlank() || value.equals(initial,true) || value.equals(user,true))) {
                                    note = t("两次输入需一致，至少 12 个字符，且不同于账号和临时密码。","Use a matching new password of 12+ characters, different from the username and temporary password.")
                                } else {
                                    if (!changing) initial = value
                                    password = ""; repeat = ""
                                    work {
                                        try {
                                            withContext(Dispatchers.IO) {
                                                client.authenticate(user,initial,replacement = if (changing) value else null)
                                            }
                                        } catch (e: ChangeRequired) { throw e }
                                        catch (e: Exception) {
                                            initial = ""; page = Page.LOGIN; throw e
                                        }
                                        initial = ""; restoreLinks(); page = Page.LIST; index()
                                    }
                                }
                            },Modifier.fillMaxWidth().testTag("cloud-login"), enabled = !busy && password.isNotEmpty() && account.isNotBlank()) {
                                Text(if (changing) t("改密并登录","Change and sign in") else t("登录","Sign in"))
                            }
                        } else if (page == Page.LIST) {
                            val logged=client.user.isNotBlank()
                            if(logged) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(client.user,Modifier.weight(1f),style = type.labelLarge, maxLines = 1,overflow = TextOverflow.Ellipsis)
                                TextButton({ work {
                                    devices = withContext(Dispatchers.IO) { client.devices() }; page = Page.DEVICES
                                } },Modifier.testTag("cloud-devices"),enabled = !busy) { Text(t("设备","Devices")) }
                                TextButton({ work {
                                    reset()
                                    withContext(Dispatchers.IO) { client.logout() }
                                } },enabled = !busy) { Text(t("退出","Sign out")) }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button({
                                    enable(null)
                                }, Modifier.weight(1f).testTag("cloud-new").dialogButtonSize(), enabled = !busy,
                                    shape = dialogButtonShape, colors = primary,
                                    contentPadding = PaddingValues(6.dp)) { Text(t("新建并开启同步","New & sync")) }
                                OutlinedButton({ shareInput = ""; note = ""; page = Page.IMPORT },
                                    Modifier.weight(1f).testTag("cloud-import").dialogButtonSize(false), enabled = !busy,
                                    shape = if (workspace) dialogButtonShape else ButtonDefaults.outlinedShape,
                                    contentPadding = PaddingValues(6.dp)) { Text(t("输入分享码","Import code")) }
                            }
                            }
                            OutlinedTextField(filter, { filter = it.take(48) },
                                Modifier.fillMaxWidth().testTag("cloud-search"), singleLine = true, enabled = !working,
                                textStyle = type.bodyMedium, placeholder = { Text(t("搜索布局或品种","Find layout or symbol"),style = type.bodyMedium) },
                                trailingIcon = { ActionIcon(if (onlyStars) AppIcons.Star else AppIcons.StarBorder,
                                    t("仅看收藏","Favorites only"),"cloud-starred",enabled = !working,iconSize = 20.dp,
                                    tint = if (onlyStars) palette.Accent else palette.Muted) { onlyStars = !onlyStars } })
                            val localRows=locals.filter { !onlyStars && it.contains(filter,true) }
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                Text(t("本地布局","Local layouts")+" · "+locals.size, Modifier.weight(1f), style=type.titleSmall)
                                TextButton({ title=actions?.localNames?.get(tab).orEmpty(); page=Page.LOCAL },Modifier.testTag("device-save").dialogButtonSize(false),
                                    shape = textShape, enabled=!working) { Text(t("保存到本地","Save locally")) }
                            }
                            if(localRows.isEmpty()) Text(if(locals.isEmpty()) t("暂无本地布局","No local layouts") else t("没有匹配的布局","No matches"),style=type.bodySmall,color=palette.Muted)
                            localRows.forEach { name ->
                                Row(verticalAlignment=Alignment.CenterVertically) {
                                    TextButton({
                                        confirm = Review(t("替换当前图表", "Replace chart"), t("打开本地布局「$name」并替换当前图表？","Open local layout $name and replace this chart?"), destructive = true) {
                                            work {
                                                check(current() && storeView?.invoke()==true && current())
                                                val (before,after)=withContext(Dispatchers.IO){device.open(tab,name,compact)}
                                                check(current())
                                                store.install(0,before,after){runtime.reloadChartWorkspace(false)}
                                                links.forget(tab)
                                                revisions.remove(tab)
                                                actions?.names=actions?.names.orEmpty()-tab
                                                val labels=device.bind(tab,name)
                                                actions?.localNames=labels
                                                close()
                                            }
                                        }
                                    },Modifier.weight(1f).testTag("device-item-$name")
                                        .then(if (workspace) Modifier.heightIn(min = rowHeight) else Modifier),
                                        shape = textShape, enabled=!working) {
                                        Text(name,Modifier.fillMaxWidth(),style=type.bodyMedium,color=palette.Ink,maxLines=1,overflow=TextOverflow.Ellipsis)
                                    }
                                    ActionIcon(AppIcons.Delete,t("删除本地布局","Delete local layout"),"local-delete-$name",enabled=!working,iconSize=18.dp) {
                                        confirm = Review(t("删除本地布局", "Delete local layout"), t("删除本地布局「$name」？","Delete local layout $name?"), destructive = true) {
                                            work { val labels=device.delete(name);actions?.localNames=labels;locals=device.names() }
                                        }
                                    }
                                }
                            }
                            HorizontalDivider(color=palette.Border)
                            Text(t("云端布局","Cloud layouts") + when {
                                !logged -> ""
                                indexing -> t(" · 正在读取…"," · Loading…")
                                indexFailed -> t(" · 未能读取，请刷新"," · Refresh to retry")
                                else -> " · "+entries.size+" / 20"
                            },style=type.titleSmall)
                            if(!logged) TextButton({page=Page.LOGIN},Modifier.testTag("login-for-layouts")) { Text(t("登录社区查看云端布局","Sign in for cloud layouts")) }
                            val shown = entries.filter { (!onlyStars || it.favorite) &&
                                (it.title.contains(filter,true) || it.caption.contains(filter,true)) }
                            if (logged && shown.isEmpty() && !busy && !indexFailed) Text(if (entries.isEmpty()) t("暂无云端布局","No saved layouts")
                                else t("没有匹配的布局","No matching layouts"),style = type.bodySmall,color = palette.Muted)
                            shown.forEachIndexed { index, item ->
                                HorizontalDivider(color = palette.Border)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    ActionIcon(if (item.favorite) AppIcons.Star else AppIcons.StarBorder,
                                        if (item.favorite) t("取消收藏","Unfavorite") else t("收藏","Favorite"),"cloud-star-$index",
                                        enabled = !busy, iconSize = 20.dp, tint = if (item.favorite) palette.Accent else palette.Muted) {
                                        work { replace(withContext(Dispatchers.IO) { client.favorite(item) }) }
                                    }
                                    TextButton({
                                        if (!current()) note = ready else {
                                            note = ""; pending = null; selected = item; page = Page.OPEN
                                        }
                                    },Modifier.weight(1f).testTag("cloud-open-$index")
                                        .then(if (workspace) Modifier.heightIn(min = rowHeight) else Modifier),
                                        shape = textShape, enabled = !busy,
                                        contentPadding = PaddingValues(vertical = 4.dp)) {
                                        Column(Modifier.fillMaxWidth()) {
                                            Text(item.title,style = type.bodyMedium,color = palette.Ink,maxLines = 1,overflow = TextOverflow.Ellipsis)
                                            Text(listOf(item.caption,date(item.date)).filter { it.isNotEmpty() }.joinToString(" · "),
                                                style = type.bodySmall,color = palette.Muted,maxLines = 1,overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    ActionIcon(AppIcons.Tune,t("管理布局","Manage layout"),"cloud-options-$index",
                                        enabled = !busy, iconSize = 20.dp) { selected = item; note = ""; page = Page.OPTIONS }
                                }
                            }
                        } else if (page == Page.DEVICES) {
                            Text(t("仅管理社区登录。退出设备不影响交易连接。","Community sessions only. Broker connections stay active."),
                                style = type.bodySmall, color = palette.Muted)
                            devices.forEachIndexed { i, device ->
                                HorizontalDivider(color = palette.Border)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        val platform = when (device.platform) {
                                            "windows" -> "Windows"
                                            "macos" -> "macOS"
                                            "android" -> "Android"
                                            else -> t("旧版设备","Older client")
                                        }
                                        Text(platform + " · " + device.id.takeLast(6),style = type.titleSmall)
                                        Text(date(device.seen),style = type.bodySmall, color = palette.Muted)
                                    }
                                    if (device.current) Text(t("当前设备","This device"),style = type.labelMedium,color = palette.Accent)
                                    else TextButton({
                                        confirm = Review(t("退出设备", "Sign out device"), "…${device.id.takeLast(6)}  ·  " + t("退出该设备的社区登录？","Sign out this community session?"), destructive = true) {
                                            work {
                                                withContext(Dispatchers.IO) { client.revoke(device) }
                                                devices = devices - device
                                            }
                                        }
                                    },Modifier.testTag("cloud-revoke-$i"),enabled = !busy) { Text(t("退出","Sign out")) }
                                }
                            }
                        } else if (page == Page.IMPORT) {
                            Text(t("仅打开可信来源的分享布局。可以预览同步范围，确认后才应用。","Use a trusted code. Review the scope before applying."),
                                style = type.bodySmall,color = palette.Muted)
                            OutlinedTextField(shareInput,{ shareInput = it.trim().take(64) },Modifier.fillMaxWidth().testTag("cloud-code-input"),
                                label = { Text(t("布局分享码","Share code")) },singleLine = true,enabled = !busy)
                            Button({ work {
                                check(current())
                                pending = withContext(Dispatchers.IO) { client.importShared(shareInput) }
                                selected = null; shareInput = ""; page = Page.OPEN
                            } },Modifier.fillMaxWidth().testTag("cloud-preview").dialogButtonSize(),
                                shape = dialogButtonShape, colors = primary, enabled = !busy && shareInput.matches(Regex("[a-zA-Z0-9_-]{32}"))) {
                                Text(t("查看布局","Review layout"))
                            }
                        } else if (page == Page.OPTIONS) {
                            val item = checkNotNull(selected)
                            Text(item.title,style = type.titleMedium)
                            Text(date(item.date),style = type.bodySmall,color = palette.Muted)
                            shareAction(item)
                            val shared = item.code.isNotEmpty()
                            if (shared) {
                                OutlinedTextField(item.code,{},Modifier.fillMaxWidth().testTag("cloud-code"),readOnly = true,
                                    textStyle = type.bodySmall, label = { Text(t("长按复制分享码","Hold to copy share code")) })
                                Text(t("重新保存或恢复版本会使分享码失效。","Saving or restoring invalidates this code."),style = type.bodySmall,color = palette.Muted)
                            }
                            HorizontalDivider(color = palette.Border)
                            @Composable fun action(cn: String, label: String, tag: String, onClick: () -> Unit) {
                                if (workspace) {
                                    val warning = tag == "cloud-delete" || tag == "cloud-overwrite"
                                    val icon = when (tag) {
                                        "cloud-delete" -> AppIcons.Delete
                                        "cloud-copy" -> WorkspaceIcons.copy
                                        "cloud-rename" -> AppIcons.Edit
                                        "cloud-overwrite" -> AppIcons.Sync
                                        else -> AppIcons.History
                                    }
                                    WorkspaceMenuItem({
                                        Text(t(cn,label), style = type.bodyMedium,
                                            color = if (busy) palette.Muted else if (warning) palette.Loss else palette.Ink)
                                    }, onClick, Modifier.testTag(tag).heightIn(min = rowHeight),
                                        leadingIcon = { Icon(icon, null, Modifier.size(18.dp), tint = if (warning && !busy) palette.Loss else palette.Muted) },
                                        enabled = !busy)
                                } else TextButton(onClick,Modifier.fillMaxWidth().testTag(tag),enabled = !busy) {
                                    Text(t(cn,label),Modifier.fillMaxWidth(),color = if (tag == "cloud-delete") MaterialTheme.colorScheme.error else palette.Ink)
                                }
                            }
                            action("开启自动保存并覆盖","Enable autosave and replace","cloud-overwrite") { enable(item) }
                            if (item.history > 0) action("版本历史","Version history","cloud-history") {
                                work { versions = withContext(Dispatchers.IO) { client.history(item) }; page = Page.HISTORY }
                            }
                            action("复制布局","Duplicate","cloud-copy") { title = ""; page = Page.COPY }
                            action("重命名","Rename","cloud-rename") { title = item.title; page = Page.RENAME }
                            action("删除布局","Delete layout","cloud-delete") {
                                confirm = Review(t("删除云端布局", "Delete cloud layout"), item.title + "\n" + t("删除布局和所有历史版本？","Delete layout and its history?"), destructive = true) {
                                    work {
                                        withContext(Dispatchers.IO) { client.delete(item) }
                                        revisions.entries.removeAll { it.value.first == item.title }; persistLinks()
                                        page = Page.LIST; index()
                                    }
                                }
                            }
                        } else if (page == Page.COPY || page == Page.RENAME) {
                            val item = checkNotNull(selected)
                            val rename = page == Page.RENAME
                            OutlinedTextField(title,{ title = it.take(48) },Modifier.fillMaxWidth().testTag("cloud-dest"), singleLine = true,
                                enabled = !busy, label = { Text(t("新名称","New name")) })
                            Button({ work {
                                val name = title.trim()
                                val rev = withContext(Dispatchers.IO) { client.change(item,name,rename) }
                                if (rename) revisions.entries.forEach { entry ->
                                    if (entry.value.first == item.title) entry.setValue(name to if (entry.value.second == item.rev) rev else entry.value.second)
                                }
                                if (rename) persistLinks()
                                filter = ""; onlyStars = false; page = Page.LIST; index()
                            } },Modifier.fillMaxWidth().dialogButtonSize(), shape = dialogButtonShape, colors = primary,
                                enabled = !busy && title.trim() != item.title && title.trim().matches(CloudArchive.name)) {
                                Text(t("确认","Confirm"))
                            }
                        } else if (page == Page.HISTORY) {
                            val item = checkNotNull(selected)
                            Text(item.title,style = type.titleSmall)
                            Text(t("仅恢复云端版本。请重新打开布局后再编辑。","Restore in the cloud. Reopen the layout before editing."),style = type.bodySmall,color = palette.Muted)
                            versions.forEachIndexed { i, version ->
                                TextButton({
                                    confirm = Review(t("恢复此版本", "Restore version"), item.title + "  ·  " + date(version.date) + "\n" + t("恢复这个版本？当前版本将保留，旧分享码失效。","Restore this version? Current copy is retained and sharing stops."), destructive = true) {
                                        work {
                                            withContext(Dispatchers.IO) { client.restore(item,version) }
                                            page = Page.LIST; index()
                                        }
                                    }
                                },Modifier.fillMaxWidth().testTag("cloud-version-$i").dialogButtonSize(false),
                                    shape = textShape, enabled = !busy) {
                                    Text(date(version.date) + " · " + (version.bytes + 1023)/1024 + " KB",Modifier.weight(1f))
                                    Text(t("恢复","Restore"), color = if (workspace && !busy) palette.Loss else LocalContentColor.current)
                                }
                            }
                        } else {
                            val item = selected
                            val opening = page == Page.OPEN
                            if (opening || item != null) Text(if (opening) item?.title ?: t("分享的布局","Shared layout") else title, style = type.titleSmall)
                            else OutlinedTextField(title,{ title = it.take(48) },Modifier.fillMaxWidth().testTag("cloud-title"),
                                enabled = !busy, singleLine = true, label = { Text(t("布局名称","Layout name")) })
                            Text(if (opening && item == null) t("仅加载分享的图表、绘图和指标设置。不会安装对方的脚本库、自选或主题。确认前请保存当前布局。","Apply shared chart, drawings and indicator settings only. No script library, watchlist or theme. Save your layout first.")
                                else if (opening) t("将替换当前图表、绘图、指标、共享视图和全局绘图。","Replace this chart, drawings, indicators, shared views and global drawings.")
                                else t("包含当前标签页、指标、绘图、共享视图和全局绘图。覆盖后旧分享码失效。","Includes this tab, indicators, drawings and shared views. Replacing invalidates old share codes."),
                                style = type.bodySmall,color = palette.Muted)
                            @Composable fun option(label: String, bit: Int, enabled: Boolean, update: (Boolean) -> Unit) {
                                val state = if (opening) ((pending?.flags ?: 0) and bit) != 0 else enabled
                                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp)
                                    .toggleable(state, !opening && !busy, Role.Switch, onValueChange = update),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text(label,Modifier.weight(1f),style = type.bodyMedium)
                                    CompactSwitch(state, null, enabled = !opening && !busy)
                                }
                            }
                            if (!opening) {
                                option(t("自动保存到云端 · 每 30 分钟","Cloud autosave · every 30 min"),0,consent) { consent=it }
                                Text(t("确认后立即上传，后续仅同步变更。","Upload once, then sync changes."),style=type.bodySmall,color=palette.Muted)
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
                                    if (before != after) store.install(incoming.flags,before,after) { runtime.reloadChartWorkspace("theme-v1.json" in after) }
                                    revisions.entries.removeAll { it.value.first == item?.title }
                                    if (item == null) revisions.remove(tab) else revisions[tab] = item.title to item.rev
                                    persistLinks(item?.let { LocalLink(it.title,it.rev,incoming.flags,false) })
                                    if (tabletLayout && item != null) recent.opened(client.sessionId(), item.title)
                                    close()
                                } else {
                                    check(consent)
                                    val epoch=checkNotNull(client.sessionId())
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
                                    val rev = withContext(Dispatchers.IO) { client.save(name,item?.rev.orEmpty(),archive,epoch) { consent && current() } }
                                    revisions.entries.removeAll { it.value.first == name }
                                    revisions[tab] = name to rev
                                    persistLinks(LocalLink(name,rev,flags,true))
                                    withContext(Dispatchers.IO) { store.marks.saved(rev,archive) }
                                    filter = ""; onlyStars = false; page = Page.LIST; note = t("布局已保存。","Layout saved.")
                                    index()
                                }
                            } },Modifier.fillMaxWidth().testTag("cloud-confirm").dialogButtonSize(),
                                shape = dialogButtonShape,
                                colors = if (workspace && !opening && item != null) ButtonDefaults.buttonColors(
                                    containerColor = palette.Loss, contentColor = contentOn(palette.Loss)) else primary,
                                enabled = !busy && (if (opening) pending != null else consent && title.trim().matches(CloudArchive.name))) {
                                Text(if (opening) t("确认应用","Apply layout") else if (item == null) t("开启并上传","Enable and upload") else t("开启并覆盖","Enable and replace"))
                            }
                        }
                    }
                }
            }
        }
    }
    confirm?.let { prompt ->
        ActionDialog(prompt.action, if (prompt.destructive) AppIcons.ErrorOutline else AppIcons.Link,
            prompt.action, { confirm = null }, { confirm = null; prompt.accept() }, danger = prompt.destructive,
            tag = "cloud-accept", cancel = t("取消", "Cancel")) {
            Text(prompt.message)
        }
    }
}
