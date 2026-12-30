package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.TradingRuntime
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.random.Random

private val sections=linkedMapOf("home" to "社区动态","following" to "我的关注","scripts" to "Pine 脚本",
    "rank" to "盈利日榜","saved" to "我的收藏","inbox" to "消息中心","profile" to "个人主页",
    "admin" to "社区管理","blocked" to "我的屏蔽","fans" to "粉丝","item" to "动态详情","search" to "搜索结果")
private val symbols = mapOf(
    "home" to WorkspaceIcons.feed, "following" to WorkspaceIcons.following,
    "scripts" to SettingsGlyph.pine, "rank" to WorkspaceIcons.trophy,
    "saved" to AppIcons.StarBorder, "inbox" to WorkspaceIcons.messages,
    "profile" to AppIcons.AccountCircle, "admin" to AppIcons.Rule, "blocked" to AppIcons.VisibilityOff,
)
private val noticeTypes=linkedMapOf("like" to "点赞","comment" to "评论","follow" to "关注","script" to "指标","system" to "系统")

private fun CommunityFeed.section(id:String) {
    messageFilter="all"
    search=""
    go(SocialQuery(id,author=if(id=="profile") page.me.name else "",board=route.board))
}

@Composable
private fun CommunityNav(feed:CommunityFeed) {
    val c=TradingColors
    Column(Modifier.width(184.dp).verticalScroll(rememberScrollState()).padding(bottom=16.dp),
        verticalArrangement=Arrangement.spacedBy(6.dp)) {
        sections.entries.take(8).forEachIndexed { i,(key,label)->
            if(key=="admin" && !feed.page.admin)return@forEachIndexed
            val active=feed.route.page==key
            val ink=if(active)c.Accent else c.Ink
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .background(if(active)c.Selection else Color.Transparent)
                .clickable{feed.section(key)}.testTag("community-page-$i").padding(13.dp),
                horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.CenterVertically) {
                Icon(symbols.getValue(key),label,Modifier.size(20.dp),tint=ink)
                WideLabel(label,Modifier.weight(1f),15,ink,active)
                if(key=="inbox" && feed.unread>0)WideLabel(feed.unread.toString(),color=c.Accent,bold=true)
            }
        }
        Spacer(Modifier.height(6.dp))
        Button({feed.write=true},Modifier.fillMaxWidth().height(44.dp).testTag("social-compose"),
            shape=RoundedCornerShape(12.dp),colors=ButtonDefaults.buttonColors(containerColor=c.Brand,contentColor=c.OnBrand)) {
            Icon(AppIcons.Add,null,Modifier.size(20.dp))
            Spacer(Modifier.width(6.dp));Text("发布动态")
        }
        if(feed.page.topics.isNotEmpty()) {
            Spacer(Modifier.height(16.dp));WideLabel("关注的话题",color=c.Muted,size=12)
            feed.page.topics.forEach { FeedButton("# $it"){feed.search="#$it";feed.go(SocialQuery("search",query=it),true)} }
        }
    }
}

@Composable
private fun MobileCommunityNav(feed:CommunityFeed,vertical:Boolean) {
    val c=TradingColors
    @Composable fun buttons() {
        listOf("home" to "发现","following" to "关注","write" to "发布","inbox" to "消息","profile" to "我的").forEach { (key,label)->
            if(key=="write") {
                IconButton({feed.write=true},Modifier.size(42.dp).background(c.Brand,CircleShape).testTag("social-compose")){
                    Icon(AppIcons.Add,"发布动态",tint=c.OnBrand)
                }
            } else {
                val i=sections.keys.indexOf(key)
                val active=feed.route.page==key
                val ink=if(active)c.Accent else c.Muted
                Column(Modifier.size(52.dp).clip(RoundedCornerShape(12.dp))
                    .background(if(active)c.Selection else Color.Transparent).testTag("community-page-$i")
                    .clickable {feed.section(key)},horizontalAlignment=Alignment.CenterHorizontally,
                    verticalArrangement=Arrangement.Center) {
                    Icon(symbols.getValue(key),label,Modifier.size(19.dp),tint=ink)
                    WideLabel(if(key=="inbox"&&feed.unread>0)"消息 ${feed.unread.coerceAtMost(99)}" else label,size=11,color=ink)
                }
            }
        }
    }
    if(vertical) Column(Modifier.fillMaxHeight().width(60.dp).background(c.Surface).verticalScroll(rememberScrollState()),
        verticalArrangement=Arrangement.SpaceEvenly,horizontalAlignment=Alignment.CenterHorizontally){ buttons() }
    else Row(Modifier.fillMaxWidth().background(c.Surface).padding(vertical=4.dp),
        horizontalArrangement=Arrangement.SpaceEvenly,verticalAlignment=Alignment.CenterVertically){buttons()}
}

@Composable
internal fun CommunityPanels(feed:CommunityFeed,runtime:TradingRuntime,account:()->Unit,close:()->Unit,library:(String)->Unit) {
    val c=TradingColors
    val scope=rememberCoroutineScope()
    val focused=LocalWindowInfo.current.isWindowFocused
    val settings by runtime.tradingPreferences.preferences.collectAsState()
    LaunchedEffect(feed,focused) {
        if(!focused)return@LaunchedEffect
        var backoff=1
        while(isActive) {
            delay(Random.nextLong(30000L,60001L)*backoff)
            try { feed.poll();backoff=1 }
            catch(e:CancellationException){throw e}
            catch(_:Exception){backoff=(backoff*2).coerceAtMost(4)}
        }
    }
    fun search(){
        val q=feed.search.trim().removePrefix("#").removePrefix("@")
        val code=q.removePrefix("UT:")
        feed.go(when {
            q.isEmpty()->SocialQuery()
            q.startsWith("UT:") && code.matches(Regex("[nds][1-9][0-9]{0,17}"))->SocialQuery("item",query=code)
            else->SocialQuery("search",query=q)
        })
    }
    LaunchedEffect(feed.search) {
        if(feed.search.isNotBlank() && feed.route.page in listOf("home","search","item")){delay(500);search()}
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide=maxWidth>=1010.dp && maxHeight>500.dp
        SideEffect { feed.inline=wide && feed.page.studio }
        val rail=!wide && maxWidth>maxHeight && maxHeight<560.dp
        val gap=if(wide)18.dp else 9.dp
        Row(Modifier.fillMaxSize()) {
            if(rail && settings.landscapeLeft)MobileCommunityNav(feed,true)
            Column(Modifier.weight(1f).fillMaxHeight(),horizontalAlignment=Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth().background(c.Surface).padding(horizontal=gap,vertical=if(rail)2.dp else 7.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                    IconButton(close,Modifier.size(34.dp).testTag("community-close")){Icon(AppIcons.ArrowBack,"返回图表",Modifier.size(20.dp))}
                    if(wide) {
                        WideLabel("社区",Modifier.width(155.dp),20,bold=true)
                    }
                    if(!wide && feed.route.page!="search") {
                        WideLabel("社区",Modifier.weight(1f),18,bold=true)
                        FeedButton("日榜",tag="community-page-3"){feed.section("rank")}
                        FeedButton("脚本",tag="community-page-2"){feed.section("scripts")}
                        IconButton({feed.go(SocialQuery("search"),true)},Modifier.size(34.dp)){Icon(AppIcons.Search,"搜索",Modifier.size(19.dp))}
                    } else {
                        FeedSearch(feed.search,{feed.search=it;if(it.isEmpty()&&feed.route.page=="search")feed.section("home")},
                            ::search,Modifier.weight(1f).widthIn(max=540.dp))
                    }
                    if(wide || rail) {
                        IconButton({feed.reload++},Modifier.size(36.dp)){Icon(AppIcons.Sync,"刷新",Modifier.size(18.dp),tint=c.Muted)}
                        FeedButton(if(feed.page.mine==null)"分享盈亏" else "管理分享",AppIcons.TrendingUp,soft=true,
                            tag="community-share"){feed.sharing=true}
                    }
                    IconButton(account,Modifier.size(34.dp)){Icon(AppIcons.Settings,"社区账户",Modifier.size(19.dp),tint=c.Muted)}
                    if(wide)Box(Modifier.clickable{feed.section("profile")}){AuthorAvatar(feed,feed.viewer,true)}
                }
                HorizontalDivider(color=c.Border)
                if(feed.loading)LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                if(feed.notice.isNotEmpty() || feed.hidden.isNotEmpty())Row(Modifier.fillMaxWidth().background(c.Selection).padding(horizontal=12.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    Text(feed.notice.ifBlank{"已隐藏这条动态"},Modifier.weight(1f),color=c.Ink,fontSize=13.sp)
                    if(feed.hidden.isNotEmpty())FeedButton("撤销"){
                        feed.change(scope,"hide",{put("item",feed.hidden);put("on",false)}){feed.hidden=""}
                    }
                    FeedButton("关闭"){feed.notice="";feed.hidden=""}
                }
                Row(Modifier.weight(1f).widthIn(max=1320.dp).fillMaxWidth().padding(start=gap,end=gap,top=gap),
                    horizontalArrangement=Arrangement.spacedBy(gap)) {
                    if(wide)CommunityNav(feed)
                    Column(Modifier.weight(1f)){FeedBody(feed,!wide,library)}
                    val detail=feed.details
                    if(wide && detail!=null && feed.page.studio)key(detail.item){DetailDialog(feed,detail,library,true)}
                    else if(wide)SideFeed(feed,account,library)
                }
                if(!wide&&!rail)MobileCommunityNav(feed,false)
            }
            if(rail&&!settings.landscapeLeft)MobileCommunityNav(feed,true)
        }
    }
    if(feed.preferences)FeedDialog("消息设置",{feed.preferences=false}){
        noticeTypes.forEach { (id,label) ->
            Row(verticalAlignment=Alignment.CenterVertically) {
                WideLabel(label,Modifier.weight(1f))
                Switch(id !in feed.page.muted,{on->
                    feed.change(scope,"silence",{put("kind",id);put("on",!on)})
                },enabled=!feed.sending)
            }
        }
    }
}

@Composable
internal fun PhaseHeader(feed:CommunityFeed) {
    val c=TradingColors
    val q=feed.route
    val scope=rememberCoroutineScope()
    Column(verticalArrangement=Arrangement.spacedBy(9.dp)) {
        if(q.page=="home") {
            Surface(shape=RoundedCornerShape(15.dp),border=BorderStroke(1.dp,c.Border),color=c.Surface) {
                Row(Modifier.fillMaxWidth().padding(12.dp),horizontalArrangement=Arrangement.spacedBy(9.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    AuthorAvatar(feed,feed.viewer,true)
                    WideLabel(if(feed.draft.isBlank()&&feed.photos.isEmpty())"分享你的交易想法…" else "继续编辑草稿…",
                        Modifier.weight(1f).clip(RoundedCornerShape(22.dp)).background(c.Shell).clickable{feed.write=true}
                            .padding(horizontal=14.dp,vertical=10.dp).testTag("social-prompt"),14,c.Muted)
                    FeedButton(if(feed.page.mine==null)"晒盈亏" else "管理分享",AppIcons.TrendingUp,soft=true,
                        tag="social-profit"){feed.sharing=true}
                }
            }
        } else Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            if(q.page in listOf("profile","search","item","blocked","admin","fans"))IconButton({
                feed.search="";feed.back()
            },Modifier.size(33.dp)){Icon(AppIcons.ArrowBack,"返回")}
            WideLabel(if(q.page=="search"&&q.query.isNotEmpty())"# "+q.query else sections[q.page].orEmpty(),
                Modifier.weight(1f),17,bold=true)
            if(q.page=="search" && q.query.isNotBlank() && q.query.length<=20) {
                val watching=q.query in feed.page.topics
                FeedButton(if(watching)"取消关注话题" else "关注话题",soft=true){
                    feed.change(scope,"watch",{put("topic",q.query);put("on",!watching)})
                }
            }
            if(q.page=="inbox") {
                FeedButton("全部已读",AppIcons.Check,enabled=feed.unread>0){
                    feed.change(scope,"seen",{put("id",0)})
                }
                IconButton({feed.preferences=true},Modifier.size(36.dp)){Icon(AppIcons.Tune,"消息设置")}
            }
            IconButton({feed.reload++},Modifier.size(32.dp)){Icon(AppIcons.Sync,"刷新",Modifier.size(17.dp),tint=c.Muted)}
        }
        val baseChoices=when(q.page){
            "home"->listOf("all" to "最新","recommended" to "推荐","popular" to "热门","photos" to "图片","notes" to "动态","pnl" to "盈亏")
            "profile"->listOf("all" to "动态","scripts" to "脚本","pnl" to "盈亏")+
                (if(q.author==feed.viewer)listOf("liked" to "赞过") else emptyList())
            "scripts"->listOf("all" to "最新","popular" to "热门")
            "following"->listOf("all" to "动态","people" to "关注列表")
            "admin"->listOf("all" to "待处理","handled" to "已处理")
            "rank"->listOf("all" to "全部","following" to "我关注的")
            "inbox"->listOf("all" to "全部")+noticeTypes.toList()
            else->emptyList()
        }
        val choices=baseChoices+if(feed.page.studio)when(q.page){
            "home"->listOf("reviews" to "交易复盘","charts" to "图表")
            "scripts"->listOf("rated" to "高分","creator" to "创作者中心")
            "profile"->if(q.author==feed.viewer)listOf("journal" to "我的复盘") else listOf("reviews" to "复盘")
            else->emptyList()
        } else emptyList()
        if(choices.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement=Arrangement.spacedBy(5.dp)) {
            choices.forEachIndexed { i,(id,label)->
                FeedButton(label,soft=(if(q.page=="inbox")feed.messageFilter else q.filter)==id,tag="social-filter-$i"){
                    if(q.page=="inbox"){ feed.messageFilter=id;feed.route=q.copy(query=if(id=="all")"" else id,offset=0) }
                    else feed.route=q.copy(filter=id,only=id=="following",offset=0)
                }
            }
        }
        if(feed.page.studio)StudioHeader(feed)
    }
}

@Composable
internal fun ModernProfile(feed:CommunityFeed) {
    val c=TradingColors
    val p=feed.page.profile
    if(p.name.isBlank())return
    val info=feed.page.profiles[p.name] ?: SocialProfile()
    val mine=p.name==feed.page.me.name
    val scope=rememberCoroutineScope()
    FeedCard {
        if(info.cover.isNotEmpty())CommunityPhoto(feed,info.cover,Modifier.fillMaxWidth().height(102.dp).clip(RoundedCornerShape(12.dp)))
        else Box(Modifier.fillMaxWidth().height(80.dp).clip(RoundedCornerShape(12.dp)).background(
            Brush.linearGradient(listOf(c.Accent.copy(alpha=.65f),c.Selection,c.Profit.copy(alpha=.28f)))))
        PersonRow(feed,p.name,"@"+p.name,p.following)
        if(feed.page.studio && feed.page.stats.personal.isNotEmpty()) {
            WideLabel("本月参榜记录 · "+if(feed.route.board=="live")"实盘" else "模拟考核",bold=true)
            feed.page.stats.personal.forEach { Performance(it) }
            FeedButton("切换账户组"){feed.route=feed.route.copy(board=if(feed.route.board=="live")"eval" else "live",offset=0)}
        } else if(feed.page.studio)FeedButton("查看另一账户组的月度记录"){feed.route=feed.route.copy(board=if(feed.route.board=="live")"eval" else "live",offset=0)}
        if(info.bio.isNotBlank()) Text(info.bio,color=c.Ink,fontSize=14.sp)
        if(info.symbols.isNotBlank()||info.style.isNotBlank())
            Text(listOf(info.symbols,info.style).filter{it.isNotBlank()}.joinToString("  ·  "),color=c.Accent,fontSize=13.sp)
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            FeedButton("${p.follows} 关注"){feed.go(SocialQuery("following",author=p.name,filter="people"),true)}
            FeedButton("${p.followers} 粉丝"){feed.go(SocialQuery("fans",author=p.name),true)}
            FeedButton("${p.scripts} 脚本"){feed.route=feed.route.copy(filter="scripts",offset=0)}
        }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            if(mine) {
                FeedButton("编辑资料",AppIcons.Edit,soft=true){feed.editing=true}
                FeedButton("我的收藏",AppIcons.Star){feed.section("saved")}
                FeedButton("我的屏蔽",AppIcons.VisibilityOff){feed.go(SocialQuery("blocked"),true)}
                if(feed.page.admin)FeedButton("社区管理",AppIcons.Rule){feed.go(SocialQuery("admin"),true)}
            } else {
                var confirm by remember(p.name){mutableStateOf(false)}
                FeedButton(if(confirm)"确认屏蔽并取消互相关注" else "屏蔽用户",AppIcons.VisibilityOff,action=if (confirm) FeedAction.DESTRUCTIVE else FeedAction.WARNING){
                    if(confirm)feed.change(scope,"block",{put("author",p.name);put("on",true)}){feed.section("home")}
                    else confirm=true
                }
            }
        }
    }
}

internal fun LazyListScope.phaseItems(feed:CommunityFeed) {
    val page=feed.page
    when(feed.route.page){
        "inbox"->{
            val rows=page.messages.filter{feed.messageFilter=="all" || feed.messageFilter==it.kind}
            if(rows.isEmpty()&&!feed.loading)item { FeedCard { WideLabel("暂无消息") } }
            items(rows,key={"message-${it.id}"}){n->
                val scope=rememberCoroutineScope()
                val what=when(n.kind){
                    "follow"->"关注了你"
                    "comment"->"评论了你的内容"
                    "like"->"赞了你的内容"
                    "script"->"发布了 Pine 脚本"
                    else->"社区管理状态已更新"
                }
                FeedCard(Modifier.clickable {
                    feed.change(scope,"seen",{put("id",n.id)}){
                        if(n.item.isNotBlank())feed.go(SocialQuery("item",query=n.item),true)
                        else if(n.kind!="system")feed.go(SocialQuery("profile",author=n.author),true)
                    }
                }) {
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)){
                        AuthorAvatar(feed,n.author,true)
                        Column(Modifier.weight(1f)) {
                            Text("@${n.author}  $what",color=TradingColors.Ink,fontSize=14.sp)
                            WideLabel(moment(n.stamp),size=12,color=TradingColors.Muted)
                        }
                        if(!n.seen)Box(Modifier.size(8.dp).background(TradingColors.Accent,CircleShape))
                    }
                }
            }
        }
        "blocked"->{
            if(page.blocked.isEmpty()&&!feed.loading)item {FeedCard{ WideLabel("暂无屏蔽用户") }}
            items(page.blocked,key={"blocked-$it"}){name->
                val scope=rememberCoroutineScope()
                FeedCard { Row(verticalAlignment=Alignment.CenterVertically) {
                    WideLabel("@"+name,Modifier.weight(1f))
                    FeedButton("解除屏蔽",soft=true){
                        feed.change(scope,"block",{put("author",name);put("on",false)})
                    }
                } }
            }
        }
        "admin"->{
            if(page.reports.isEmpty()&&!feed.loading)item {FeedCard{ WideLabel("暂无举报记录") }}
            items(page.reports,key={"report-${it.id}"}){r->
                val scope=rememberCoroutineScope()
                var confirm by remember(r.id){mutableStateOf("")}
                FeedCard {
                    WideLabel("@${r.author} · ${moment(r.stamp)}",color=TradingColors.Muted)
                    Text(r.body,color=TradingColors.Ink)
                    Text("举报原因  ${r.reason}",color=TradingColors.Loss)
                    val decisions=mapOf("dismiss" to "忽略","remove" to "移除内容","mute" to "停用社区","restore" to "恢复社区")
                    if(r.decision.isNotBlank())WideLabel("处理结果  "+decisions[r.decision],color=TradingColors.Muted)
                    Row(Modifier.horizontalScroll(rememberScrollState())){
                        decisions.filterKeys { k->if(r.decision.isEmpty()) k!="restore" && (k!="remove"||!r.item.startsWith('s'))
                            else r.decision=="mute" && k=="restore" }.forEach{ (action,label)->
                            FeedButton((if(confirm==action)"确认" else "")+label,soft=confirm==action,
                                action=when {
                                    action!="remove" && action!="mute" -> FeedAction.NORMAL
                                    confirm==action -> FeedAction.DESTRUCTIVE
                                    else -> FeedAction.WARNING
                                }){
                                if(confirm==action)feed.change(scope,"moderate",{put("id",r.id);put("decision",action)})
                                else confirm=action
                            }
                        }
                    }
                }
            }
        }
        "fans"->if(page.people.isEmpty()&&!feed.loading)item{ FeedCard{WideLabel("暂无粉丝")} }
    }
}
