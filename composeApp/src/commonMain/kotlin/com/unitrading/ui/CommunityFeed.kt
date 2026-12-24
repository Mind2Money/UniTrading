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
    val place:Int=0,val verified:Boolean=false,val fee:Long?=null,
) {
    val script get()=item.startsWith('s')
    val id get()=item.drop(1).toLong()
}
@Serializable internal data class SocialReply(val author:String,val body:String,val stamp:Long)
@Serializable internal data class SocialReplies(val comments:List<SocialReply>)
@Serializable
internal data class SocialPage(
    val me:SocialPerson=SocialPerson(),val profile:SocialPerson=SocialPerson(),
    val people:List<SocialPerson> = emptyList(),val posts:List<SocialPost> = emptyList(),
    val top:List<SocialPost> = emptyList(),val mine:SocialPost?=null,val day:String="",val more:Boolean=false
)
internal data class SocialQuery(val page:String="home",val author:String="",val query:String="",
    val board:String="eval",val only:Boolean=false,val offset:Int=0,val filter:String="all")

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
    if(mine==null) return CommunityShareOptions()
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

internal class CommunityFeed(val api:CommunityPine,val epoch:Long,val viewer:String) {
    private val json=Json {ignoreUnknownKeys=true}
    var page by mutableStateOf(SocialPage(me=SocialPerson(viewer)))
    private var currentRoute by mutableStateOf(SocialQuery())
    var route: SocialQuery
        get() = currentRoute
        set(value) {
            if (value == currentRoute) return
            // Never render posts from a different tab or group as ranked entries while loading.
            page = SocialPage(me=page.me, mine=page.mine, day=page.day,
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
    private val history=ArrayDeque<SocialQuery>()
    fun go(next:SocialQuery,remember:Boolean=false) {
        if(remember)history.addLast(route) else history.clear()
        route=next
        details=null
    }
    fun back(){route=history.removeLastOrNull()?:SocialQuery()}
    private suspend fun rpc(body:JsonObject)=api.call(epoch,"pine-social",body)
    private fun problem(e:Exception):String = when((e as? PineHttpError)?.status) {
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
    suspend fun read(q:SocialQuery) {
        loading=true;notice=""
        try {
            val body=buildJsonObject {
                put("op","read");put("page",q.page);put("author",q.author);put("query",q.query)
                put("board",q.board);put("only",q.only);put("offset",q.offset);put("filter",q.filter)
            }
            val next=try {
                val result=json.decodeFromString<SocialPage>(rpc(body))
                legacy=false
                result
            } catch(e:PineHttpError) {
                if(e.status!=404 || (q.author.isNotBlank() && !legacy)) throw e
                legacy=true
                legacyRead(q)
            }
            currentCoroutineContext().ensureActive()
            if(route==q && api.session()==epoch) page=next
        } catch(e:CancellationException){ throw e }
        catch(e:Exception){notice=problem(e);page=SocialPage(me=page.me)}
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
                if(op=="comment"||op=="comments") {
                    if(body["item"]?.jsonPrimitive?.content==details?.item)
                        replies=json.decodeFromString<SocialReplies>(result).comments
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
    fun inspect(scope:CoroutineScope,p:SocialPost) {
        details=p;replies=emptyList()
        if(!legacy)act(scope,buildJsonObject { put("op","comments");put("item",p.item) })
    }
}
