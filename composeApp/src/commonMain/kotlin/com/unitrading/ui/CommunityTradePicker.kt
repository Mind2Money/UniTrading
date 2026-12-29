package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.broker.*
import com.unitrading.chart.drawing.decodeDrawingImage
import kotlinx.coroutines.*

internal fun CommunityFeed.detachReport() {
    if(tags==tradeReport?.symbol?.removePrefix("@")?.take(20))tags=""
    tradeReport=null
    card=CommunityCard()
    disclosure=ReportPrivacy()
}

internal fun CommunityFeed.attach(report:TradeReport) {
    require(editId.isEmpty())
    if(tradeReport!=null)detachReport()
    tradeReport=report
    disclosure=ReportPrivacy()
    original=null
    card=report.card
    photos=emptyList()
    privacy="self"
    if(tags.isBlank() && report.mode!=ReportMode.DAY)tags=report.symbol.removePrefix("@").take(20)
    notice=""
}

/** Replaces the file chooser behind the existing attachment action. No account is switched. */
@Composable
internal fun TradePicker(feed:CommunityFeed,book:ReportBook,close:()->Unit) {
    val initial=feed.tradeReport?.takeIf { it.book.broker===book.broker && it.book.account==book.account }
    var mode by remember { mutableStateOf(initial?.mode?:ReportMode.SINGLE) }
    val days=book.days.keys.toList()
    var day by remember { mutableStateOf(initial?.day?.takeIf { it in days }?:days.first()) }
    var ids by remember(mode,day) {
        mutableStateOf(if(mode==initial?.mode && day==initial.day)initial.rows.map { it.id }.toSet() else emptySet())
    }
    var frame by remember { mutableStateOf(initial?.frame?:Timeframe.M5) }
    var dates by remember { mutableStateOf(false) }
    var limit by remember(day,mode) { mutableIntStateOf(30) }
    val rows=book.days.getValue(day)
    val symbol=rows.firstOrNull { it.id in ids }?.symbol
    val ready=remember(mode,day,ids,frame) { runCatching { book.select(mode,day,ids,frame) }.getOrNull() }
    FeedDialog("交易历史",close,{
        if(initial!=null)FeedButton("移除图片",action=FeedAction.WARNING) {
            feed.detachReport();close()
        }
        FeedButton("预览",primary=true,enabled=ready!=null,tag="report-attach") {
            ready?.let { feed.attach(it);close() }
        }
    }) {
        CompactOptions(ReportMode.entries.map { it.title },mode.ordinal,"report-mode") { mode=ReportMode.entries[it] }
        Box {
            FeedButton("$day  ·  ${rows.size} 笔",AppIcons.ExpandMore,soft=true) { dates=true }
            WorkspaceDropdown(dates,{dates=false},Modifier.heightIn(max=280.dp)) {
                days.forEach { d-> WorkspaceMenuItem({Text(d)},checked = day == d, onClick={day=d;dates=false}) }
            }
        }
        if(mode==ReportMode.DAY) {
            Text("按芝加哥 17:00 划分交易日。包含当前子账户该交易日的全部可用平仓记录，未核对完整性时会在图上注明。")
        } else {
            CompactOptions(reportFrames.map { it.label },reportFrames.indexOf(frame),"report-frame") { frame=reportFrames[it] }
            if(mode==ReportMode.MULTI)WideLabel("同合约 2–12 笔，已选 ${ids.size} 笔",size=13)
            rows.take(limit).forEachIndexed { i,row->
                val selected=row.id in ids
                val enabled=row.directionKnown && row.symbol in book.specs &&
                    (mode==ReportMode.SINGLE || selected || ((symbol==null || row.symbol==symbol) && ids.size<12))
                val side=when { !row.directionKnown->"方向未知";row.side==Side.BUY->"多";else->"空" }
                val amount=row.netPnlMicros?.let { money(it,true) }?:"待确认"
                FeedButton("${if(selected)"✓  " else ""}${reportTime(row.closedAtMs)}   ${row.symbol}   $side   $amount",
                    soft=selected,enabled=enabled,tag="report-row-$i") {
                    ids=when {mode==ReportMode.SINGLE->setOf(row.id);selected->ids-row.id;else->ids+row.id}
                }
            }
            if(rows.size>limit)FeedButton("更多记录"){limit+=30}
        }
    }
}

@Composable
internal fun reportPreview(feed:CommunityFeed):RenderedTrade? {
    val report=feed.tradeReport?:return null
    val renderer=feed.renderer?:return null
    val dark=TradingColors.Surface.luminance()<.4f
    val disclosure=feed.disclosure
    var bars by remember(report) { mutableStateOf<List<Candle>?>(null) }
    var rendered by remember(report,disclosure,dark) { mutableStateOf<RenderedTrade?>(null) }
    LaunchedEffect(report) { bars=withContext(Dispatchers.Default){report.bars()} }
    val candles=bars
    LaunchedEffect(report,disclosure,candles,dark) {
        if(candles==null)return@LaunchedEffect
        try {
            rendered=withContext(Dispatchers.Default){renderer(report,candles,disclosure,dark)}
        } catch(e:CancellationException){throw e}
        catch(_:Exception){feed.notice="生成复盘图失败，请重新选择交易记录"}
    }
    return rendered
}

@Composable
internal fun ReportOptions(feed:CommunityFeed,preview:RenderedTrade?) {
    val report=feed.tradeReport?:return
    val show=feed.disclosure
    @Composable fun option(title:String,on:Boolean,set:(Boolean)->ReportPrivacy) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            WideLabel(title,Modifier.weight(1f),13)
            CompactSwitch(on,{if(!feed.uploading && !feed.sending)feed.disclosure=set(it)})
        }
    }
    if(report.mode!=ReportMode.DAY) {
        option("显示价格",show.prices){show.copy(prices=it)}
        option("显示数量",show.quantity){show.copy(quantity=it)}
        option("显示跳数",show.ticks){show.copy(ticks=it)}
    }
    if(report.fees!=null)option("显示手续费",show.fees){show.copy(fees=it)}
    if(report.net!=null)option("显示盈亏金额",show.net){show.copy(net=it)}
    else WideLabel("净盈亏待确认，金额不会发布",color=TradingColors.Muted)
    if(preview==null)LinearProgressIndicator(Modifier.fillMaxWidth())
    else Image(remember(preview){decodeDrawingImage(preview.full)},"交易复盘预览",
        Modifier.fillMaxWidth().aspectRatio(1.88f).testTag("report-preview"))
}
