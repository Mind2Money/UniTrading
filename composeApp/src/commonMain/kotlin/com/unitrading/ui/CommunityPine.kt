package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.app.SavedPineIndicator
import com.unitrading.app.UiLanguage
import com.unitrading.chart.pine.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class Listing(val id: Long, val title: String, val mine: Boolean, val access: String, val author: String = "", val allowed: Boolean = false)
@Serializable
internal data class PinePage(val items: List<Listing>, val more: Boolean)
@Serializable
internal data class PineMember(val username: String, val expires: Long, val active: Boolean)
@Serializable
internal data class PineMembers(val members: List<PineMember>)
internal class PineHttpError(val status: Int) : Exception()

/** Only the open protocol can transmit source. Protected products require a different delivery path. */
internal class CommunityPine(
    val session: () -> Long?,
    private val exchange: suspend (Long, String, ByteArray) -> ByteArray
) {
    var protection: PineLicenses? = null
        internal set
    internal suspend fun media(epoch: Long, body: ByteArray) = withContext(Dispatchers.IO) {
        if (epoch != session()) throw PineHttpError(401)
        val bytes = exchange(epoch,"pine-media",body)
        if (epoch != session()) throw PineHttpError(401)
        bytes
    }
    internal suspend fun call(epoch: Long, op: String, body: JsonObject) = withContext(Dispatchers.IO) {
        if (epoch != session()) throw PineHttpError(401)
        val bytes = exchange(epoch,op,body.toString().encodeToByteArray())
        if (epoch != session()) throw PineHttpError(401)
        bytes.decodeToString(throwOnInvalidSequence = true)
    }
    suspend fun list(epoch: Long, before: Long = 0, exact:Long?=null): PinePage {
        val page = Json.decodeFromString<PinePage>(call(epoch,"pine-index",buildJsonObject { put("before",before); if(exact!=null)put("id",exact); put("authors",true); put("protocol",2) }))
        require(page.items.size <= 30 && (!page.more || page.items.isNotEmpty()))
        require(page.items.all { it.id > 0 && (before == 0L || it.id < before) && it.title.length in 1..192 })
        return page.copy(items = page.items.filter { it.access == "open" || protection != null && it.access in setOf("protected","invite") })
    }
    suspend fun verify(text: String): String = withContext(Dispatchers.Default) {
        require(!text.startsWith(LICENSED_PINE) && text.isNotBlank() && text.length <= MAX_PINE_SOURCE_LENGTH && '\u0000' !in text)
        // Do not resolve private libraries into an upload, even if installed locally.
        val title = pineCompileCache.compile(text).title.trim()
        require(title.length in 1..96 && title.none { it.isISOControl() })
        title
    }
    suspend fun publish(epoch: Long, text: String, access: String = "open"): Listing {
        val name = verify(text)
        if (access != "open") {
            require(access == "protected" || access == "invite")
            val program = withContext(Dispatchers.Default) {
                requireNotNull(protection).encode(pineCompileCache.compile(text))
            }
            return Json.decodeFromString<Listing>(call(epoch,"pine-seal",buildJsonObject {
                put("access",access); put("title",name); put("program",program); put("engine",1)
            })).also { require(it.id > 0 && it.mine && it.title == name && it.access == access) }
        }
        val result = call(epoch,"pine-publish",buildJsonObject {
            put("access","open"); put("title",name); put("source",text)
        })
        return Json.decodeFromString<Listing>(result).also {
            require(it.id > 0 && it.mine && it.title == name && it.access == "open")
        }
    }
    suspend fun source(epoch: Long, item: Listing): String {
        require(item.access == "open")
        val text = call(epoch,"pine-get",buildJsonObject { put("id",item.id) })
        require(verify(text) == item.title)
        return text
    }
    suspend fun reference(epoch: Long, item: Listing): String {
        require(item.access == "protected" || item.access == "invite")
        if (epoch != session()) throw PineHttpError(401)
        val script = requireNotNull(protection).resolve(item.id)
        if (epoch != session()) throw PineHttpError(401)
        require(script.title.trim() == item.title)
        return LICENSED_PINE + item.id
    }
    suspend fun members(epoch: Long, item: Listing): List<PineMember> {
        require(item.mine && item.access == "invite")
        return Json.decodeFromString<PineMembers>(call(epoch,"pine-members",buildJsonObject { put("id",item.id) })).members
    }
    suspend fun change(epoch: Long, item: Listing, user: String, days: Int?) {
        require(item.mine && item.access == "invite" && (days == null || days in 0..3650))
        require(call(epoch, if (days == null) "pine-revoke" else "pine-grant", buildJsonObject {
            put("id",item.id); put("username",user.trim())
            if (days != null) put("days",days)
        }) == "OK")
    }
    suspend fun remove(epoch: Long, item: Listing) {
        require(item.mine)
        require(call(epoch,"pine-delete",buildJsonObject { put("id",item.id) }) == "OK")
        protection?.invalidate(item.id)
    }
}

@Composable
private fun PineRemoval(confirm: Boolean, enabled: Boolean, label: String, click: () -> Unit) {
    if (!workspaceDialogs) TextButton(click, enabled = enabled) { Text(label) }
    else if (confirm) DialogActionButton(click, enabled = enabled, danger = true) { Text(label) }
    else TextButton(click, Modifier.dialogButtonSize(false), enabled = enabled,
        colors = ButtonDefaults.textButtonColors(contentColor = TradingColors.Loss)) { Text(label) }
}

@Composable
internal fun CommunityPinePanel(api: CommunityPine, scripts: List<SavedPineIndicator>, query: String,
    draft: String, chartFull: Boolean, enabled: Boolean, login: () -> Unit, onQuery: (String) -> Unit = {},
    publishOnOpen: Boolean = false, add: (String) -> Unit) {
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    fun t(cn: String, english: String) = if (en) english else cn
    val scope = rememberCoroutineScope()
    val epoch = api.session()
    fun accessLabel(mode: String) = when (mode) {
        "open" -> t("免费公开","Open")
        "protected" -> t("加密源码","Protected")
        else -> t("邀请制","Invite only")
    }
    var access by remember(epoch) { mutableStateOf("") }
    var mineOnly by remember(epoch) { mutableStateOf(false) }
    var mode by remember(epoch) { mutableStateOf("") }
    var members by remember(epoch) { mutableStateOf(emptyList<PineMember>()) }
    var username by remember(epoch) { mutableStateOf("") }
    var days by remember(epoch) { mutableStateOf("30") }
    var revoke by remember(epoch) { mutableStateOf("") }
    var busy by remember(epoch) { mutableStateOf(false) }
    var status by remember(epoch) { mutableStateOf("") }
    var entries by remember(epoch) { mutableStateOf(emptyList<Listing>()) }
    var more by remember(epoch) { mutableStateOf(false) }
    var publishing by remember(epoch) { mutableStateOf(publishOnOpen) }
    var text by remember(epoch) { mutableStateOf("") }
    var checked by remember(epoch) { mutableStateOf("") }
    var selected by remember(epoch) { mutableStateOf<Listing?>(null) }
    var deleting by remember(epoch) { mutableStateOf(false) }
    var expired by remember(epoch) { mutableStateOf(false) }
    val ready = enabled && !busy
    val tablet = LocalTabletWorkspace.current
    val detailedReview = desktopReview || tablet
    fun work(task: suspend (Long) -> Unit) {
        if (!ready || epoch == null) return
        busy = true
        status = ""
        scope.launch {
            try { task(epoch) }
            catch (cancel: CancellationException) { throw cancel }
            catch (e: PineException) { status = e.message ?: t("本地编译失败","Local compilation failed") }
            catch (e: PineHttpError) {
                status = when (e.status) {
                    401 -> { expired = true; t("请重新登录社区","Sign in again") }
                    403 -> t("没有使用或管理此指标的权限","Permission denied")
                    413 -> t("超出指标或授权名单容量限制","Script or member limit exceeded")
                    422 -> t("社区账号不存在或已停用","Unknown or disabled account")
                    503 -> t("服务端尚未配置指标密钥","Server keys unavailable")
                    409 -> t("你已发布同名指标，请先撤回或修改名称","You already published this name")
                    404 -> t("指标已撤回，或社区服务尚未升级","Removed or server upgrade needed")
                    429 -> t("请求较多，请稍后再试","Try again later")
                    else -> t("操作未完成，请检查社区服务和脚本格式","Check the community service and script format")
                }
            }
            catch (_: IllegalArgumentException) { status = t("请检查脚本、指标名称和长度","Check source, title and length") }
            catch (_: Exception) { status = t("操作未完成，请检查连接后刷新","Check connection and refresh") }
            finally { busy = false }
        }
    }
    fun load(next: Boolean = false) = work { id ->
        val exact=query.takeIf { it.startsWith("UT:s") }?.drop(4)?.toLongOrNull()
        val page = api.list(id,if (next) entries.last().id else 0,exact)
        entries = if (next) (entries + page.items).distinctBy { it.id } else page.items
        more = page.more && page.items.isNotEmpty()
        if(!next && exact!=null)page.items.singleOrNull { it.id==exact }?.let { entry ->
            text=if(entry.access=="open") api.source(id,entry) else ""
            members=if(entry.mine && entry.access=="invite") api.members(id,entry) else emptyList()
            selected=entry
        }
    }
    fun reset() {
        mode = ""; members = emptyList(); username = ""; days = "30"; revoke = ""
        status = ""; selected = null; publishing = false; text = ""; checked = ""; deleting = false }
    LaunchedEffect(epoch,query.startsWith("UT:s")) { if (epoch != null) load() }
    Column(Modifier.fillMaxSize().testTag("community-pine").padding(vertical=6.dp)) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (status.isNotEmpty()) Text(status,style=MaterialTheme.typography.bodySmall,color=TradingColors.Muted,
            modifier=Modifier.heightIn(max=60.dp).verticalScroll(rememberScrollState()).testTag("pine-status"))
        val item = selected
        if (epoch == null || expired) {
            Text(t("登录社区即可浏览和发布指标","Sign in to browse and publish indicators"))
            Button(login, Modifier.testTag("pine-login")) { Text(t("登录社区","Sign in")) }
        } else if (publishing || item != null) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                TextButton({ reset() },enabled=ready) { Text(t("返回","Back")) }
                Text(if (item != null) t("指标详情", "Indicator details") else checked.ifEmpty { t("发布指标","Publish") },maxLines=2,overflow=TextOverflow.Ellipsis,
                    style=MaterialTheme.typography.titleSmall, modifier=Modifier.weight(1f))
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                if (item != null) {
                    Text(item.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        AccessBadge(item.access, accessLabel(item.access))
                        Text(item.displayAuthor(LocalCommunity.current?.authorName?.invoke().orEmpty()),
                            Modifier.weight(1f), textAlign = TextAlign.End, color = TradingColors.Muted)
                    }
                }
                if (publishing && checked.isEmpty() && scripts.isNotEmpty()) {
                    Text(t("选择已保存的 Pine，或在下方粘贴源码","Choose a saved script or paste below"),style=MaterialTheme.typography.bodySmall)
                    LazyColumn(Modifier.heightIn(max=116.dp)) {
                        items(scripts,key={it.id}) { script ->
                            TextButton({ text = script.source; status = "" },enabled=ready) {
                                Text(script.title,maxLines=1,overflow=TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                val short = tablet && WindowInsets.ime.getBottom(LocalDensity.current) > 0
                if (publishing || item?.access == "open") OutlinedTextField(text,{ if (it.length <= MAX_PINE_SOURCE_LENGTH) { text=it.removePrefix("\uFEFF"); checked=""; mode=""; status="" }
                    else status=t("源码超过长度上限","Source too long") },
                    Modifier.fillMaxWidth().heightIn(min = if (short) 88.dp else 110.dp, max = if (short) 140.dp else 256.dp).testTag("pine-source"),
                    readOnly = !publishing || busy, textStyle = (if (tablet) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall)
                        .copy(fontFamily = FontFamily.Monospace),
                    label={ Text(t("Pine 源码","Pine source")) })
                if (publishing) {
                    if (checked.isNotEmpty()) {
                        Text(t("本地编译通过 · 发布方式","Compiled locally · Access"), style=MaterialTheme.typography.labelLarge,
                            modifier=Modifier.padding(top=10.dp))
                        if (detailedReview) {
                            val author = LocalCommunity.current?.authorName?.invoke().orEmpty()
                            if (author.isNotBlank()) Text(t("作者  ","Author  ") + author, color = TradingColors.Muted)
                            val modes = if (api.protection != null) listOf("open","protected","invite") else listOf("open")
                            modes.forEach { choice ->
                                Surface(selected = mode == choice, onClick = { mode = choice }, enabled = ready,
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).testTag("pine-mode-$choice"),
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (mode == choice) TradingColors.Selection else TradingColors.Surface,
                                    border = androidx.compose.foundation.BorderStroke(1.dp, if (mode == choice) TradingColors.Accent else TradingColors.Border)) {
                                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                        RadioButton(mode == choice, null, enabled = ready)
                                        Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                            Text(accessLabel(choice), style = MaterialTheme.typography.titleSmall)
                                            Text(when (choice) {
                                                "open" -> t("所有成员可查看并保存源码。","Members can read and save the source.")
                                                "protected" -> t("所有成员可使用，不提供源码。","Members can use it without source access.")
                                                else -> t("仅限授权账户使用，可设置有效期。","Authorized accounts only, with optional expiry.")
                                            }, style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
                                        }
                                    }
                                }
                            }
                        } else {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                            val modes = if (api.protection != null) listOf("open","protected","invite") else listOf("open")
                            for (choice in modes) {
                                FilterChip(selected=mode == choice, onClick={ mode=choice }, enabled=ready,
                                    label={ Text(accessLabel(choice),style=MaterialTheme.typography.labelMedium) },
                                    modifier=Modifier.testTag("pine-mode-$choice"))
                            }
                        }
                        }
                    }
                    val note = when (mode) {
                        "open" -> t("完整源码对社区公开。撤回后他人已保存的副本仍可使用。","Everyone can read and keep a copy of your source.")
                        "protected" -> t("社区成员均可使用，不提供源码。服务端接收编译结果并加密。","Any member can run it. The server encrypts the compiled program.")
                        "invite" -> t("仅授权用户可运行。发布后在指标详情管理名单。服务端加密编译结果。","Manage users after publishing. Only invited users can run this protected script.")
                        else -> t("仅发布有权分享的独立指标。编译通过后请选择发布方式。","Compile your standalone script, then choose who can use it.")
                    }
                    if (detailedReview && checked.isNotEmpty()) ReviewNote(note, if (mode == "open") TradingColors.Caution else TradingColors.Accent)
                    else Text(note,style=MaterialTheme.typography.bodySmall,color=TradingColors.Muted,
                        modifier=Modifier.padding(vertical=8.dp))
                    if (checked.isEmpty()) Button({ val candidate=text; work { checked=api.verify(candidate) } },
                        Modifier.testTag("pine-verify"),enabled=ready && text.isNotBlank()) { Text(t("本地编译检查","Compile locally")) }
                    else Button({
                        val candidate=text
                        work { id ->
                            val published=api.publish(id,candidate,mode)
                            entries=listOf(published)+entries
                            reset()
                            if (published.access == "invite") selected=published
                            status=t("已发布","Published")
                        }
                    }, Modifier.testTag("pine-publish").dialogButtonSize(),
                        shape = if (workspaceDialogs) dialogButtonShape else RoundedCornerShape(8.dp),
                        colors = if (workspaceDialogs) brandButtonColors() else ButtonDefaults.buttonColors(),
                        enabled=ready && mode.isNotEmpty()) {
                        Text(when {
                            mode == "open" -> t("确认公开源码","Publish source")
                            detailedReview && mode == "protected" -> t("确认加密发布","Publish protected")
                            detailedReview && mode == "invite" -> t("确认邀请制发布","Publish invite-only")
                            else -> t("确认发布","Publish")
                        })
                    }
                } else if (item != null) {
                    if (item.access != "open") {
                        Text(if (item.allowed || item.mine || item.access == "protected")
                            t("仅供本地运行，无法查看源码。断网后可用至当前许可到期，最长 15 分钟。","Run locally without source. Offline until the current license expires, up to 15 minutes.")
                        else t("尚未获得授权，请联系作者添加你的社区账号。","Ask the author to grant your community account access."),
                            style=MaterialTheme.typography.bodySmall,color=TradingColors.Muted,
                            modifier=Modifier.padding(vertical=8.dp))
                    }
                    if (deleting) Text(if (item.access == "open") t("已保存的源码副本不受影响。","Existing copies remain.")
                        else t("撤回会删除授权名单。已有许可最长 15 分钟后失效。","Grants will be deleted. Existing licenses expire within 15 minutes."))
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        if (!deleting) Button({
                            work { id ->
                                val program=if(item.access=="open")text else api.reference(id,item)
                                if(api.session()==id){
                                    add(program)
                                    // Optional aggregate. Older servers ignore it and it never gates local use.
                                    try { api.call(id,"pine-social",buildJsonObject{put("op","used");put("item","s"+item.id)}) }
                                    catch(e:CancellationException){throw e}
                                    catch(_:Exception){}
                                }
                            }
                        },
                            Modifier.testTag("pine-use"),shape = RoundedCornerShape(8.dp),enabled=ready && !chartFull && (item.access != "invite" || item.mine || item.allowed)) { Text(t("添加到图表","Add to chart")) }
                        else if (workspaceDialogs) {
                            DialogCancelButton({ deleting=false }) { Text(t("取消","Cancel")) }
                            Spacer(Modifier.width(10.dp))
                        } else TextButton({ deleting=false }) { Text(t("取消","Cancel")) }
                        if (item.mine) PineRemoval(deleting, ready, if (deleting) t("确认撤回","Confirm") else t("撤回","Remove")) {
                            if (!deleting) deleting=true else work { id ->
                                api.remove(id,item); entries=entries-item; reset()
                            }
                        }
                    }
                    if (item.access == "invite" && item.mine && !deleting) {
                        HorizontalDivider(Modifier.padding(vertical=10.dp),color=TradingColors.Border)
                        Text(t("管理授权","Manage access"),style=MaterialTheme.typography.titleSmall)
                        Text(t("重新授权从今天起算。填 0 表示长期有效，撤销最长 15 分钟生效。","Grant from today. 0 = no expiry. Revocation takes up to 15 minutes."),
                            style=MaterialTheme.typography.bodySmall,color=TradingColors.Muted)
                        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(username,{ username=it.take(32) },Modifier.weight(2f).testTag("pine-username"),
                                singleLine=true,enabled=ready,label={ Text(t("社区账号","Username")) })
                            OutlinedTextField(days,{ days=it.filter { c -> c in '0'..'9' }.take(4) },
                                Modifier.weight(1f).testTag("pine-days"),singleLine=true,enabled=ready,label={ Text(t("天数","Days")) })
                        }
                        Button({ work { id ->
                            api.change(id,item,username,days.toInt())
                            username=""; revoke=""; members=api.members(id,item)
                            status=t("授权已更新","Access updated")
                        } }, Modifier.testTag("pine-grant").dialogButtonSize(), shape = dialogButtonShape,
                            colors = if (workspaceDialogs) brandButtonColors() else ButtonDefaults.buttonColors(),
                            enabled=ready && username.isNotBlank() && (days.toIntOrNull() ?: -1) in 0..3650) {
                            Text(t("添加或更新授权","Grant or update"))
                        }
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max=240.dp)) {
                            items(members,key={it.username}) { member ->
                                Row(verticalAlignment=Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(member.username,style=MaterialTheme.typography.bodyMedium)
                                        val expiry = when {
                                            !member.active -> t("已到期","Expired")
                                            member.expires == 0L -> t("长期有效","No expiry")
                                            else -> kotlin.time.Instant.fromEpochSeconds(member.expires).toString().replace("T"," ").removeSuffix("Z")+" UTC"
                                        }
                                        Text(expiry,style=MaterialTheme.typography.bodySmall,color=TradingColors.Muted)
                                    }
                                    TextButton({ username=member.username; revoke="" },enabled=ready) { Text(t("修改","Edit")) }
                                    val confirming = revoke == member.username
                                    PineRemoval(confirming, ready, if (confirming) t("确认撤销","Confirm") else t("撤销","Revoke")) {
                                        if (revoke != member.username) revoke=member.username
                                        else work { id ->
                                            api.change(id,item,member.username,null)
                                            revoke=""; members=members-member
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            val own = LocalCommunity.current?.authorName?.invoke().orEmpty()
            val shown = remember(entries, query, access, mineOnly, own) {
                entries.filter { it.matchesCatalog(query, access, mineOnly, own) }
            }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val compact = maxWidth < 510.dp
                val tiny = maxHeight < 220.dp
                val tools: @Composable () -> Unit = {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            PanelSearch(query, t("搜索指标或作者","Name or author"), "indicator-search", onQuery)
                        }
                        IconButton({ load() }, Modifier.testTag("pine-refresh"), enabled = ready) {
                            Icon(AppIcons.Sync, t("刷新","Refresh"), tint = TradingColors.Accent)
                        }
                        Button({
                            publishing = true
                            text = draft.takeUnless { it.startsWith(LICENSED_PINE) }.orEmpty()
                            status = ""
                        }, Modifier.testTag("pine-upload"), enabled = ready, shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp)) {
                            if (!compact) Icon(SettingsGlyph.upload, null, Modifier.padding(end = 6.dp).size(17.dp))
                            Text(if (compact) t("发布","Publish") else t("发布指标","Publish"))
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            var menu by remember { mutableStateOf(false) }
                            TextButton({ menu = true }, Modifier.testTag("pine-type-filter"), contentPadding = PaddingValues(5.dp)) {
                                Text(if (access.isEmpty()) t("全部类型","All types") else accessLabel(access))
                                Icon(AppIcons.ExpandMore, null, Modifier.size(16.dp))
                            }
                            WorkspaceDropdown(menu, { menu = false }) {
                                for (option in listOf("", "open", "protected", "invite")) WorkspaceMenuItem(
                                    text = { Text(if (option.isEmpty()) t("全部类型","All types") else accessLabel(option)) },
                                    checked = access == option, modifier = Modifier.testTag("pine-filter-$option"), onClick = { access = option; menu = false })
                            }
                        }
                        Box {
                            var menu by remember { mutableStateOf(false) }
                            TextButton({ menu = true }, Modifier.testTag("pine-author-filter"), contentPadding = PaddingValues(5.dp)) {
                                Text(if (mineOnly) t("仅看我的","Mine") else t("全部作者","All authors"))
                                Icon(AppIcons.ExpandMore, null, Modifier.size(16.dp))
                            }
                            WorkspaceDropdown(menu, { menu = false }) {
                                for (mine in listOf(false, true)) WorkspaceMenuItem(
                                    text = { Text(if (mine) t("仅看我的","Mine") else t("全部作者","All authors")) },
                                    checked = mineOnly == mine, onClick = { mineOnly = mine; menu = false })
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        Text(if (more) t("已加载 ${shown.size} 项","${shown.size} loaded") else t("${shown.size} 个指标","${shown.size} results"),
                            style = MaterialTheme.typography.labelSmall, color = TradingColors.Muted)
                    }
                    if (!compact) Row(Modifier.fillMaxWidth().background(TradingColors.Raised, RoundedCornerShape(7.dp))
                        .padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(t("指标名称","Indicator"), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                        Text(t("发布方式","Access"), Modifier.width(122.dp), style = MaterialTheme.typography.labelMedium)
                        Text(t("作者","Author"), Modifier.width(104.dp), textAlign = TextAlign.End, style = MaterialTheme.typography.labelMedium)
                    }
                }
                Column {
                    if (!tiny) tools()
                    LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("pine-results")) {
                        if (tiny) item { tools() }
                        if (shown.isEmpty() && !busy) item {
                            Text(if (more) t("已加载的指标中没有匹配项","No matches in loaded items")
                                else t("暂无匹配的指标","No matching indicators"), color = TradingColors.Muted)
                        }
                        items(shown, key = { it.id }) { entry ->
                            val author = entry.displayAuthor(own).ifBlank { "—" }
                            val name: @Composable (Modifier) -> Unit = { m ->
                                Text(entry.title, m, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    fontWeight = FontWeight.SemiBold, color = TradingColors.Ink, style = MaterialTheme.typography.bodyMedium)
                            }
                            val byline: @Composable (Modifier) -> Unit = { m ->
                                Text(author, m.testTag("pine-author-${entry.id}"), color = TradingColors.Muted,
                                    textAlign = TextAlign.End, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(7.dp))
                                .testTag("pine-entry-${entry.id}").clickable(enabled = ready) {
                                    work { id ->
                                        text = if (entry.access == "open") api.source(id, entry) else ""
                                        members = if (entry.mine && entry.access == "invite") api.members(id, entry) else emptyList()
                                        selected = entry
                                    }
                                }.padding(horizontal = if (compact) 3.dp else 10.dp, vertical = 12.dp)) {
                                if (compact) name(Modifier.padding(bottom = 6.dp))
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    if (!compact) name(Modifier.weight(1f).padding(end = 12.dp))
                                    Box(if (compact) Modifier else Modifier.width(122.dp)) {
                                        AccessBadge(entry.access, accessLabel(entry.access))
                                    }
                                    byline(if (compact) Modifier.weight(1f) else Modifier.width(104.dp))
                                }
                            }
                            HorizontalDivider(color = TradingColors.Border)
                        }
                        if (more) item {
                            TextButton({ load(true) }, enabled = ready, modifier = Modifier.fillMaxWidth()) { Text(t("加载更多","Load more")) }
                        }
                    }
                }
            }
        }
    }
}

internal fun Listing.displayAuthor(own: String) = author.ifBlank { if (mine) own else "" }

internal fun Listing.matchesCatalog(query: String, filter: String, mineOnly: Boolean, own: String): Boolean {
    val key = query.trim()
    if(key.startsWith("UT:s"))return key=="UT:s"+id
    return (!mineOnly || mine) && (filter.isEmpty() || filter == access) &&
        (title.contains(key, ignoreCase = true) || displayAuthor(own).contains(key, ignoreCase = true))
}

@Composable
private fun AccessBadge(mode: String, label: String) {
    val dark = TradingColors.Surface.luminance() < .4f
    val (icon, color) = when (mode) {
        "open" -> SettingsGlyph.world to if (dark) Color(0xff7cdec6) else Color(0xff116751)
        "protected" -> SettingsGlyph.access to TradingColors.Accent
        else -> SettingsGlyph.key to if (dark) Color(0xffc5a2ff) else Color(0xff7044a2)
    }
    Row(Modifier.background(color.copy(alpha = .10f), RoundedCornerShape(6.dp)).padding(7.dp, 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Icon(icon, null, Modifier.size(15.dp), tint = color)
        Text(label, style = MaterialTheme.typography.labelMedium, color = color)
    }
}
