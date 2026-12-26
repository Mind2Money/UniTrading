package com.unitrading.ui

import androidx.compose.runtime.*
import com.unitrading.app.Sha256
import com.unitrading.app.CommunityShareOptions
import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class SocialPerson(val name:String="",val followers:Int=0,val follows:Int=0,
    val following:Boolean=false,val scripts:Int=0)
@Serializable
internal data class SocialPost(
    val item:String, val author:String, val stamp:Long=0, val following:Boolean=false,
    val title:String="",val access:String="",val allowed:Boolean=false,
    val likes:Int=0,val liked:Boolean=false,val saved:Boolean=false,val replies:Int=0,
    val origin:String="",val board:String="",val amount:Long=0,val ccy:String="USD",val asOf:Long=0,
    val alias:String="",val day:String="",val note:String="",val public:Boolean=true,val rank:Boolean=false,
    val body:String="", val visibility:String="public", val pinned:Boolean=false, val views:Int=0,
    val photos:List<String> = emptyList(),val topics:List<String> = emptyList(),
    val card:CommunityCard=CommunityCard(),val edited:Long=0,val quote:String="",val indicator:ScriptInfo=ScriptInfo(),
    val place:Int=0,val verified:Boolean=false,val fee:Long?=null,
) {
    val notePost get()=item.startsWith('n')
    val script get()=item.startsWith('s')
    val id get()=item.drop(1).toLong()
}
@Serializable internal data class SocialReply(val author:String,val body:String,val stamp:Long,val id:Long=0,
    val parent:Long=0,val target:String="",val likes:Int=0,val liked:Boolean=false,val pinned:Boolean=false,val photo:String="")
@Serializable internal data class SocialReplies(val comments:List<SocialReply>,val more:Boolean=false)
@Serializable internal data class SocialProfile(val name:String="",val nick:String="",val bio:String="",
    val symbols:String="",val style:String="",val avatar:String="",val cover:String="")
@Serializable internal data class SocialMessage(val id:Long,val author:String,val kind:String,val item:String,
    val stamp:Long,val seen:Boolean)
@Serializable internal data class SocialReport(val id:Long,val author:String,val item:String,val reason:String,
    val stamp:Long,val decision:String,val body:String)
@Serializable
internal data class SocialPage(
    val tradeImages:Int=0,val studio:Boolean=false,val hot:List<String> = emptyList(),val stats:CommunityStats=CommunityStats(),
    val phase:Int=0, val limit:Int=30, val admin:Boolean=false,val unread:Int=0,
    val profiles:Map<String,SocialProfile> = emptyMap(), val messages:List<SocialMessage> = emptyList(),
    val reports:List<SocialReport> = emptyList(),val blocked:List<String> = emptyList(),
    val muted:List<String> = emptyList(), val topics:List<String> = emptyList(),
    val me:SocialPerson=SocialPerson(),val profile:SocialPerson=SocialPerson(),
    val people:List<SocialPerson> = emptyList(),val posts:List<SocialPost> = emptyList(),
    val top:List<SocialPost> = emptyList(),val mine:SocialPost?=null,val day:String="",val more:Boolean=false
)
internal data class SocialQuery(val page:String="home",val author:String="",val query:String="",
    val board:String="eval",val only:Boolean=false,val offset:Int=0,val filter:String="all",val symbol:String="",val period:String="",val ago:Int=0)

internal fun shareProvider(env:BrokerEnvironment) = when(env) {
    BrokerEnvironment.RITHMIC_TEST,BrokerEnvironment.RITHMIC_PAPER,BrokerEnvironment.RITHMIC_LIVE -> "Rithmic"
    BrokerEnvironment.LOCAL_DEMO -> "Demo"
    BrokerEnvironment.HYPERPROP -> "Hyperprop"
    else -> "Tradovate"
}
internal fun shareGroup(env:BrokerEnvironment) = when(env) {
    BrokerEnvironment.LOCAL_DEMO->"demo"
    BrokerEnvironment.LIVE,BrokerEnvironment.RITHMIC_LIVE->"live"
    else->"eval"
}

internal data class SocialSnapshot(
    val origin:String,val board:String,val accountKey:String,val ccy:String,
    val day:String,val amount:Long,val asOf:Long
) {
    fun eligible(visible:Boolean)=visible && rankable(origin, ccy, amount)
    fun publish(alias:String,note:String,visible:Boolean,join:Boolean) = buildJsonObject {
        put("op","publish");put("origin",origin);put("board",board);put("key",accountKey)
        put("amount",amount);put("asOf",asOf);put("ccy",ccy);put("day",day)
        put("alias",alias);put("note",note);put("public",visible);put("rank",eligible(visible)&&join)
    }
}

private fun rankable(origin:String, ccy:String, amount:Long)=ccy=="USD" && amount>0 && origin!="Demo"

/** Older installs have no local preference. Preserve a published post without treating forced exclusions as opt-outs. */
internal fun initialShareOptions(saved:CommunityShareOptions?, mine:SocialPost?):CommunityShareOptions {
    if(saved!=null) return saved
    if(mine==null) return CommunityShareOptions(false,false)
    return CommunityShareOptions(mine.public, mine.rank || !mine.public || !rankable(mine.origin,mine.ccy,mine.amount))
}

/** Never infer realized P&L from equity, deposits, current open profit or a missing field. */
internal fun socialSnapshot(env:BrokerEnvironment, child:AccountInfo, data:AccountSnapshot,
                            now:Long,connected:Boolean):SocialSnapshot? {
    if(child.id!=data.accountId || !connected) return null
    val daily=data.dailyPnl
    val local=env==BrokerEnvironment.LOCAL_DEMO
    val amount = if(local) {
        val rows=data.trades.filter { it.closedAtMs / 86_400_000 == now / 86_400_000 }
        if(rows.any { it.netPnlMicros==null }) return null
        rows.sumOf { it.netPnlMicros!! }
    } else daily?.realizedMicros ?: return null
    val stamp=if(local)now else daily?.updatedAtMs ?: return null
    if(stamp<=0 || now-stamp !in -180_000..86_400_000L) return null
    val key=Sha256.digest(("community-child-v1/"+env.name+"/"+child.id).encodeToByteArray()).toHexString()
    return SocialSnapshot(shareProvider(env),shareGroup(env),key,child.currency.uppercase(),daily?.tradingDay.orEmpty(),amount,stamp/1000)
}

internal class CommunityTabState {
    private var current:CommunityFeed?=null
    fun clear(){ current=null }
    fun get(api:CommunityPine,epoch:Long,viewer:String):CommunityFeed =
        current?.takeIf { it.api===api && it.epoch==epoch && it.viewer==viewer }
            ?: CommunityFeed(api,epoch,viewer).also { current=it }
}

internal class CommunityFeed(val api:CommunityPine,val epoch:Long,val viewer:String) {
    private val json=Json {ignoreUnknownKeys=true}
    var page by mutableStateOf(SocialPage(me=SocialPerson(viewer)))
    var unread by mutableIntStateOf(0)
    var hidden by mutableStateOf("")
    var card by mutableStateOf(CommunityCard())
    var renderer by mutableStateOf<ReportRenderer?>(null)
    var reportBookSource:()->ReportBook?={null}
    var reportContext by mutableStateOf<Pair<BrokerPlugin,String>?>(null)
    var tradeReport by mutableStateOf<TradeReport?>(null)
    var disclosure by mutableStateOf(ReportPrivacy())
    var original by mutableStateOf<CommunityCard?>(null)
    var editId by mutableStateOf("")
    var quote by mutableStateOf("")
    var watch by mutableStateOf(emptyList<String>())
    var inline by mutableStateOf(false)
    var openChart:((CommunityCard)->Boolean)?=null
    var pending by mutableStateOf<CommunityCard?>(null)
    var gallery by mutableStateOf(emptyList<String>())
    var draftsLoaded by mutableStateOf(false)
    var hotReplies by mutableStateOf(false)
    var moreReplies by mutableStateOf(false)
    var draft by mutableStateOf("")
    var tags by mutableStateOf("")
    var privacy by mutableStateOf("self")
    var photos by mutableStateOf(listOf<String>())
    var write by mutableStateOf(false)
    var editing by mutableStateOf(false)
    var preferences by mutableStateOf(false)
    var preview by mutableStateOf("")
    var report by mutableStateOf<Pair<String,Long>?>(null)
    var modal by mutableStateOf<SocialPost?>(null)
    var search by mutableStateOf("")
    var messageFilter by mutableStateOf("all")
    var uploading by mutableStateOf(false)
    val scroll = androidx.compose.foundation.lazy.LazyListState()
    val images=SocialImages(api,epoch)
    val modern get()=page.phase>=1
    private var currentRoute by mutableStateOf(SocialQuery())
    var route: SocialQuery
        get() = currentRoute
        set(value) {
            if (value == currentRoute) return
            // Never render posts from a different tab or group as ranked entries while loading.
            loaded=0;restore=null;appendFailed=false
            scroll.requestScrollToItem(0)
            page = page.copy(posts=emptyList(),people=emptyList(),profile=SocialPerson(),
                blocked=emptyList(),reports=emptyList(),messages=emptyList(),more=false,
                top=if (value.board==currentRoute.board) page.top else emptyList())
            currentRoute=value
        }
    var legacy by mutableStateOf(false)
    var loading by mutableStateOf(false)
    var sending by mutableStateOf(false)
    var notice by mutableStateOf("")
    var reload by mutableIntStateOf(0)
    var details by mutableStateOf<SocialPost?>(null)
    var replies by mutableStateOf<List<SocialReply>>(emptyList())
    var sharing by mutableStateOf(false)
    var rules by mutableStateOf(false)
    private data class Bookmark(val query:SocialQuery,val index:Int,val pixels:Int,val count:Int,val input:String)
    private val history=ArrayDeque<Bookmark>()
    private var restore:Bookmark?=null
    private var loaded=0
    var appendFailed by mutableStateOf(false)
    fun go(next:SocialQuery,remember:Boolean=false) {
        if(remember && next!=route) {
            if(history.size>=30)history.removeFirst()
            history.addLast(Bookmark(route,scroll.firstVisibleItemIndex,scroll.firstVisibleItemScrollOffset,loaded,search))
        } else if(!remember) history.clear()
        if(next.page!="search" && next.page!="item")search=""
        route=next
        details=null
    }
    fun back(){
        val saved=history.removeLastOrNull()
        route=saved?.query?:SocialQuery()
        restore=saved
        search=saved?.input.orEmpty()
        details=null
    }
    suspend fun poll() {
        if(!modern || loading || sending || api.session()!=epoch) return
        val count = json.parseToJsonElement(rpc(buildJsonObject { put("op","unread") })).jsonObject
            .getValue("unread").jsonPrimitive.int
        currentCoroutineContext().ensureActive()
        if(!loading && !sending && api.session()==epoch) {
            if(route.page=="inbox" && count!=unread) reload++
            unread=count
        }
    }
    fun upload(scope:CoroutineScope, bytes:ByteArray, done:(String)->Unit) {
        if(uploading || sending)return
        uploading=true
        notice=""
        scope.launch {
            try {
                val id=api.media(epoch,bytes).decodeToString()
                require(id.matches(Regex("[a-f0-9]{32}")))
                if(api.session()==epoch)done(id)
            } catch(e:CancellationException){throw e}
            catch(e:Exception){notice="图片上传失败，请检查图片格式、大小和网络连接"}
            finally{uploading=false}
        }
    }
    fun publish(scope:CoroutineScope,request:JsonObject,rendered:RenderedTrade?,done:()->Unit) {
        val report=tradeReport
        if(report==null) {
            if(editId.isEmpty() && (photos.isNotEmpty() || card.kind!="note")) {
                notice="请从交易历史重新导入复盘图"
                return
            }
            act(scope,request,done)
            return
        }
        if(rendered==null || sending || uploading || api.session()!=epoch)return
        val cardSnapshot=card
        val privacySnapshot=disclosure
        if(page.tradeImages!=1 || !report.book.current(report)) {
            notice="交易记录已变化或服务尚未升级，请重新导入"
            return
        }
        upload(scope,report.packet(rendered)) { id->
            if(tradeReport===report && cardSnapshot==card && privacySnapshot==disclosure && report.book.current(report)) {
                act(scope,JsonObject(request + ("photos" to JsonArray(listOf(JsonPrimitive(id))))),done)
            } else notice="交易历史已变化，请重新确认"
        }
    }
    fun change(scope:CoroutineScope,op:String,fields:JsonObjectBuilder.()->Unit={},success:()->Unit={}) =
        act(scope,buildJsonObject {put("op",op);fields()},success)
    private suspend fun rpc(body:JsonObject)=api.call(epoch,"pine-social",body)
    private fun problem(e:Exception):String = when((e as? PineHttpError)?.status) {
        400->"内容格式有误，请检查文字长度、标签及图片"
        403->"当前账户无权执行此操作"
        401->"请重新登录社区账户"
        404->"社区服务尚未升级，或该内容已撤回"
        409->"此子账户今日已有其他社区账户分享"
        422->"快照与当前交易日不符，请先同步账户"
        429->"操作频繁，请稍后刷新"
        else->"未能确认操作结果，请检查网络并刷新"
    }
    private suspend fun legacyRead(q:SocialQuery):SocialPage {
        val scripts=api.list(epoch).items.map { p-> SocialPost("s"+p.id,p.displayAuthor(viewer),
            title=p.title,access=p.access,allowed=p.allowed) }
        val people=scripts.groupBy { it.author }.map { (name,items)->SocialPerson(name,scripts=items.size) }
        val user=q.author.ifBlank { viewer }
        return SocialPage(me=SocialPerson(viewer),profile=people.find { it.name==user }?:SocialPerson(user),
            posts=scripts.filter { p -> q.filter!="pnl" && when(q.page) {
                "rank","following","saved" -> false
                "profile" -> p.author==user
                "search" -> (p.author+p.title).contains(q.query,true)
                else -> true
            } },people=people.filter {it.name!=viewer&&it.name.contains(q.query,true)})
    }
    val autoPage get()=page.studio && route.page !in setOf("inbox","admin","blocked","fans","rank","item") && route.filter!="people"
    suspend fun read(q:SocialQuery,append:Boolean=false) {
        if(append && (loading || route!=q || !page.more))return
        val old=page
        val bookmark=restore
        val start=if(append)loaded else q.offset
        val wanted=if(append)start+20 else maxOf(loaded,bookmark?.count?:0,q.offset+20)
        appendFailed=false
        loading=true;notice=""
        try {
            suspend fun fetch(at:Int):SocialPage {
            val body=buildJsonObject {
                put("op","read");put("limit",20);put("phase",1);put("page",q.page);put("author",q.author);put("query",q.query)
                put("board",q.board);put("only",q.only);put("offset",at);put("filter",q.filter);put("studio",true)
                if(q.symbol.isNotEmpty())put("symbol",q.symbol)
                if(q.period.isNotEmpty()){put("period",q.period);put("ago",q.ago)}
            }
            return try {
                val result=json.decodeFromString<SocialPage>(rpc(body))
                legacy=false
                result
            } catch(e:PineHttpError) {
                if(e.status!=404 || (q.author.isNotBlank() && !legacy)) throw e
                legacy=true
                legacyRead(q)
            }
            }
            var next=fetch(start)
            var end=start+next.limit
            fun merge(a:SocialPage,b:SocialPage)=b.copy(posts=(a.posts+b.posts).distinctBy { it.item },
                profiles=a.profiles+b.profiles)
            if(append)next=merge(old,next)
            while(next.studio && next.more && end<wanted && next.limit>0) {
                next=merge(next,fetch(end));end+=next.limit
            }
            currentCoroutineContext().ensureActive()
            if(route==q && api.session()==epoch) {
                loaded=end
                page=next
                if(!append)details=details?.let { current -> next.posts.find { it.item==current.item } }
                if(bookmark!=null)scroll.requestScrollToItem(bookmark.index,bookmark.pixels)
                restore=null
                unread=next.unread
            }
        } catch(e:CancellationException){ throw e }
        catch(e:Exception){notice=problem(e);appendFailed=append;if(!append){details=null;page=SocialPage(me=page.me,phase=page.phase)}}
        finally { loading=false }
    }
    fun act(scope:CoroutineScope,body:JsonObject,success:()->Unit={}) {
        if(sending)return
        sending=true;notice=""
        scope.launch {
            try {
                val result=rpc(body)
                currentCoroutineContext().ensureActive()
                if(api.session()!=epoch)return@launch
                val op=body["op"]?.jsonPrimitive?.content
                if(op in listOf("comment","comments","react","pinReply")) {
                    if(body["item"]?.jsonPrimitive?.content==details?.item) {
                        val batch=json.decodeFromString<SocialReplies>(result)
                        moreReplies=batch.more
                        replies=if((body["offset"]?.jsonPrimitive?.int?:0)>0)(replies+batch.comments).distinctBy { it.id } else batch.comments
                    }
                } else require(json.parseToJsonElement(result).jsonObject["ok"]?.jsonPrimitive?.boolean==true)
                success()
                if(op!="comments") reload++
            }catch(e:CancellationException){throw e}
            catch(e:Exception){notice=problem(e)}
            finally{sending=false}
        }
    }
    fun follow(scope:CoroutineScope,author:String,on:Boolean) = act(scope,buildJsonObject {
        put("op","follow");put("author",author);put("on",on)
    })
    fun mark(scope:CoroutineScope,item:String,kind:String,on:Boolean) = act(scope,buildJsonObject {
        put("op",kind);put("item",item);put("on",on)
    })
    fun discussion(scope:CoroutineScope,item:String,op:String="comments",offset:Int=0,
                   fields:JsonObjectBuilder.()->Unit={},done:()->Unit={}) {
        change(scope,op,{
            put("item",item);put("studio",true);put("hot",hotReplies);put("offset",offset);fields()
        },done)
    }
    fun inspect(scope:CoroutineScope,p:SocialPost) {
        if(sending)return
        moreReplies=false
        details=p;replies=emptyList()
        if(page.studio)discussion(scope,p.item) else if(!legacy)act(scope,buildJsonObject { put("op","comments");put("item",p.item) })
        if(modern) scope.launch {
            try { rpc(buildJsonObject { put("op","view");put("item",p.item) }) }
            catch(e:CancellationException){ throw e }
            catch(_:Exception) { /* A view count must not block comments. */ }
        }
    }
}
