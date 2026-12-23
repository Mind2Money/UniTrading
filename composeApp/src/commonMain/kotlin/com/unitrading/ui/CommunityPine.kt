package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
internal data class Listing(val id: Long, val title: String, val mine: Boolean, val access: String, val author: String = "")
@Serializable
internal data class PinePage(val items: List<Listing>, val more: Boolean)
internal class PineHttpError(val status: Int) : Exception()

/** Only the open protocol can transmit source. Protected products require a different delivery path. */
internal class CommunityPine(
    val session: () -> Long?,
    private val exchange: (Long, String, ByteArray) -> ByteArray
) {
    private suspend fun call(epoch: Long, op: String, body: JsonObject) = withContext(Dispatchers.IO) {
        if (epoch != session()) throw PineHttpError(401)
        val bytes = exchange(epoch,op,body.toString().encodeToByteArray())
        if (epoch != session()) throw PineHttpError(401)
        bytes.decodeToString(throwOnInvalidSequence = true)
    }
    suspend fun list(epoch: Long, before: Long = 0): PinePage {
        val page = Json.decodeFromString<PinePage>(call(epoch,"pine-index",buildJsonObject { put("before",before); put("authors",true) }))
        require(page.items.size <= 30 && (!page.more || page.items.isNotEmpty()))
        require(page.items.all { it.id > 0 && (before == 0L || it.id < before) && it.title.length in 1..192 })
        return page.copy(items = page.items.filter { it.access == "open" })
    }
    suspend fun verify(text: String): String = withContext(Dispatchers.Default) {
        require(text.isNotBlank() && text.length <= MAX_PINE_SOURCE_LENGTH && '\u0000' !in text)
        // Do not resolve private libraries into an upload, even if installed locally.
        val title = pineCompileCache.compile(text).title.trim()
        require(title.length in 1..96 && title.none { it.isISOControl() })
        title
    }
    suspend fun publish(epoch: Long, text: String): Listing {
        val name = verify(text)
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
    suspend fun remove(epoch: Long, item: Listing) {
        require(item.mine && item.access == "open")
        require(call(epoch,"pine-delete",buildJsonObject { put("id",item.id) }) == "OK")
    }
}

@Composable
internal fun CommunityPinePanel(api: CommunityPine, scripts: List<SavedPineIndicator>, query: String,
    draft: String, chartFull: Boolean, enabled: Boolean, login: () -> Unit, add: (String) -> Unit) {
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    fun t(cn: String, english: String) = if (en) english else cn
    val scope = rememberCoroutineScope()
    val epoch = api.session()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var entries by remember(epoch) { mutableStateOf(emptyList<Listing>()) }
    var more by remember(epoch) { mutableStateOf(false) }
    var publishing by remember(epoch) { mutableStateOf(false) }
    var text by remember(epoch) { mutableStateOf("") }
    var checked by remember(epoch) { mutableStateOf("") }
    var selected by remember(epoch) { mutableStateOf<Listing?>(null) }
    var deleting by remember(epoch) { mutableStateOf(false) }
    var expired by remember(epoch) { mutableStateOf(false) }
    val ready = enabled && !busy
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
        val page = api.list(id,if (next) entries.last().id else 0)
        entries = if (next) (entries + page.items).distinctBy { it.id } else page.items
        more = page.more && page.items.isNotEmpty()
    }
    fun reset() { status = ""; selected = null; publishing = false; text = ""; checked = ""; deleting = false }
    LaunchedEffect(epoch) { if (epoch != null) load() }
    Column(Modifier.fillMaxSize().testTag("community-pine").padding(vertical=6.dp)) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (status.isNotEmpty()) Text(status,style=MaterialTheme.typography.bodySmall,color=TradingColors.Muted,
            modifier=Modifier.heightIn(max=60.dp).verticalScroll(rememberScrollState()).testTag("pine-status"))
        val item = selected
        if (epoch == null || expired) {
            Text(t("登录社区即可浏览和发布公开指标","Sign in to browse and publish indicators"))
            Button(login, Modifier.testTag("pine-login")) { Text(t("登录社区","Sign in")) }
        } else if (publishing || item != null) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                TextButton({ reset() },enabled=ready) { Text(t("返回","Back")) }
                Text(item?.title ?: checked.ifEmpty { t("发布公开指标","Publish") },maxLines=1,overflow=TextOverflow.Ellipsis,
                    style=MaterialTheme.typography.titleSmall, modifier=Modifier.weight(1f))
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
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
                OutlinedTextField(text,{ if (it.length <= MAX_PINE_SOURCE_LENGTH) { text=it.removePrefix("\uFEFF"); checked=""; status="" }
                    else status=t("源码超过长度上限","Source too long") },
                    Modifier.fillMaxWidth().heightIn(min=110.dp,max=256.dp).testTag("pine-source"),
                    readOnly = !publishing || busy, textStyle=MaterialTheme.typography.bodySmall.copy(fontFamily=FontFamily.Monospace),
                    label={ Text(t("Pine 源码","Pine source")) })
                if (publishing) {
                    Text(t("仅发布你有权分享的独立指标。完整源码将对社区用户公开，撤回无法删除他人已保存的副本。",
                        "Publish only standalone scripts you can share. Members can read and retain the full source, even after removal."),
                        style=MaterialTheme.typography.bodySmall,color=TradingColors.Muted,modifier=Modifier.padding(vertical=8.dp))
                    if (checked.isEmpty()) Button({ val candidate=text; work { checked=api.verify(candidate) } },
                        Modifier.testTag("pine-verify"),enabled=ready && text.isNotBlank()) { Text(t("本地编译检查","Compile locally")) }
                    else Button({
                        val candidate=text
                        work { id ->
                            val published=api.publish(id,candidate)
                            entries=listOf(published)+entries
                            reset()
                            status=t("已发布","Published")
                        }
                    },Modifier.testTag("pine-publish"),enabled=ready) { Text(t("编译通过，确认公开发布","Compiled · Publish source")) }
                } else if (item != null) {
                    if (deleting) Text(t("撤回后其他用户无法再下载。已保存的副本不受影响。","Removal stops new downloads only."))
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        if (!deleting) Button({ if (api.session()==epoch) add(text) },
                            Modifier.testTag("pine-use"),enabled=ready && !chartFull) { Text(t("添加到图表","Add to chart")) }
                        else TextButton({ deleting=false }) { Text(t("取消","Cancel")) }
                        if (item.mine) TextButton({
                            if (!deleting) deleting=true else work { id ->
                                api.remove(id,item); entries=entries-item; reset()
                            }
                        },enabled=ready) { Text(if (deleting) t("确认撤回","Confirm") else t("撤回","Remove")) }
                    }
                }
            }
        } else {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Button({ publishing=true; text=draft; status="" },Modifier.testTag("pine-upload"),enabled=ready) {
                    Text(t("发布指标","Publish"))
                }
                Spacer(Modifier.weight(1f))
                TextButton({ load() },enabled=ready) { Text(t("刷新","Refresh")) }
            }
            val shown = entries.filter { it.title.contains(query.trim(),ignoreCase=true) }
            LazyColumn(Modifier.fillMaxSize()) {
                if (shown.isEmpty() && !busy) item { Text(t("暂无匹配的公开指标","No matching indicators"),color=TradingColors.Muted) }
                items(shown,key={it.id}) { entry ->
                    TextButton({ work { id -> text=api.source(id,entry); selected=entry } },
                        Modifier.fillMaxWidth().testTag("pine-entry-${entry.id}"),enabled=ready) {
                        Text(entry.title, Modifier.weight(1f), maxLines=2,overflow=TextOverflow.Ellipsis)
                        val author = entry.author.ifBlank {
                            if (entry.mine) LocalCommunity.current?.authorName?.invoke().orEmpty() else ""
                        }
                        Text(if(entry.mine) t("我的","Mine") else t("开源","Open"), style=MaterialTheme.typography.labelSmall)
                        if (author.isNotBlank()) Text(author, Modifier.padding(start = 10.dp).widthIn(max = 128.dp)
                            .testTag("pine-author-${entry.id}"), color = TradingColors.Muted,
                            style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    HorizontalDivider(color=TradingColors.Border)
                }
                if (more) item { TextButton({ load(true) },enabled=ready) { Text(t("加载更多","Load more")) } }
            }
        }
    }
}
