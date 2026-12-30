package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class StudioDraft(val body:String="",val tags:String="",val photos:List<String> = emptyList(),
    val privacy:String="self",val quote:String="",val edit:String="",val card:CommunityCard=CommunityCard()) {
    val empty get()=body.isBlank() && tags.isBlank() && photos.isEmpty() && quote.isEmpty() && edit.isEmpty() && card.kind=="note"
}

internal fun CommunityFeed.snapshot()=StudioDraft(draft,tags,photos,privacy,quote,editId,card)
internal fun CommunityFeed.restoreDraft(d:StudioDraft=StudioDraft()) {
    tradeReport=null;disclosure=ReportPrivacy()
    draft=d.body;tags=d.tags;photos=if(d.edit.isEmpty())emptyList() else d.photos
    privacy=d.privacy;quote=d.quote;editId=d.edit;card=d.card;original=null
}

internal fun CommunityFeed.composeDraft(value:StudioDraft,raw:CommunityCard?=null) {
    if(!snapshot().empty) {
        notice="已有未发布的草稿，请先发布或清空草稿"
        write=true
        return
    }
    restoreDraft(value)
    original=raw
    write=true
}

@Composable
internal fun StudioSession(feed:CommunityFeed,runtime:TradingRuntime,bridge:CommunityBridge?) {
    val owner=feed.page.me.name
    if(owner.isEmpty()||!feed.page.studio)return
    DisposableEffect(feed,owner) {
        if(!feed.draftsLoaded) {
            if(feed.snapshot().empty)runCatching {
                runtime.communityDraft(owner)?.let {
                    val saved=Json.decodeFromString<StudioDraft>(it)
                    feed.restoreDraft(if(saved.edit.isNotEmpty())saved else saved.copy(card=CommunityCard(),photos=emptyList()))
                }
            }.onFailure { feed.notice="本机草稿读取失败" }
            feed.draftsLoaded=true
        }
        onDispose { saveDraft(feed,runtime,owner) }
    }
    val state=feed.snapshot()
    LaunchedEffect(state,feed.write) {
        if(feed.write)delay(550)
        saveDraft(feed,runtime,owner)
    }
    val request=bridge?.historyRequest
    LaunchedEffect(request,feed.write,feed.page.tradeImages) {
        if(request!=null && !feed.write) {
            bridge.historyRequest=null
            if(!feed.snapshot().empty) {
                feed.notice="请先处理当前草稿，可在草稿中重新选择交易历史"
                feed.write=true
            } else {
                runCatching {
                    require(feed.page.tradeImages==1)
                    val book=requireNotNull(reportBook(runtime,request.broker,request.account))
                    val row=request.trade
                    require(book.rows.contains(row))
                    feed.attach(book.select(ReportMode.SINGLE,reportDay(row.closedAtMs),setOf(row.id),
                        request.frame.takeIf { it in reportFrames }?:Timeframe.M5))
                    feed.write=true
                }.onFailure { feed.notice=if(feed.page.tradeImages!=1)"请先升级交易复盘服务" else "无法匹配该笔平仓，检查账户、方向及合约规格" }
            }
        }
    }
    val raw=bridge?.pending
    LaunchedEffect(raw,feed.write) {
        if(raw!=null && !feed.write) {
            if(raw.kind=="chart" && raw.bars.isEmpty()) {
                feed.notice="暂无可分享的 K 线，请等待行情加载"
                bridge.pending=null
            } else if(feed.snapshot().empty) {
                feed.composeDraft(StudioDraft(card=raw.redacted(),tags=raw.symbol.removePrefix("@").take(20)),raw)
                bridge.pending=null
            } else feed.pending=raw
        }
    }
    if(feed.pending!=null) FeedDialog("已有草稿",{feed.pending=null;bridge?.pending=null}) {
        Text("当前社区账户还有未发布的内容。继续原草稿会取消这次分享。")
        FeedButton("继续原草稿",action=FeedAction.SECONDARY) { feed.pending=null;bridge?.pending=null;feed.write=true }
        FeedButton("丢弃原草稿并预览新分享",soft=true,action=FeedAction.DESTRUCTIVE) {
            val next=feed.pending ?: return@FeedButton
            feed.pending=null;bridge?.pending=null;feed.restoreDraft()
            feed.composeDraft(StudioDraft(card=next.redacted(),tags=next.symbol.removePrefix("@").take(20)),next)
        }
    }
}

private fun saveDraft(feed:CommunityFeed,runtime:TradingRuntime,owner:String) {
    val d=feed.snapshot()
    // Explicitly revealed review fields and overlays are never retained across restarts.
    runCatching {
        val safe=if(d.edit.isEmpty())d.copy(photos=emptyList(),card=CommunityCard()) else d.copy(card=d.card.redacted())
        runtime.communityDraft(owner,if(safe.empty)"" else Json.encodeToString(safe))
    }.onFailure { if(!d.empty)feed.notice="未能保存本机草稿" }
}

@Composable
internal fun StudioHeader(feed:CommunityFeed) {
    val q=feed.route
    val scope=rememberCoroutineScope()
    if(q.page=="home" || q.page=="scripts") {
        val defaults=listOf("MNQ","NQ","MES","ES","MGC","GC","MCL","CL")
        val symbols=(listOf("")+feed.watch.map { it.removePrefix("@") }.filter { it.length in 1..20 }+defaults).distinct()
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(4.dp)){
            symbols.forEach { s->FeedButton(s.ifEmpty { "全部品种" },soft=q.symbol==s){
                feed.route=q.copy(symbol=s,offset=0)
            } }
        }
        if(q.page=="home" && feed.page.hot.isNotEmpty())Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically){
            WideLabel("热门话题",size=12,color=TradingColors.Muted)
            feed.page.hot.forEach { t-> FeedButton("#"+t){feed.go(SocialQuery("search",query=t),true);feed.search=t} }
        }
    }
    if(q.page=="rank") {
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            listOf("" to "日榜","week" to "周榜","month" to "月榜","stable" to "稳定性","streak" to "连胜","reviews" to "优质复盘").forEach { (id,title)->
                FeedButton(title,soft=q.period==id) {feed.route=q.copy(period=id,offset=0,ago=0)}
            }
        }
    }
    if(q.page=="scripts" && q.filter=="creator") {
        val s=feed.page.stats
        WideLabel("我的指标  ${s.scripts}    ·    使用  ${s.uses}    ·    收藏  ${s.saves}    ·    待处理  ${s.requests}",size=13)
    }
    if(q.page=="profile" && q.author==feed.viewer) {
        var confirm by remember { mutableStateOf(false) }
        FeedButton(if(confirm)"确认删除全部历史榜单记录" else "清除我的历史参榜数据",action=if (confirm) FeedAction.DESTRUCTIVE else FeedAction.WARNING,enabled=!feed.sending) {
            if(confirm)feed.change(scope,"forgetStats"){ confirm=false;feed.notice="已清除历史参榜数据" }
            else confirm=true
        }
    }
}

@Composable
internal fun Gallery(feed:CommunityFeed) {
    val ids=feed.gallery.takeIf { feed.preview in it } ?: listOf(feed.preview)
    val pager=rememberPagerState(ids.indexOf(feed.preview).coerceAtLeast(0)){ids.size}
    val scope=rememberCoroutineScope()
    var zoom by remember(pager.currentPage){mutableFloatStateOf(1f)}
    Box(Modifier.fillMaxSize()) {
        HorizontalPager(pager,Modifier.fillMaxSize(),userScrollEnabled=zoom==1f) { i->
            var pan by remember(i,pager.currentPage){mutableStateOf(Offset.Zero)}
            Box(Modifier.fillMaxSize().pointerInput(i){detectTapGestures(onDoubleTap={
                zoom=if(zoom==1f)2.5f else 1f;pan=Offset.Zero
            })}.transformable(rememberTransformableState { scale:Float,delta:Offset,_:Float->
                zoom=(zoom*scale).coerceIn(1f,5f);pan=if(zoom==1f)Offset.Zero else pan+delta
            },canPan={zoom>1f})) {
                CommunityPhoto(feed,ids[i],Modifier.fillMaxSize().graphicsLayer {
                    if(i==pager.currentPage){
                        scaleX=zoom;scaleY=zoom
                        val dx=size.width*(zoom-1)/2;val dy=size.height*(zoom-1)/2
                        translationX=pan.x.coerceIn(-dx,dx);translationY=pan.y.coerceIn(-dy,dy)
                    }
                },full=true,open=false)
            }
        }
        Row(Modifier.align(Alignment.BottomCenter).padding(12.dp).background(TradingColors.Surface,RoundedCornerShape(12.dp)),
            verticalAlignment=Alignment.CenterVertically) {
            FeedButton("上一张",enabled=pager.currentPage>0){scope.launch{pager.animateScrollToPage(pager.currentPage-1)}}
            FeedButton("${pager.currentPage+1} / ${ids.size} · ${(zoom*100).toInt()}%"){zoom=if(zoom==1f)2f else 1f}
            FeedButton("下一张",enabled=pager.currentPage<ids.lastIndex){scope.launch{pager.animateScrollToPage(pager.currentPage+1)}}
        }
    }
}

@Composable
internal fun Discussion(feed:CommunityFeed,p:SocialPost) {
    val scope=rememberCoroutineScope()
    val c=TradingColors
    var comment by remember { mutableStateOf("") }
    var parent by remember { mutableStateOf<SocialReply?>(null) }
    Row(verticalAlignment=Alignment.CenterVertically) {
        WideLabel("评论 ${p.replies}",Modifier.weight(1f),bold=true)
        listOf(false,true).forEach { hot->FeedButton(if(hot)"热门" else "最新",soft=feed.hotReplies==hot,enabled=!feed.sending){
            feed.hotReplies=hot;feed.discussion(scope,p.item)
        } }
    }
    feed.replies.forEach { r->
        Column(Modifier.fillMaxWidth().padding(start=if(r.parent!=0L)18.dp else 0.dp)) {
            val who=(if(r.pinned)"置顶 · " else "")+"@"+r.author+if(r.target.isEmpty())"" else "  回复 @"+r.target
            WideLabel(who,Modifier.clickable {feed.go(SocialQuery("profile",r.author),true)},13,c.Accent,true)
            Text(r.body,color=c.Ink,fontSize=14.sp)
            if(r.photo.isNotBlank())CommunityPhoto(feed,r.photo,Modifier.size(112.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically){
                FeedButton("回复"){parent=r}
                FeedButton("赞 ${r.likes}",soft=r.liked,enabled=!feed.sending){
                    feed.discussion(scope,p.item,"react",fields={put("id",r.id);put("on",!r.liked)})
                }
                if(p.author==feed.viewer)FeedButton(if(r.pinned)"取消置顶" else "置顶",enabled=!feed.sending) {
                    feed.discussion(scope,p.item,"pinReply",fields={put("id",r.id);put("on",!r.pinned)})
                }
                if(r.author!=feed.viewer)FeedButton("举报"){feed.report=p.item to r.id}
                WideLabel(moment(r.stamp),size=11,color=c.Muted)
            }
        }
    }
    if(feed.moreReplies)FeedButton("更多评论",enabled=!feed.sending){feed.discussion(scope,p.item,offset=feed.replies.size)}
    parent?.let { FeedButton("回复 @"+it.author+"  ×",soft=true){parent=null} }
    OutlinedTextField(comment,{comment=it.take(200)},Modifier.fillMaxWidth(),placeholder={Text("写下评论，可 @ 用户名")},singleLine=true)
    Row {
        FeedButton("发送评论",AppIcons.Send,soft=true,enabled=!feed.sending&&!feed.uploading&&comment.isNotBlank()){
            feed.discussion(scope,p.item,"comment",fields={
                put("body",comment.trim());put("parent",parent?.id?:0L)
            }){ comment="";parent=null }
        }
    }
}
