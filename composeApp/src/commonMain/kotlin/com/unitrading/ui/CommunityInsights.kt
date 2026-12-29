package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.broker.*
import com.unitrading.chart.drawing.rememberDrawingImagePicker
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable internal data class ScriptInfo(
    val description:String="",val manual:String="",val params:String="",val frames:String="",
    val symbols:String="",val version:String="",val changes:String="",val cover:String="",
    val previous:String="",val next:String="",val users:Int=0,val saves:Int=0,val votes:Int=0,
    val rating:Double=0.0,val mine:Int=0,val requested:Boolean=false,val applicants:List<String> = emptyList()
)
@Serializable internal data class HistoryRow(
    val author:String,val place:Int=0,val amount:Long=0,val days:Int=0,val wins:Int=0,
    val streak:Int=0,val drawdown:Long=0,val curve:List<Long> = emptyList(),val dates:List<String> = emptyList()
)
@Serializable internal data class CommunityStats(
    val scripts:Int=0,val saves:Int=0,val uses:Int=0,val requests:Int=0,
    val period:String="",val rows:List<HistoryRow> = emptyList(),val personal:List<HistoryRow> = emptyList()
)

@Composable
internal fun IndicatorInfo(feed:CommunityFeed,p:SocialPost,detail:Boolean) {
    val s=p.indicator
    val c=TradingColors
    val scope=rememberCoroutineScope()
    val owner=p.author==feed.viewer
    if(s.cover.isNotBlank())CommunityPhoto(feed,s.cover,Modifier.fillMaxWidth().height(154.dp).clip(RoundedCornerShape(10.dp)))
    if(s.description.isNotBlank())Text(s.description,color=c.Ink,fontSize=14.sp,maxLines=if(detail)30 else 3)
    val stars=if(s.votes>0)"★ ${s.rating}  (${s.votes})" else "暂无评分"
    WideLabel(listOf(s.version,stars,"${s.users} 人使用","${s.saves} 收藏").filter { it.isNotEmpty() }.joinToString("  ·  "),size=12,color=c.Muted)
    if(!detail)return
    listOf("适用品种" to s.symbols,"推荐周期" to s.frames,"参数说明" to s.params,
        "使用方法" to s.manual,"更新记录" to s.changes).forEach { (label,value)->
        if(value.isNotBlank()){WideLabel(label,bold=true);Text(value,color=c.Ink,fontSize=14.sp)}
    }
    Row {
        listOf("上一版本" to s.previous,"新版本" to s.next).forEach { (name,id)->
            if(id.isNotBlank())FeedButton(name+" · "+id,soft=true){feed.go(SocialQuery("item",query=id),true)}
        }
    }
    if(!owner) {
        if(p.access=="invite"&&!p.allowed)FeedButton(if(s.requested)"已申请授权" else "申请使用",soft=true,enabled=!s.requested&&!feed.sending) {
            feed.change(scope,"requestAccess",{put("item",p.item)})
        } else Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
            WideLabel("我的评分",size=13)
            (1..5).forEach { i->FeedButton(i.toString(),if(i<=s.mine)AppIcons.Star else AppIcons.StarBorder,
                soft=i==s.mine,enabled=!feed.sending){feed.change(scope,"rate",{put("item",p.item);put("score",i)})} }
        }
        return
    }
    var edit by remember { mutableStateOf(false) }
    FeedButton("编辑指标介绍",AppIcons.Edit,soft=true){edit=true}
    if(edit)IndicatorEditor(feed,p){edit=false}
    s.applicants.forEach { user->
        Row(verticalAlignment=Alignment.CenterVertically){
            WideLabel("@"+user,Modifier.weight(1f))
            FeedButton("授权 30 天",enabled=!feed.sending) {
                feed.sending=true
                scope.launch {
                    try {
                        feed.api.change(feed.epoch,Listing(p.id,p.title,true,p.access,p.author,true),user,30)
                        feed.reload++
                    } catch(e:CancellationException){throw e}
                    catch(_:Exception){feed.notice="授权失败，请在指标库检查授权名单"}
                    finally { feed.sending=false }
                }
            }
            FeedButton("拒绝",enabled=!feed.sending) {
                feed.change(scope,"decline",{put("item",p.item);put("author",user)})
            }
        }
    }
}

@Composable
private fun IndicatorEditor(feed:CommunityFeed,p:SocialPost,close:()->Unit) {
    val scope=rememberCoroutineScope()
    var s by remember { mutableStateOf(p.indicator) }
    val picker=rememberDrawingImagePicker { bytes->if(bytes!=null)feed.upload(scope,bytes){s=s.copy(cover=it)} }
    FeedDialog("指标介绍 · "+p.title,close,{
        FeedButton("保存介绍",primary=true,enabled=!feed.uploading&&!feed.sending){
            feed.change(scope,"scriptInfo",{
                put("item",p.item);put("description",s.description);put("manual",s.manual)
                put("params",s.params);put("symbols",s.symbols);put("frames",s.frames)
                put("version",s.version);put("changes",s.changes);put("cover",s.cover);put("previous",s.previous)
            },close)
        }
    }) {
        if(s.cover.isNotBlank())CommunityPhoto(feed,s.cover,Modifier.fillMaxWidth().height(110.dp))
        Row {
            FeedButton("上传封面",soft=true,enabled=!feed.uploading,click=picker)
            if(s.cover.isNotBlank())FeedButton("移除封面",action=FeedAction.WARNING){s=s.copy(cover="")}
        }
        @Composable fun field(title:String,text:String,max:Int,set:(String)->Unit) {
            OutlinedTextField(text,{set(it.take(max))},Modifier.fillMaxWidth(),label={Text(title)},singleLine=max<=120,maxLines=if(max<=120)1 else 5)
        }
        field("简介",s.description,300){s=s.copy(description=it)}
        field("适用品种，例如 MNQ, MES",s.symbols,120){s=s.copy(symbols=it)}
        field("推荐周期",s.frames,80){s=s.copy(frames=it)}
        field("参数说明",s.params,400){s=s.copy(params=it)}
        field("使用方法",s.manual,600){s=s.copy(manual=it)}
        field("版本号",s.version,24){s=s.copy(version=it)}
        field("更新记录",s.changes,400){s=s.copy(changes=it)}
        field("上一版本分享码（可选）",s.previous,24){s=s.copy(previous=it.trim().removePrefix("UT:"))}
        Text("源码更新请以新名称发布，再关联自己的同权限旧版本。授权名单按版本独立管理。",fontSize=12.sp)
        if(feed.notice.isNotBlank())Text(feed.notice,color=TradingColors.Loss)
    }
}

@Composable
internal fun Performance(row:HistoryRow) {
    val c=TradingColors
    val color=if(row.amount>=0)c.Profit else c.Loss
    Row(verticalAlignment=Alignment.CenterVertically){
        WideLabel((if(row.place>0)"${row.place}   " else "")+"@"+row.author,Modifier.weight(1f),bold=true)
        WideLabel(money(row.amount,true)+" USD",color=color,bold=true)
    }
    WideLabel("${row.days} 天有记录  ·  ${row.wins} 天盈利  ·  最长连续盈利 ${row.streak} 天",size=12,color=c.Muted)
    WideLabel("累计回撤峰值  "+money(row.drawdown)+" USD  ·  未独立核验",size=12,color=c.Muted)
    if(row.curve.isNotEmpty()){
        val values=listOf(0L)+row.curve
        val lo=values.min().toDouble()
        val span=(values.max()-lo).coerceAtLeast(1.0)
        Canvas(Modifier.fillMaxWidth().height(56.dp).background(c.Shell,RoundedCornerShape(6.dp)).padding(6.dp)){
            fun y(v:Long)=size.height*(1-(v-lo)/span).toFloat()
            fun point(i:Int)=Offset(size.width*i/values.lastIndex,y(values[i]))
            drawLine(c.Border,Offset(0f,y(0)),Offset(size.width,y(0)))
            for(i in 1..values.lastIndex)drawLine(color,point(i-1),point(i),1.6.dp.toPx())
        }
        WideLabel(row.dates.joinToString(" · "){ it.takeLast(5) },Modifier.horizontalScroll(rememberScrollState()),11,c.Muted)
    }
}

@Composable
internal fun HistoryBoard(feed:CommunityFeed) {
    val q=feed.route
    val stats=feed.page.stats
    Row(verticalAlignment=Alignment.CenterVertically) {
        FeedButton("上一期",enabled=q.ago<52){feed.route=q.copy(ago=q.ago+1,offset=0)}
        WideLabel(stats.period,Modifier.weight(1f),size=12)
        FeedButton("下一期",enabled=q.ago>0){feed.route=q.copy(ago=q.ago-1,offset=0)}
    }
    Text(when(q.period){
        "reviews"->"本月公开复盘按收藏、评论和点赞排序，跨账户类型展示。"
        "stable"->"月内至少 5 个记录日，按盈利天数占比、较小累计回撤依次排序。"
        "streak"->"按月内连续盈利交易日的最长天数排序，缺失工作日会中断记录。"
        else->"按已分享交易日的累计已实现盈亏排名。"
    },fontSize=13.sp,color=TradingColors.Muted)
    if(q.period=="reviews")return
    Text("仅统计主动保留的美元记录，包含亏损。每个子账户单独累计，缺失日期不补零。曲线按记录日排列。",fontSize=12.sp,color=TradingColors.Muted)
    if(stats.rows.isEmpty())WideLabel("该期暂无符合条件的记录",color=TradingColors.Muted)
    stats.rows.forEach { row-> HorizontalDivider(color=TradingColors.Border);Performance(row) }
}
