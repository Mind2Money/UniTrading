package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.chart.drawing.decodeDrawingImage
import com.unitrading.chart.drawing.rememberDrawingImagePicker
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import kotlin.time.TimeSource

/** Cache only thumbnail bytes, scoped to one authenticated tab. Never retain full pictures on disk. */
internal class SocialImages(private val api:CommunityPine,private val epoch:Long) {
    private val gate=Semaphore(3)
    private val cache=linkedMapOf<String,Pair<kotlin.time.TimeMark,ByteArray>>()
    private var bytes=0
    suspend fun load(id:String,full:Boolean):ImageBitmap=gate.withPermit {
        check(api.session()==epoch)
        val cached=if(full)null else cache[id]?.takeIf { it.first.elapsedNow().inWholeSeconds<60 }?.second
        val raw=cached ?: api.media(epoch,buildJsonObject {
            put("id",id);put("size",if(full)"full" else "thumb")
        }.toString().encodeToByteArray())
        check(raw.size in 2..(4*1024*1024) && raw.first()==(-1).toByte() && raw[1]==(-40).toByte())
        val image=withContext(Dispatchers.Default){decodeDrawingImage(raw)}
        check(api.session()==epoch)
        if(!full && cached==null) {
            bytes-=cache.remove(id)?.second?.size ?: 0
            cache[id]=TimeSource.Monotonic.markNow() to raw
            bytes+=raw.size
            while(bytes>8*1024*1024 || cache.size>120) bytes-=cache.remove(cache.keys.first())!!.second.size
        }
        image
    }
}

@Composable
internal fun CommunityPhoto(feed:CommunityFeed,id:String,modifier:Modifier,full:Boolean=false,open:Boolean=true,group:List<String> = emptyList()) {
    var retry by remember(id){mutableIntStateOf(0)}
    var failed by remember(feed,id){mutableStateOf(false)}
    var image by remember(feed,id){mutableStateOf<ImageBitmap?>(null)}
    LaunchedEffect(feed,id,full,retry) {
        failed=false
        try { image=feed.images.load(id,full) }
        catch(e:CancellationException){throw e}
        catch(_:Exception){failed=true}
    }
    Box(modifier.background(TradingColors.Shell).then(when {
        failed -> Modifier.clickable { retry++ }
        open -> Modifier.clickable { feed.gallery=group;feed.preview=id }
        else -> Modifier
    }),contentAlignment=Alignment.Center) {
        val photo=image
        when {
            photo!=null -> Image(photo,"社区图片",Modifier.fillMaxSize(),contentScale=if(full) ContentScale.Fit else ContentScale.Crop)
            failed -> Icon(AppIcons.Sync,"重试",Modifier.size(18.dp),tint=TradingColors.Muted)
            else -> CircularProgressIndicator(Modifier.size(16.dp),strokeWidth=2.dp)
        }
    }
}

@Composable
internal fun AuthorAvatar(feed:CommunityFeed,name:String,small:Boolean=false) {
    val avatar=feed.page.profiles[name]?.avatar.orEmpty()
    if(avatar.isEmpty()) Avatar(name,small)
    else CommunityPhoto(feed,avatar,Modifier.size(if(small)32.dp else 42.dp).clip(CircleShape),open=false)
}

private val privacyChoices=listOf("public","followers","self")
private val privacyText=listOf("公开","仅关注者","仅自己")
internal fun privacyLabel(key:String)=privacyText.getOrNull(privacyChoices.indexOf(key)) ?: ""

@Composable
private fun Pictures(feed:CommunityFeed,photos:List<String>) {
    photos.chunked(2).forEach { row ->
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            row.forEach { id ->
                Box(Modifier.weight(1f)) {
                    CommunityPhoto(feed,id,Modifier.fillMaxWidth().heightIn(max=320.dp)
                        .aspectRatio(if(photos.size==1)1.88f else 1.5f).clip(RoundedCornerShape(11.dp)),group=photos)
                }
            }
            if(row.size==1 && photos.size>1)Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
internal fun NoteBody(feed:CommunityFeed,p:SocialPost,expanded:Boolean=false) {
    if(p.card.kind=="review" && p.photos.isNotEmpty() && p.card.prices.isEmpty() && p.card.pnl.isEmpty()) {
        val label=when(p.card.side) {
            "每日战报"->"每日战报"
            "多笔复盘"->p.card.symbol+" · 多笔复盘"
            else->p.card.symbol+" · 单笔复盘"
        }
        WideLabel(listOf(label,p.card.strategy,"未经券商核验").filter { it.isNotBlank() }.joinToString(" · "),size=13)
    } else CardPreview(p.card)
    if(p.quote.isNotEmpty())FeedButton("引用动态  ·  "+p.quote,AppIcons.Link,soft=true){
        feed.go(SocialQuery("item",query=p.quote),true)
    }
    if(p.body.isNotBlank())Text(p.body,color=TradingColors.Ink,fontSize=15.sp,lineHeight=23.sp,
        maxLines=if(expanded)Int.MAX_VALUE else 6,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    if(p.topics.isNotEmpty())Row(Modifier.horizontalScroll(rememberScrollState())) {
        p.topics.forEach { t -> FeedButton("#$t",soft=true) {
            feed.details=null;feed.search="#$t";feed.go(SocialQuery("search",query=t),true)
        }; Spacer(Modifier.width(5.dp)) }
    }
    Pictures(feed,p.photos)
}

@Composable
private fun Composer(feed:CommunityFeed) {
    val scope=rememberCoroutineScope()
    var picking by remember(feed.reportContext) { mutableStateOf<ReportBook?>(null) }
    val preview=reportPreview(feed)
    picking?.let { book-> TradePicker(feed,book){picking=null}; return }
    val tags=feed.tags.split(Regex("[#，,、\\s]+")).filter { it.isNotBlank() }.distinct()
    val valid=tags.size<=5 && tags.all { it.length<=20 }
    val close={if(!feed.uploading && !feed.sending)feed.write=false}
    var clear by remember { mutableStateOf(false) }
    val title=when {feed.editId.isNotEmpty()->"编辑动态";feed.card.kind=="review"->"发布复盘";feed.card.kind=="chart"->"分享图表";else->"发布动态"}
    FeedDialog(title,close,{
        if(feed.page.studio)FeedButton(if(clear)"确认清空" else "清空",action=if (clear) FeedAction.DESTRUCTIVE else FeedAction.WARNING,enabled=!feed.uploading&&!feed.sending) {
            if(clear){feed.restoreDraft();close()} else clear=true
        }
        FeedButton("保留草稿",action=FeedAction.SECONDARY,enabled=!feed.uploading,click=close)
        FeedButton("发布",AppIcons.Send,primary=true,tag="social-publish",
            enabled=valid && (feed.tradeReport==null || preview!=null) && !feed.uploading && !feed.sending && (feed.draft.isNotBlank()||feed.photos.isNotEmpty()||feed.card.kind!="note")) {
            val request=buildJsonObject {
                put("op",if(feed.editId.isEmpty())"post" else "edit")
                if(feed.page.studio){
                    if(feed.editId.isNotBlank())put("item",feed.editId)
                    put("card",Json.encodeToJsonElement(feed.card));put("quote",feed.quote)
                }
                put("body",feed.draft);put("visibility",feed.privacy)
                putJsonArray("topics"){tags.forEach{add(it)}}
                putJsonArray("photos"){feed.photos.forEach{add(it)}}
            }
            feed.publish(scope,request,preview) {
                feed.restoreDraft(StudioDraft(privacy=if(feed.page.studio)"self" else "public"))
                feed.write=false;feed.search="";feed.go(SocialQuery())
            }
        }
    }) {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            AuthorAvatar(feed,feed.viewer,true)
            CompactOptions(privacyText,privacyChoices.indexOf(feed.privacy),"social-privacy"){feed.privacy=privacyChoices[it]}
        }
        if(feed.page.studio) {
            if(feed.quote.isNotEmpty())FeedButton("引用 "+feed.quote+"  ×"){feed.quote=""}
            if(feed.tradeReport!=null)OutlinedTextField(feed.card.strategy,{feed.card=feed.card.copy(strategy=it.take(40))},
                Modifier.fillMaxWidth(),label={Text("策略标签")},singleLine=true)
            if(feed.tradeReport!=null) ReportOptions(feed,preview)
            else if(feed.photos.isEmpty())CardPreview(feed.card)
        }
        OutlinedTextField(feed.draft,{ feed.draft=it.take(1000) },Modifier.fillMaxWidth().testTag("social-body"),
            placeholder={Text(if(feed.card.kind=="review")"入场逻辑、执行偏差、下次如何改进…" else "分享你的交易想法…")},minLines=4,maxLines=10,shape=RoundedCornerShape(14.dp))
        WideLabel("${feed.draft.length} / 1000",size=12,color=TradingColors.Muted)
        Pictures(feed,feed.photos)
        if(feed.editId.isEmpty() && feed.renderer!=null)FeedButton(if(feed.uploading)"正在上传…" else "从交易历史添加图片",
            AppIcons.Add,soft=true,enabled=!feed.uploading && !feed.sending,tag="report-history") {
            val book=runCatching { feed.reportBookSource() }.getOrNull()
            when {
                feed.page.tradeImages!=1 -> feed.notice="请先升级交易复盘服务"
                book==null -> feed.notice="仅支持 Tradovate 或 Rithmic 子账户的美元平仓记录"
                book.rows.isEmpty() -> feed.notice="当前子账户暂无平仓记录"
                else -> picking=book
            }
        }
        OutlinedTextField(feed.tags,{feed.tags=it.take(110)},Modifier.fillMaxWidth(),singleLine=true,
            placeholder={Text("#话题，例如 MNQ、交易心理")},isError=!valid)
        if(!valid)Text("最多 5 个话题，每个不超过 20 个字",color=TradingColors.Loss)
        if(feed.tradeReport!=null)Text("仅在确认发布时上传预览图。重启后需重新选择交易记录。",fontSize=12.sp,color=TradingColors.Muted)
        if(feed.notice.isNotBlank())Text(feed.notice,color=TradingColors.Loss)
    }
}

@Composable
private fun ProfileEditor(feed:CommunityFeed) {
    val info=feed.page.profiles[feed.viewer] ?: SocialProfile()
    var nick by remember{mutableStateOf(info.nick)}
    var bio by remember{mutableStateOf(info.bio)}
    var symbols by remember{mutableStateOf(info.symbols)}
    var style by remember{mutableStateOf(info.style)}
    var avatar by remember{mutableStateOf(info.avatar)}
    var cover by remember{mutableStateOf(info.cover)}
    var forAvatar by remember{mutableStateOf(false)}
    val scope=rememberCoroutineScope()
    val picker=rememberDrawingImagePicker { bytes->
        if(bytes!=null)feed.upload(scope,bytes){if(forAvatar)avatar=it else cover=it}
    }
    FeedDialog("编辑资料",{feed.editing=false},{
        FeedButton("保存",primary=true,enabled=!feed.uploading&&!feed.sending) {
            feed.change(scope,"profile",{
                put("nick",nick.trim());put("bio",bio.trim());put("symbols",symbols);put("style",style)
                if(avatar!=info.avatar)put("avatar",avatar)
                if(cover!=info.cover)put("cover",cover)
            }) {feed.editing=false}
        }
    }) {
        if(cover.isNotBlank())CommunityPhoto(feed,cover,Modifier.fillMaxWidth().height(104.dp).clip(RoundedCornerShape(10.dp)))
        Row(verticalAlignment=Alignment.CenterVertically) {
            if(avatar.isNotBlank())CommunityPhoto(feed,avatar,Modifier.size(48.dp).clip(CircleShape))
            FeedButton("更换头像",enabled=!feed.uploading){forAvatar=true;picker()}
            FeedButton("更换封面",enabled=!feed.uploading){forAvatar=false;picker()}
        }
        if(feed.uploading)LinearProgressIndicator(Modifier.fillMaxWidth())
        OutlinedTextField(nick,{nick=it.take(24)},Modifier.fillMaxWidth(),singleLine=true,label={Text("昵称")})
        OutlinedTextField(bio,{bio=it.take(140)},Modifier.fillMaxWidth(),label={Text("个人简介")},maxLines=4)
        OutlinedTextField(symbols,{symbols=it.take(60)},Modifier.fillMaxWidth(),singleLine=true,label={Text("交易品种")})
        OutlinedTextField(style,{style=it.take(60)},Modifier.fillMaxWidth(),singleLine=true,label={Text("交易风格")})
        if(feed.notice.isNotEmpty())Text(feed.notice,color=TradingColors.Loss)
    }
}

@Composable
private fun NoteMenu(feed:CommunityFeed,p:SocialPost) {
    val scope=rememberCoroutineScope()
    val own=p.author==feed.page.me.name
    var confirm by remember {mutableStateOf(false)}
    val done={feed.modal=null}
    FeedDialog("动态操作",done) {
        if(feed.page.studio && (p.script || p.notePost && p.visibility=="public"))
            FeedButton("引用到新动态",AppIcons.Link){
                done();feed.composeDraft(StudioDraft(quote=p.item))
            }
        if(own && p.notePost) {
            if(feed.page.studio)FeedButton("编辑动态",AppIcons.Edit){
                done();feed.composeDraft(StudioDraft(p.body,p.topics.joinToString(" "),p.photos,p.visibility,p.quote,p.item,p.card))
            }
            FeedButton(if(p.pinned)"取消主页置顶" else "在主页置顶",AppIcons.Star){
                feed.change(scope,"pin",{put("item",p.item);put("on",!p.pinned)},done)
            }
            WideLabel("可见范围",bold=true)
            CompactOptions(privacyText,privacyChoices.indexOf(p.visibility),"post-visibility"){
                feed.change(scope,"visibility",{put("item",p.item);put("visibility",privacyChoices[it])},done)
            }
            FeedButton(if(confirm)"确认删除这条动态" else "删除动态",AppIcons.Delete,soft=confirm,action=if (confirm) FeedAction.DESTRUCTIVE else FeedAction.WARNING) {
                if(confirm)feed.change(scope,"remove",{put("item",p.item)},done) else confirm=true
            }
        }
        if(!own) {
            FeedButton("隐藏这条动态",AppIcons.VisibilityOff){
                feed.change(scope,"hide",{put("item",p.item);put("on",true)}){feed.hidden=p.item;done()}
            }
            FeedButton(if(confirm)"确认屏蔽并取消互相关注" else "屏蔽 @"+p.author,AppIcons.RemoveCircle,action=if (confirm) FeedAction.DESTRUCTIVE else FeedAction.WARNING) {
                if(confirm)feed.change(scope,"block",{put("author",p.author);put("on",true)}){
                    if(feed.route.page=="profile")feed.go(SocialQuery())
                    done()
                } else confirm=true
            }
            FeedButton("举报",AppIcons.ErrorOutline){done();feed.report=p.item to 0L}
        }
        if(feed.notice.isNotBlank())Text(feed.notice,color=TradingColors.Loss)
    }
}

@Composable
internal fun CommunityOverlays(feed:CommunityFeed) {
    val scope=rememberCoroutineScope()
    if(feed.write)Composer(feed)
    if(feed.editing)ProfileEditor(feed)
    feed.modal?.let { NoteMenu(feed,it) }
    feed.report?.let { (item,comment) ->
        var reason by remember { mutableStateOf("") }
        FeedDialog("举报内容",{feed.report=null},{
            FeedButton("提交举报",primary=true,enabled=reason.isNotBlank()&&!feed.sending){
                feed.change(scope,"report",{put("item",item);put("reason",reason);if(comment>0)put("comment",comment)}) {
                    feed.report=null;feed.notice="举报已送交管理员"
                }
            }
        }) {
            OutlinedTextField(reason,{reason=it.take(120)},Modifier.fillMaxWidth(),label={Text("请描述具体问题")},minLines=3)
        }
    }
    if(feed.preview.isNotEmpty())Dialog({feed.preview=""},properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black).safeDrawingPadding()) {
            Gallery(feed)
            IconButton({feed.preview=""},Modifier.align(Alignment.TopEnd).padding(12.dp).background(TradingColors.Surface,CircleShape)){
                Icon(AppIcons.Close,"关闭图片")
            }
        }
    }
}
