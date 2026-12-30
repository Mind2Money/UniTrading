package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.time.Clock
import kotlin.time.Instant

private val channels=listOf("home","following","scripts","rank")
internal fun channel(id:String)=when(id) {
    "following"->"关注";"rank"->"盈利日榜";"scripts"->"脚本库";"profile"->"个人主页";"search"->"搜索结果";"saved"->"我的收藏";else->"发现"
}
private fun groupLabel(g:String)=when(g) {"live"->"实盘";"demo"->"本地模拟";else->"模拟考核"}
internal fun moment(t:Long)=if(t<=0)"" else Instant.fromEpochSeconds(t).toString().take(16).replace("T"," ")+" UTC"
private fun accessLabel(mode:String)=when(mode){"open"->"开放源码";"invite"->"仅限邀请";else->"受保护"}
private fun cash(value:Long,ccy:String)=(if(value>0)"+" else if(value<0)"−" else "")+
    (if(ccy=="USD")"$" else "$ccy ")+money(kotlin.math.abs(value))

internal enum class FeedAction { NORMAL, SECONDARY, WARNING, DESTRUCTIVE }

@Composable
internal fun FeedButton(name:String,icon:ImageVector?=null,primary:Boolean=false,soft:Boolean=false,
                       enabled:Boolean=true,tag:String="",action:FeedAction=FeedAction.NORMAL,click:()->Unit) {
    val c=TradingColors
    if (workspaceDialogs && (primary || action != FeedAction.NORMAL)) {
        val modifier = if (tag.isEmpty()) Modifier else Modifier.testTag(tag)
        val label: @Composable RowScope.() -> Unit = {
            if (icon != null) {
                Icon(icon, if (name.isBlank()) tag else null, Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
            }
            if (name.isNotEmpty()) Text(name)
        }
        when {
            action == FeedAction.WARNING -> TextButton(click, modifier.dialogButtonSize(false), enabled = enabled,
                colors = ButtonDefaults.textButtonColors(contentColor = c.Loss), content = label)
            action == FeedAction.SECONDARY -> DialogCancelButton(click, modifier, enabled = enabled, content = label)
            else -> DialogActionButton(click, modifier, enabled = enabled, danger = action == FeedAction.DESTRUCTIVE, content = label)
        }
        return
    }
    val bg=when {primary->c.Brand;soft->c.Selection;else->Color.Transparent}
    val fg=when {primary->c.OnBrand;soft->c.Accent;else->c.Muted}
    Row(Modifier.clip(RoundedCornerShape(9.dp)).background(bg).then(if(tag.isNotEmpty())Modifier.testTag(tag) else Modifier)
        .clickable(enabled=enabled,onClick=click).padding(horizontal=if(primary||soft)12.dp else 7.dp,vertical=9.dp),
        horizontalArrangement=Arrangement.spacedBy(5.dp),verticalAlignment=Alignment.CenterVertically) {
        if(icon!=null)Icon(icon,if(name.isBlank()) tag else null,Modifier.size(16.dp),tint=fg)
        if(name.isNotEmpty())WideLabel(name,size=13,color=fg.copy(alpha=if(enabled)1f else .58f),bold=primary||soft)
    }
}

@Composable
internal fun FeedCard(modifier:Modifier=Modifier,body:@Composable ColumnScope.()->Unit) {
    val c=TradingColors
    Surface(modifier.fillMaxWidth(),shape=RoundedCornerShape(15.dp),color=c.Surface,border=BorderStroke(1.dp,c.Border)) {
        Column(Modifier.padding(17.dp),verticalArrangement=Arrangement.spacedBy(12.dp),content=body)
    }
}
@Composable
internal fun Avatar(name:String,small:Boolean=false) {
    val tones=listOf(0xff2a68c8,0xff0d8977,0xff7458bc,0xffad633f,0xff356683)
    val ink=Color(tones[(name.hashCode() and Int.MAX_VALUE)%tones.size])
    Box(Modifier.size(if(small)32.dp else 42.dp).background(ink.copy(alpha=.14f), CircleShape),contentAlignment=Alignment.Center) {
        WideLabel(name.take(2).uppercase().ifBlank {"U"},size=if(small)12 else 15,color=if(TradingColors.Surface.luminance()<.38f)TradingColors.Ink else ink,bold=true)
    }
}
@Composable
internal fun PersonRow(feed:CommunityFeed,name:String,caption:String,following:Boolean,small:Boolean=false,
                      tail:(@Composable ()->Unit)?=null) {
    val scope=rememberCoroutineScope()
    val c=TradingColors
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)) {
        Row(Modifier.weight(1f).clickable {
            feed.go(SocialQuery("profile",name),remember=true)
        },verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            AuthorAvatar(feed,name,small)
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                val nick=feed.page.profiles[name]?.nick.orEmpty()
                WideLabel(if(nick.isBlank())name else "$nick  @$name", size=if(small)14 else 15,bold=true)
                if(caption.isNotEmpty())WideLabel(caption,size=12,color=c.Muted)
            }
        }
        if(tail!=null)tail() else if(name!=feed.page.me.name && !feed.legacy)
            FeedButton(if(following)"已关注" else "关注",if(following)null else AppIcons.Add,soft=!following,enabled=!feed.sending) {
                feed.follow(scope,name,!following)
            }
    }
}

@Composable
private fun ProofBadge(verified:Boolean) {
    val ink=if(verified)TradingColors.Profit else if(TradingColors.Surface.luminance()<.38f)Color(0xfff1c16a) else Color(0xff9b610d)
    Row(Modifier.background(ink.copy(alpha=.105f),RoundedCornerShape(6.dp)).padding(horizontal=7.dp,vertical=4.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
        Icon(if(verified) AppIcons.CheckCircle else AppIcons.History,null,Modifier.size(14.dp),tint=ink)
        WideLabel(if(verified)"已核验" else "暂未核验",size=12,color=ink,bold=true)
    }
}

@Composable
private fun ProfitSummary(post:SocialPost) {
    val c=TradingColors
    Column(Modifier.fillMaxWidth().background(c.Shell,RoundedCornerShape(12.dp)).padding(14.dp),verticalArrangement=Arrangement.spacedBy(7.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            WideLabel(post.origin+" · "+groupLabel(post.board),Modifier.weight(1f),13,c.Muted)
            ProofBadge(post.verified)
        }
        WideLabel(cash(post.amount,post.ccy),size=25,color=if(post.amount>=0)c.Profit else c.Loss,bold=true)
        WideLabel((post.alias.ifBlank { "子账户已隐藏" })+if(!post.public)" · 仅关注者可见" else if(post.rank)" · 已参榜" else " · 已公开",size=12,color=c.Muted)
    }
}

@Composable
private fun FeedPost(feed:CommunityFeed,p:SocialPost) {
    val c=TradingColors
    val scope=rememberCoroutineScope()
    val clipboard=LocalClipboardManager.current
    FeedCard(Modifier.testTag("feed-${p.item}")) {
        PersonRow(feed,p.author, (when {
            p.script->"发布了 Pine 脚本"
            p.notePost->(if(p.pinned)"已置顶  ·  " else "")+privacyLabel(p.visibility)
            else->"分享了今日盈亏"
        })+
            (if(p.edited>0)"  ·  已编辑" else "")+
            (if(p.stamp>0)"  ·  "+moment(p.stamp) else ""),p.following)
        Column(Modifier.fillMaxWidth().clickable {feed.inspect(scope,p)},verticalArrangement=Arrangement.spacedBy(8.dp)) {
            if(p.notePost) NoteBody(feed,p) else if(p.script) {
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(43.dp).background(c.Selection,RoundedCornerShape(10.dp)),contentAlignment=Alignment.Center) {
                        Icon(SettingsGlyph.pine, null, Modifier.size(22.dp), tint = c.Accent)
                    }
                    Column(Modifier.weight(1f)) {
                        WideLabel(p.title,size=17,bold=true)
                        WideLabel("Pine Script  ·  "+accessLabel(p.access),size=13,color=c.Muted)
                    }
                }
                if(feed.page.studio)IndicatorInfo(feed,p,false)
            } else {
                if(p.note.isNotBlank())Text(p.note,fontSize=14.sp,color=c.Ink)
                ProfitSummary(p)
            }
        }
        HorizontalDivider(color=c.Border)
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            if(!feed.legacy) {
                FeedButton(if(p.likes>0)p.likes.toString() else "点赞",if(p.liked)AppIcons.Check else null,soft=p.liked,
                    enabled=!feed.sending){feed.mark(scope,p.item,"like",!p.liked)}
                FeedButton(if(p.replies>0)"评论 ${p.replies}" else "评论",AppIcons.Edit){feed.inspect(scope,p)}
                if(p.script || feed.modern)FeedButton(if(p.saved)"已收藏" else "收藏",if(p.saved)AppIcons.Star else AppIcons.StarBorder,soft=p.saved,
                    enabled=!feed.sending){feed.mark(scope,p.item,"save",!p.saved)}
            }
            Spacer(Modifier.weight(1f))
            if(feed.modern) {
                IconButton({
                    clipboard.setText(AnnotatedString("UT:"+p.item))
                    feed.notice="分享码已复制，可粘贴到社区搜索框"
                },Modifier.size(32.dp)) { Icon(AppIcons.Link,"复制分享码",Modifier.size(17.dp),tint=c.Muted) }
                if(p.views>0)WideLabel("${p.views} 浏览",Modifier.weight(.75f),size=12,color=c.Muted,end=true)
                if(p.notePost || p.author!=feed.viewer || feed.page.studio) IconButton({feed.modal=p},Modifier.size(34.dp).testTag("post-menu-${p.item}")){
                    Icon(AppIcons.ExpandMore,"更多操作",Modifier.size(19.dp),tint=c.Muted)
                }
            } else FeedButton(if(p.script)"查看脚本" else "核验详情",soft=true){feed.inspect(scope,p)}
        }
    }
}

@Composable
private fun RankRow(feed:CommunityFeed,p:SocialPost,compact:Boolean=false) {
    val c=TradingColors
    val scope=rememberCoroutineScope()
    Row(Modifier.fillMaxWidth().testTag("rank-${p.item}").clip(RoundedCornerShape(9.dp)).background(if(p.author==feed.page.me.name)c.Selection else Color.Transparent)
        .clickable {feed.inspect(scope,p)}.padding(vertical=7.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        WideLabel(p.place.toString(),Modifier.width(25.dp),14,if(p.place<=3)c.Accent else c.Muted,true)
        if(!compact) Avatar(p.author,true)
        Column(Modifier.weight(1f).clickable {feed.go(SocialQuery("profile",p.author),true)}) {
            WideLabel(p.author,bold=true)
            if(!compact)WideLabel(p.origin+" · "+moment(p.asOf),size=12,color=c.Muted)
        }
        Column(horizontalAlignment=Alignment.End,verticalArrangement=Arrangement.spacedBy(4.dp)) {
            WideLabel(cash(p.amount,p.ccy),size=if(compact)14 else 17,bold=true,color=c.Profit)
            ProofBadge(p.verified)
        }
        if(!compact)FeedButton("详情",enabled=!feed.sending){feed.inspect(scope,p)}
    }
}

@Composable
private fun RankSelector(feed:CommunityFeed) {
    val q=feed.route
    CompactOptions(listOf("模拟考核","实盘"),if(q.board=="eval")0 else 1,"board"){
        feed.route=q.copy(board=if(it==0)"eval" else "live",offset=0)
    }
}
@Composable
internal fun ProfileCard(feed:CommunityFeed,p:SocialPerson) {
    FeedCard {
        PersonRow(feed,p.name,"@"+p.name,p.following)
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly) {
            listOf(p.follows to "关注",p.followers to "粉丝",p.scripts to "脚本").forEach { (n,t)->
                Column(horizontalAlignment=Alignment.CenterHorizontally) {
                    WideLabel("$n",size=17,bold=true)
                    WideLabel(t,size=12,color=TradingColors.Muted)
                }
            }
        }
    }
}

@Composable
internal fun SideFeed(feed:CommunityFeed,account:()->Unit,openLibrary:(String)->Unit) {
    val c=TradingColors
    val page=feed.page
    Column(Modifier.width(304.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom=20.dp),
        verticalArrangement=Arrangement.spacedBy(14.dp)) {
        if(feed.route.page=="rank") {
            FeedCard {
                WideLabel("我的今日盈亏",size=16,bold=true)
                val mine=page.mine
                if(mine==null)WideLabel("今天还没有分享",size=13,color=c.Muted) else ProfitSummary(mine)
                FeedButton(if(mine==null)"分享今日盈亏" else "管理分享",AppIcons.Add,soft=true) {feed.sharing=true}
            }
            FeedCard {
                WideLabel("日榜与核验",size=16,bold=true)
                ProofBadge(false)
                Text("来自客户端的已实现盈亏可以参榜，费用、归属和账户类型尚未独立核对。",color=c.Muted,fontSize=14.sp)
                ProofBadge(true)
                Text("仅在服务端完成独立核对后显示。",color=c.Muted,fontSize=14.sp)
                FeedButton("查看规则",AppIcons.Info,soft=true){feed.rules=true}
            }
        } else {
            FeedCard {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    WideLabel("盈利日榜",Modifier.weight(1f),16,bold=true)
                    FeedButton("完整榜单",soft=true){feed.go(SocialQuery("rank",board=feed.route.board))}
                }
                RankSelector(feed)
                if(page.top.isEmpty())WideLabel(if(feed.legacy)"等待社区服务更新" else "今天还没有人参榜",size=13,color=c.Muted)
                page.top.forEach { RankRow(feed,it,true) }
            }
            if(page.people.isNotEmpty() && feed.route.page !in listOf("search","following")) FeedCard {
                WideLabel("推荐关注",size=16,bold=true)
                page.people.take(4).forEach {PersonRow(feed,it.name,"${it.scripts} 个脚本",it.following,true)}
            }
        }
        FeedCard {
            FeedButton("我的主页",AppIcons.AccountCircle){feed.go(SocialQuery("profile",page.me.name),true)}
            FeedButton("发布与管理脚本",AppIcons.Edit){openLibrary("")}
            FeedButton("社区账户与设备",AppIcons.Settings,click=account)
        }
    }
}

@Composable
internal fun FeedSearch(input:String,edit:(String)->Unit,submit:()->Unit,modifier:Modifier) {
    val c=TradingColors
    Row(modifier.height(38.dp).background(c.Shell,RoundedCornerShape(10.dp)),verticalAlignment=Alignment.CenterVertically) {
        IconButton(submit,Modifier.size(34.dp)) {Icon(AppIcons.Search,"搜索",Modifier.size(18.dp),tint=c.Muted)}
        BasicTextField(input,{edit(it.take(64))},Modifier.weight(1f).testTag("community-search"),
            textStyle=LocalTextStyle.current.copy(color=c.Ink,fontSize=14.sp),cursorBrush=SolidColor(c.Accent),
            singleLine=true,keyboardOptions=androidx.compose.foundation.text.KeyboardOptions(imeAction=androidx.compose.ui.text.input.ImeAction.Search),
            keyboardActions=androidx.compose.foundation.text.KeyboardActions(onSearch={submit()}),
            decorationBox={field->if(input.isEmpty()) WideLabel("搜索账户、动态或脚本",size=13,color=c.Muted);field()})
        if(input.isNotBlank())IconButton({edit("")},Modifier.size(31.dp)){Icon(AppIcons.Close,"清空",Modifier.size(16.dp))}
    }
}

@Composable
internal fun CommunityWorkspace(actions:CommunityActions, runtime:TradingRuntime, active:BrokerPlugin,
    childId:String, modifier:Modifier, close:()->Unit, openLibrary:(String)->Unit, tab:CommunityTabState?=null,
    bridge:CommunityBridge?=null,watch:List<String> = emptyList(),openChart:((CommunityCard)->Boolean)?=null) {
    val c=TradingColors
    val api=actions.pine ?: return
    var epoch by remember(api) {mutableStateOf(api.session())}
    LaunchedEffect(api) {while(true){delay(750);epoch=api.session()}}
    Surface(modifier.testTag("community-workspace"),color=c.Shell) {
        val current=epoch
        if(current==null) {
            SideEffect { tab?.clear() }
            Box(Modifier.fillMaxSize().padding(20.dp),contentAlignment=Alignment.Center) {
                FeedCard(Modifier.widthIn(max=430.dp)) {
                    WideLabel("UniTrading 社区",size=20,bold=true)
                    Text("登录社区账户后，搜索交易者、查看脚本或分享子账户的今日盈亏。",color=c.Muted)
                    Row {FeedButton("登录社区",AppIcons.AccountCircle,primary=true,click=actions.account)
                        FeedButton("返回图表",AppIcons.ArrowBack,click=close)}
                }
            }
        } else key(current) {
            val feed=remember(api,current,tab) {
                val name=actions.authorName?.invoke().orEmpty()
                tab?.get(api,current,name) ?: CommunityFeed(api,current,name)
            }
            SideEffect {
                feed.openChart=openChart;feed.watch=watch
                feed.renderer=actions.reportRenderer
                val context=active to childId
                if(feed.reportContext!=null && feed.reportContext!=context && feed.tradeReport!=null) {
                    feed.detachReport()
                    feed.notice="子账户已切换，请重新选择交易历史"
                }
                feed.reportContext=context
                feed.reportBookSource={reportBook(runtime,active,childId)}
            }
            StudioSession(feed,runtime,bridge)
            val route=feed.route
            var input by remember {mutableStateOf(feed.search)}
            fun search(){if(input.trim().isNotEmpty())feed.go(SocialQuery("search",query=input.trim().removePrefix("@")))}
            LaunchedEffect(route,feed.reload) {feed.read(route)}
            LaunchedEffect(input,feed.modern) {
                if(feed.modern)return@LaunchedEffect
                if(input.isNotBlank()) {delay(520);search()}
                else if(feed.route.page=="search")feed.go(SocialQuery())
            }
            if(feed.modern) {
                CommunityPanels(feed,runtime,actions.account,close,openLibrary)
            } else BoxWithConstraints(Modifier.fillMaxSize()) {
                val tight=maxWidth<840.dp
                val narrow=maxWidth<560.dp
                val side=maxWidth>=961.dp
                val gap=if(tight)10.dp else 18.dp
                Column(Modifier.fillMaxSize()) {
                    @Composable fun RowScope.navigation() {
                        WideTabs(channels.map { channel(it) },channels.indexOf(route.page),"community-page"){i->
                            input="";feed.go(SocialQuery(channels[i],board=route.board))
                        }
                    }
                    Row(Modifier.fillMaxWidth().background(c.Surface).padding(horizontal=gap,vertical=5.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                        IconButton(close,Modifier.size(34.dp).testTag("community-close")) {Icon(AppIcons.ArrowBack,"返回图表",Modifier.size(19.dp))}
                        if(!tight) WideLabel("社区",size=18,bold=true)
                        if(!narrow) navigation()
                        Spacer(Modifier.weight(1f))
                        if(!tight)FeedSearch(input,{input=it},::search,Modifier.widthIn(max=263.dp).weight(2.5f))
                        if(tight)IconButton({feed.go(SocialQuery("search"))},Modifier.size(32.dp)) {Icon(AppIcons.Search,"搜索",Modifier.size(18.dp))}
                        IconButton({feed.reload++},Modifier.size(32.dp)) {Icon(AppIcons.Sync,"刷新",Modifier.size(17.dp),tint=c.Muted)}
                        FeedButton(if(feed.page.mine==null)"分享盈亏" else "管理分享",AppIcons.Add,primary=true,tag="community-share") {feed.sharing=true}
                        Box(Modifier.clickable {feed.go(SocialQuery("profile",feed.page.me.name),true)}){Avatar(feed.page.me.name,true)}
                        if(!side)IconButton(actions.account,Modifier.size(32.dp)) { Icon(AppIcons.Settings,"社区账户",Modifier.size(18.dp)) }
                    }
                    if(narrow)Row(Modifier.fillMaxWidth().background(c.Surface),horizontalArrangement=Arrangement.Center){navigation()}
                    HorizontalDivider(color=c.Border)
                    if(feed.loading)LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                    if(feed.legacy||feed.notice.isNotEmpty())Row(Modifier.fillMaxWidth().background(c.Selection).padding(horizontal=gap,vertical=4.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        Text(feed.notice.ifBlank {"社区服务待升级 · 当前仅浏览已发布的 Pine 脚本，暂不能同步关注和盈亏。"},
                            Modifier.weight(1f),fontSize=13.sp,color=c.Ink)
                        FeedButton("重试"){feed.reload++}
                    }
                    Row(Modifier.weight(1f).fillMaxWidth().widthIn(max=1220.dp).padding(start=gap,end=gap,top=gap),
                        horizontalArrangement=Arrangement.spacedBy(gap)) {
                        Column(Modifier.weight(1f)) {
                            if(tight&&route.page=="search")FeedSearch(input,{input=it},::search,Modifier.fillMaxWidth().background(c.Surface))
                            FeedBody(feed,narrow,openLibrary)
                        }
                        if(side)SideFeed(feed,actions.account,openLibrary)
                    }
                }
            }
            if(bridge?.historyRequest!=null && !feed.loading && feed.page.phase>0 && !feed.page.studio)
                FeedDialog("社区服务需要升级",{bridge.historyRequest=null}) {
                    Text("请先升级交易复盘服务。尚未上传任何交易记录。")
                }
            if(feed.sharing) ShareDialog(feed,runtime,active,childId)
            if(feed.rules) RuleDialog { feed.rules=false }
            if(!feed.inline || !feed.page.studio)feed.details?.let { detail->key(detail.item){ DetailDialog(feed,detail,openLibrary) } }
            if(feed.modern)CommunityOverlays(feed)
        }
    }
}

@Composable
internal fun FeedBody(feed:CommunityFeed,narrow:Boolean,openLibrary:(String)->Unit) {
    val c=TradingColors
    val q=feed.route
    val page=feed.page
    // Keep the item count and keys on one snapshot while publish/replace refreshes the feed.
    val loading=feed.loading
    val empty=if(q.filter=="people") page.people.isEmpty()
        else page.posts.isEmpty() && (q.page!="search" || page.people.isEmpty())
    val history=q.page=="rank"&&q.period.isNotEmpty()
    val rank=q.page=="rank"&&!history
    val filters=when(q.page) {
        "scripts","saved"->listOf("all" to "最新发布","popular" to "热门","saved" to "我的收藏")
        "following"->listOf("all" to "动态","people" to "关注列表")
        "rank"->listOf("all" to "全部","following" to "我关注的")
        "search"->emptyList()
        else->listOf("all" to "全部","scripts" to "Pine 脚本","pnl" to "今日盈亏")
    }
    val scope=rememberCoroutineScope()
    val scroll=feed.scroll
    LazyColumn(Modifier.fillMaxSize().testTag("community-feed"),scroll,verticalArrangement=Arrangement.spacedBy(12.dp),
        contentPadding=PaddingValues(bottom=20.dp)) {
        if(feed.modern) item { PhaseHeader(feed) }
        else item {
            Row(verticalAlignment=Alignment.CenterVertically) {
                if(q.page=="profile")IconButton({feed.back()},Modifier.size(30.dp)){Icon(AppIcons.ArrowBack,"返回")}
                WideLabel(if(q.page=="home") "社区动态" else channel(q.page),Modifier.weight(1f),if(narrow)16 else 19,bold=true)
                if(filters.isNotEmpty())CompactOptions(filters.map{it.second},filters.indexOfFirst {it.first==q.filter},"social-filter"){ i->
                    val next=filters[i].first
                    feed.route=q.copy(page=if(next=="saved")"saved" else if(q.page=="saved")"scripts" else q.page,
                        filter=next,only=next=="following",offset=0)
                }
            }
        }
        if(q.page=="profile")item {
            if(feed.modern)ModernProfile(feed) else ProfileCard(feed,page.profile)
        }
        if(feed.modern)phaseItems(feed)
        if(q.page=="scripts"||q.page=="saved"&&!feed.modern) item {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                WideLabel("社区 Pine",Modifier.weight(1f),14,c.Muted)
                FeedButton("发布与管理脚本",AppIcons.Add,soft=true){openLibrary("")}
            }
        }
        if(q.page=="search" || q.filter=="people" || q.page=="fans") {
            items(page.people,key={"u-"+it.name}) { u->
                FeedCard { PersonRow(feed,u.name,"${u.followers} 粉丝  ·  ${u.scripts} 脚本",u.following) }
            }
        }
        if(history)item { FeedCard {
            if(q.period!="reviews")RankSelector(feed)
            HistoryBoard(feed)
        } }
        if(rank)item {
            FeedCard {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    RankSelector(feed)
                    Spacer(Modifier.weight(1f))
                    FeedButton("日榜规则",AppIcons.Info,soft=true){feed.rules=true}
                }
                Text("${page.day}  ·  已实现盈利 USD  ·  含暂未核验的分享",color=c.Muted,fontSize=13.sp)
                if(page.posts.isNotEmpty()) {
                    page.posts.forEach { p->
                        HorizontalDivider(color=c.Border)
                        RankRow(feed,p,narrow)
                    }
                }
            }
        }
        if(q.filter!="people"&&!rank)items(page.posts,key={it.item}) {p->FeedPost(feed,p)}
        if(empty && (!history||q.period=="reviews") && q.page !in listOf("inbox","admin","blocked","fans"))item(key="community-empty") {
            if(!loading)FeedCard {
                WideLabel(when(q.page) {
                    "rank"->"暂无符合条件的日榜记录"
                    "search"->"没有匹配的账户或脚本"
                    "following"->"关注交易者，在这里查看更新"
                    "item"->"内容已移除或当前账户不可见"
                    "saved"->"还没有收藏的内容"
                    else->"暂时没有动态"
                },color=c.Muted)
                if(!rank)FeedButton("浏览脚本库",SettingsGlyph.shelf,soft=true){feed.go(SocialQuery("scripts"))}
            }
        }
        if(feed.autoPage && page.more)item {
            if(feed.appendFailed) FeedButton("重试加载下一页"){scope.launch{feed.read(q,true)}}
            else {
                LaunchedEffect(q,page.posts.size,loading){if(!loading)scope.launch { feed.read(q,true) }}
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        } else if(q.offset>0||page.more)item {
            Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                if(q.offset>0)FeedButton("上一页",soft=true){feed.route=q.copy(offset=(q.offset-page.limit).coerceAtLeast(0))}
                if(page.more)FeedButton("下一页",soft=true){feed.route=q.copy(offset=q.offset+page.limit)}
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FeedDialog(title:String,close:()->Unit,actions:(@Composable RowScope.()->Unit)?=null,
                       content:@Composable ColumnScope.()->Unit) {
    val c=TradingColors
    Dialog(close,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        val workspace = workspaceDialogs
        Surface(Modifier.safeDrawingPadding().imePadding().padding(9.dp).widthIn(max=560.dp).fillMaxWidth(),
            shape=RoundedCornerShape(if (workspace) 12.dp else 18.dp), color=c.Surface,
            border = if (workspace) BorderStroke(1.dp, c.Border) else null,
            shadowElevation = if (workspace) 8.dp else 0.dp) {
            Column(Modifier.padding(horizontal=18.dp)) {
                Row(Modifier.height(48.dp),verticalAlignment=Alignment.CenterVertically) {
                    WideLabel(title,Modifier.weight(1f),17,bold=true)
                    IconButton(close,Modifier.size(34.dp)){Icon(AppIcons.Close,"关闭",Modifier.size(18.dp))}
                }
                HorizontalDivider(color=c.Border)
                Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState()).padding(vertical=12.dp),
                    verticalArrangement=Arrangement.spacedBy(10.dp),content=content)
                if (workspace) {
                    if (actions != null) {
                        HorizontalDivider(color=c.Border)
                        FlowRow(Modifier.fillMaxWidth().padding(vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) { actions.invoke(this) }
                    }
                } else {
                    HorizontalDivider(color=c.Border)
                    Row(Modifier.fillMaxWidth().heightIn(min=52.dp),horizontalArrangement=Arrangement.End,
                        verticalAlignment=Alignment.CenterVertically) { actions?.invoke(this) }
                }
            }
        }
    }
}

@Composable
private fun RuleDialog(close:()->Unit) {
    val c=TradingColors
    FeedDialog("日榜与核验规则",close,{FeedButton("知道了",primary=true,click=close)}) {
        listOf(
            "按子账户分享" to "每个社区账户每天只有一条分享。更新会替换当天记录，撤回会同时退出日榜。",
            "日榜范围" to "公开且主动参榜、已实现盈利为正的美元快照按金额排序。模拟考核与实盘分组，本地模拟仅可发动态。",
            "暂未核验也可参榜" to "客户端直接读取券商快照，金额不可手填。费用、账户性质与归属尚未独立核验，不能视为经认证的交易业绩。",
            "数据截至时间" to "日榜按芝加哥时间 17 时换日。缺少券商交易日时使用快照所属社区日，交易日冲突的快照须刷新。分享后不会自动推送新成交。",
            "隐私" to "关闭公开后仅本人及关注者可见。关闭别名后不显示子账户名称。请勿在心得中填写账号等敏感信息。"
        ).forEach { (title,description) ->
            WideLabel(title,bold=true);Text(description,fontSize=14.sp,color=c.Muted)
        }
    }
}

@Composable
internal fun DetailDialog(feed:CommunityFeed,p:SocialPost,library:(String)->Unit,inline:Boolean=false) {
    val c=TradingColors
    val scope=rememberCoroutineScope()
    var comment by remember {mutableStateOf("")}
    var source by remember {mutableStateOf<String?>(null)}
    var fetching by remember {mutableStateOf(false)}
    val close={feed.details=null}
    val canOpen=!p.script || p.access=="open" || feed.api.protection!=null
    @Composable fun frame(title:String,close:()->Unit,actions:@Composable RowScope.()->Unit,
                          body:@Composable ColumnScope.()->Unit) {
        if(!inline)FeedDialog(title,close,actions,body)
        else Surface(Modifier.width(364.dp).fillMaxHeight(),shape=RoundedCornerShape(14.dp),color=c.Surface) {
            Column(Modifier.padding(horizontal=14.dp)){
                Row(verticalAlignment=Alignment.CenterVertically){
                    WideLabel(title,Modifier.weight(1f),bold=true)
                    IconButton(close){Icon(AppIcons.Close,"关闭详情")}
                }
                HorizontalDivider(color=c.Border)
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical=10.dp),
                    verticalArrangement=Arrangement.spacedBy(10.dp),content=body)
                Row(Modifier.fillMaxWidth().padding(vertical=8.dp),horizontalArrangement=Arrangement.End,content=actions)
            }
        }
    }
    frame(if(p.script)"脚本详情" else if(p.notePost)"动态详情" else "盈亏与核验详情",close,{
        if(p.script && canOpen)FeedButton(if(p.access=="invite"&&!p.allowed)"查看授权说明" else "在图表中打开",AppIcons.Candlestick,primary=true){
            close();library(if(feed.page.studio)"UT:"+p.item else p.title)
        } else if(p.card.kind!="note" && p.card.symbol!="DAY" && feed.openChart!=null)FeedButton("在图表中查看",AppIcons.Candlestick,primary=true){
            if(feed.openChart?.invoke(p.card)==true) close() else feed.notice="当前行情源不支持该合约或图表暂不可切换"
        } else FeedButton("完成",primary=true,click=close)
    }) {
        WideLabel("@"+p.author+"  ·  "+moment(p.stamp),color=c.Muted)
        if(p.notePost) NoteBody(feed,p,true) else if(p.script) {
            Text(p.title,color=c.Ink,fontWeight=FontWeight.SemiBold,fontSize=18.sp)
            WideLabel(accessLabel(p.access),color=c.Accent)
            if(feed.page.studio)IndicatorInfo(feed,p,true)
            if(p.access=="open") {
                if(source==null)FeedButton(if(fetching)"读取中…" else "查看源码",WorkspaceIcons.source,soft=true,enabled=!fetching) {
                    fetching=true
                    scope.launch {
                        try{
                            source=feed.api.source(feed.epoch,Listing(p.id,p.title,p.author==feed.page.me.name,p.access,p.author,p.allowed))
                        }catch(e:CancellationException){throw e}
                        catch(_:Exception){source="无法载入或验证此脚本，请刷新后重试。"}
                        finally{fetching=false}
                    }
                }
                source?.let { Text(it,Modifier.fillMaxWidth().background(c.Shell,RoundedCornerShape(10.dp)).padding(10.dp),
                    fontSize=13.sp,fontFamily=androidx.compose.ui.text.font.FontFamily.Monospace,color=c.Ink) }
            } else Text(if(canOpen)"源码不公开。使用指标时仍需通过原有授权检查。" else "该设备暂不支持受保护脚本。",color=c.Muted,fontSize=14.sp)
        } else {
            ProfitSummary(p)
            if(p.note.isNotBlank())Text(p.note,color=c.Ink)
            Text((if(p.day.isBlank())"券商未返回交易日，按社区日归档" else "券商交易日  "+p.day)+"\n数据截至  "+moment(p.asOf),
                color=c.Muted,fontSize=14.sp)
            if(p.verified && p.fee!=null) Text("佣金及费用  "+money(p.fee)+" "+p.ccy,color=c.Muted)
            else Text("此记录为客户端快照，已实现盈亏不含浮盈，费用口径以券商为准。账户类型与金额暂未独立核验。",color=c.Muted,fontSize=14.sp)
        }
        if(!feed.legacy) {
            HorizontalDivider(color=c.Border)
            if(feed.page.studio)Discussion(feed,p) else {
            WideLabel("评论",bold=true)
            feed.replies.forEach { r->
                Row(verticalAlignment=Alignment.CenterVertically){
                    WideLabel("@${r.author}   ${moment(r.stamp)}",Modifier.weight(1f),size=12,color=c.Muted)
                    if(feed.modern&&r.author!=feed.viewer&&r.id>0)FeedButton("举报"){feed.report=p.item to r.id}
                }
                Text(r.body,color=c.Ink,fontSize=14.sp)
            }
            OutlinedTextField(comment,{comment=it.replace(Regex("[\\r\\n]")," ").take(200)},Modifier.fillMaxWidth(),
                placeholder={Text("写下评论")},singleLine=true)
            FeedButton("发送评论",AppIcons.Send,soft=true,enabled=comment.isNotBlank()&&!feed.sending){
                feed.act(scope,buildJsonObject{put("op","comment");put("item",p.item);put("body",comment)}){comment=""}
            }
            }
        }
        if(feed.notice.isNotEmpty())Text(feed.notice,color=c.Loss,fontSize=13.sp)
    }
}


private data class ChildOption(val broker:BrokerPlugin,val child:AccountInfo)
@Composable
private fun ShareDialog(feed:CommunityFeed,runtime:TradingRuntime,active:BrokerPlugin,childId:String) {
    val c=TradingColors
    val scope=rememberCoroutineScope()
    val brokers by runtime.registry.state.collectAsState()
    val names by runtime.accountAliases.aliases.collectAsState()
    val mine=feed.page.mine
    var selectedBroker by remember { mutableStateOf(active.descriptor.id) }
    var selectedId by remember { mutableStateOf(childId) }
    // Read already-connected accounts. Choosing a snapshot must never activate an order account.
    val children=brokers.flatMap { broker->
        val catalog by key(broker) { broker.catalog.collectAsState() }
        catalog.accounts.map { ChildOption(broker,it) }
    }
    val pick=children.find {it.broker.descriptor.id==selectedBroker && it.child.id==selectedId}
    val child=pick?.child
    val broker=pick?.broker
    val session=remember(broker,child?.id){if(child!=null&&broker!=null)runCatching{broker.openSession(child.id)}.getOrNull() else null}
    val state=session?.state?.collectAsState()?.value
    val connected=broker?.market?.collectAsState()?.value?.connected==true
    val env=broker?.descriptor?.environment
    val local=env==BrokerEnvironment.LOCAL_DEMO
    val alias=names.accounts[selectedBroker]?.get(selectedId)?.takeUnless { it==selectedId || it==child?.name }.orEmpty()
    var showAlias by remember(selectedBroker,selectedId) { mutableStateOf(false) }
    val owner=feed.page.me.name.ifBlank { feed.viewer }
    val ownerKey=remember(owner) { communityShareKey(owner) }
    val settings=runtime.tradingPreferences
    val preferences by settings.preferences.collectAsState()
    // A community login has one daily post. Broker, subaccount and eligibility changes must not reset its switches.
    var edited by remember(ownerKey) { mutableStateOf<CommunityShareOptions?>(null) }
    val options=edited ?: initialShareOptions(ownerKey?.let { preferences.communityShares[it] },mine)
    val visible=options.public
    val join=options.rank
    var note by remember(selectedBroker,selectedId) { mutableStateOf("") }
    var confirmRemove by remember {mutableStateOf(false)}
    var refreshing by remember {mutableStateOf(false)}
    var message by remember {mutableStateOf("")}
    fun choose(value:CommunityShareOptions) {
        edited=value
        val key=ownerKey ?: return
        // Start before the dialog can be dismissed. Only the local preference write outlives the dialog.
        scope.launch(start=CoroutineStart.UNDISPATCHED) {
            val saved=withContext(NonCancellable) { settings.setCommunityShare(key,value) }
            if(!saved && edited==value) message="分享偏好未能保存，请检查本机存储。"
        }
    }
    var expanded by remember { mutableStateOf(false) }
    var preview by remember(selectedBroker,selectedId) {mutableStateOf<SocialSnapshot?>(null)}
    fun read():SocialSnapshot? {
        if(env==null||child==null||session==null)return null
        return socialSnapshot(env,child,session.state.value,Clock.System.now().toEpochMilliseconds(),broker.market.value.connected)
    }
    LaunchedEffect(broker,child,connected,state?.dailyPnl,if(local)state?.trades else null) {
        if(preview==null)preview=read()
    }
    val draft=preview
    val allowed=draft?.eligible(visible)==true
    var keep by remember(selectedBroker,selectedId) {mutableStateOf(false)}
    val retain=feed.page.studio && visible && draft?.ccy=="USD" && !local
    val close={if(!feed.sending)feed.sharing=false}
    FeedDialog(if(mine==null)"分享今日盈亏" else "管理今日分享",close,{
        if(mine!=null && !feed.legacy)FeedButton(if(confirmRemove)"确认撤回" else "撤回分享",enabled=!feed.sending,action=if (confirmRemove) FeedAction.DESTRUCTIVE else FeedAction.WARNING){
            if(!confirmRemove)confirmRemove=true else feed.act(scope,buildJsonObject {put("op","withdraw");put("id",mine.id)}){feed.sharing=false}
        }
        if (!workspaceDialogs) Spacer(Modifier.weight(1f))
        FeedButton(if(mine==null)"确认分享" else "替换今日分享",AppIcons.Send,primary=true,action=if (mine!=null) FeedAction.DESTRUCTIVE else FeedAction.NORMAL,
            enabled=draft!=null && connected && !feed.sending && !refreshing && !feed.legacy,tag="social-publish") {
            val next=read()
            if(next==null || draft==null || next.copy(asOf=draft.asOf)!=draft) {
                preview=next
                message="快照已变化，请核对新金额再确认。"
            } else {
                val posted=options
                val payload=next.publish(if(showAlias)alias else "",note.trim(),posted.public,posted.rank)
                feed.act(scope,if(retain&&keep)JsonObject(payload+("history" to JsonPrimitive(true))) else payload) {
                    if(edited==null && ownerKey!=null && preferences.communityShares[ownerKey]==null) choose(posted)
                    feed.sharing=false
                    feed.go(SocialQuery(board=next.board.takeUnless {it=="demo"}?:"eval"))
                }
            }
        }
    }) {
        Text("仅分享所选子账户的已实现盈亏。账户号码、余额及交易明细不公开。",fontSize=13.sp,color=c.Muted)
        Row(verticalAlignment=Alignment.CenterVertically) {
            WideLabel("选择子账户",Modifier.weight(1f),bold=true)
            WideLabel("不切换交易账户",size=12,color=c.Muted)
        }
        fun caption(o:ChildOption)=shareProvider(o.broker.descriptor.environment)+" · "+names.login(o.broker.descriptor)+"  /  "+names.account(o.broker.descriptor.id,o.child)
        Box {
            OutlinedButton({expanded=true},Modifier.fillMaxWidth().testTag("social-account")) {
                WideLabel(pick?.let(::caption)?:"选择已连接的账户",Modifier.weight(1f))
                Icon(AppIcons.ExpandMore,null,Modifier.size(18.dp))
            }
            WorkspaceDropdown(expanded,{expanded=false},Modifier.heightIn(max=270.dp)) {
                children.forEach { option->
                    WorkspaceMenuItem(checked = pick == option, text={WideLabel(caption(option),Modifier.widthIn(max=410.dp))},onClick={
                        expanded=false;selectedBroker=option.broker.descriptor.id;selectedId=option.child.id
                        confirmRemove=false;message=""
                    })
                }
            }
        }
        Row(verticalAlignment=Alignment.CenterVertically) {
            ProofBadge(false)
            Spacer(Modifier.weight(1f))
            FeedButton(if(refreshing)"正在刷新" else "刷新快照",AppIcons.Sync,enabled=!refreshing && connected) {
                if(broker!=null && child!=null)scope.launch {
                    refreshing=true;message=""
                    try {
                        broker.refreshDailyPnl(child.id)
                        if(selectedId==child.id&&selectedBroker==broker.descriptor.id)preview=read()
                    } catch(e:CancellationException){throw e}
                    catch(_:Exception){message="未能刷新，请检查账户连接。"}
                    finally {refreshing=false}
                }
            }
        }
        if(draft==null||!connected) {
            Text(if(!connected)"当前账户未连接" else "暂无当日已实现盈亏，请同步账户。不会使用浮动盈亏补算。",color=c.Muted)
        } else {
            Column(Modifier.fillMaxWidth().background(c.Shell,RoundedCornerShape(11.dp)).padding(12.dp)) {
                WideLabel(draft.origin+" · "+groupLabel(draft.board)+" · 已实现盈亏",size=13,color=c.Muted)
                WideLabel(cash(draft.amount,draft.ccy),size=24,bold=true,color=if(draft.amount>=0)c.Profit else c.Loss)
                Text((if(local)"本地模拟 · UTC 自然日" else if(draft.day.isBlank())"未返回券商交易日，按社区日归档" else "交易日 ${draft.day}")+
                    "  ·  "+moment(draft.asOf),fontSize=12.sp,color=c.Muted)
                if(!local)Text("数据来自客户端，费用和账户性质暂未核验。",fontSize=12.sp,color=c.Muted)
            }
        }
        OutlinedTextField(note,{note=it.replace(Regex("[\\r\\n]")," ").take(100)},Modifier.fillMaxWidth(),
            label={Text("交易心得（可选）")},singleLine=true)
        @Composable fun option(label:String,hint:String,on:Boolean,enabled:Boolean=true,tag:String="",change:(Boolean)->Unit) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {WideLabel(label,bold=true);Text(hint,color=c.Muted,fontSize=12.sp)}
                CompactSwitch(on,change,modifier=if(tag.isEmpty()) Modifier else Modifier.testTag(tag),enabled=enabled && !feed.sending)
            }
        }
        option("显示子账户别名",if(alias.isBlank())"尚未设置独立别名" else if(showAlias)alias else "当前隐藏",showAlias,alias.isNotBlank()){showAlias=it}
        option("公开动态",if(visible)"社区成员可见" else "仅本人和关注者可见",visible,tag="social-public"){
            choose(options.copy(public=it))
        }
        option("参与盈利日榜",when {
            local->"本地模拟仅分享动态"
            !visible->"先公开动态后可参榜"
            !allowed->"仅限正盈利的美元子账户"
            join && draft!=null->"分享后参与${groupLabel(draft.board)}日榜，标注暂未核验"
            else->"仅分享动态，不参与日榜"
        },join&&allowed,allowed,"social-rank"){choose(options.copy(rank=it))}
        if(feed.page.studio)option("保留本日记录并参与历史榜单",
            "每次需主动开启。公开保留本次美元盈亏（含亏损），可在个人主页清除。关闭后重新发布将移除当天历史记录。",keep&&retain,retain){keep=it}
        if(mine!=null) Text("同一天只保留一条，确认后替换原分享。",color=c.Muted,fontSize=13.sp)
        if(feed.legacy||message.isNotBlank()||feed.notice.isNotBlank())Text(
            if(feed.legacy)"社区服务待升级，可预览，尚不能发布。" else message.ifBlank {feed.notice},color=c.Loss,fontSize=13.sp)
    }
}
