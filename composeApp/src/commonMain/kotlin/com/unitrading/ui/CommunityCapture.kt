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
import com.unitrading.chart.drawing.Drawing
import kotlinx.serialization.Serializable

// Only normalized drawing geometry leaves the chart. Never serialize a broker model,
// a screen bitmap, drawing text, positions, working orders or Pine code.
@Serializable
internal data class CommunityCard(
    val kind:String="note", val symbol:String="", val seconds:Int=0, val at:Long=0,
    val bars:List<Int> = emptyList(), val lines:List<List<Int>> = emptyList(),
    val studies:List<List<Int>> = emptyList(), val markers:List<Int> = emptyList(),
    val side:String="", val start:Long=0, val prices:String="", val quantity:String="",
    val pnl:String="", val strategy:String=""
)
internal class CommunityBridge(val publish:()->Unit) {
    val charts=mutableMapOf<String,()->Unit>()
    var historyRequest by mutableStateOf<HistoryRequest?>(null)
    fun review(request:HistoryRequest) { historyRequest=request; publish() }
    var pending by mutableStateOf<CommunityCard?>(null)
    var locate by mutableStateOf<CommunityCard?>(null)
    fun present(card:CommunityCard) { pending=card;publish() }
}
internal val LocalCapture=compositionLocalOf<Pair<CommunityBridge,String>?> { null }

internal fun reviewCard(t:ClosedTrade,spec:Instrument,frame:Timeframe)=CommunityCard(
    kind="review",symbol=t.symbol,seconds=frame.seconds,at=t.closedAtMs/1000,start=t.openedAtMs/1000,
    side=when { !t.directionKnown->"方向待确认";t.side==Side.BUY->"多单";else->"空单" },
    prices=spec.formatPrice(t.entryPrice)+" → "+spec.formatPrice(t.exitPrice),
    quantity=spec.formatQuantity(t.lotsHundredths),
    pnl=t.netPnlMicros?.let { money(it,true)+" USD" }.orEmpty()
)

internal fun captureCard(symbol:String,frame:Timeframe,visible:List<Candle>,endIndex:Int,
                         drawings:List<Drawing>,studies:List<DoubleArray>,trades:List<ClosedTrade>):CommunityCard {
    val bars=visible.takeLast(80)
    if(bars.isEmpty())return CommunityCard(kind="chart",symbol=symbol,seconds=frame.seconds)
    val low=bars.minOf { it.low }.toDouble()
    val span=(bars.maxOf { it.high }-low).coerceAtLeast(1.0)
    fun y(price:Double)=((price-low)*1000/span).toInt().coerceIn(0,1000)
    fun x(i:Int)=((i+.5)*1000/bars.size).toInt()
    fun index(time:Long):Int? {
        if(time !in bars.first().timeMs until (bars.last().timeMs+frame.millis))return null
        return bars.indexOfLast { it.timeMs<=time }.takeIf { time-bars[it].timeMs<frame.millis }
    }
    val lines=drawings.filter { it.visibleOn(frame) }.mapNotNull { d->
        val points=d.points.take(12).mapNotNull { p-> index(p.timeMs)?.let { listOf(x(it),y(p.price)) } }.flatten()
        points.takeIf { it.size>=4 }
    }.take(10)
    val paths=studies.take(4).map { series ->
        bars.indices.map { j -> series.getOrNull(endIndex-bars.lastIndex+j)?.takeIf { it.isFinite() && it in low..low+span }?.let(::y) ?: -1 }
    }.filter { path->path.count { it>=0 }>=2 }
    val marks=trades.asSequence().filter { it.directionKnown }.flatMap { t->
        listOf(t.openedAtMs to t.entryPrice,t.closedAtMs to t.exitPrice).mapIndexedNotNull { i,p->
            index(p.first)?.let { listOf(x(it),y(p.second.toDouble()),if((t.side==Side.BUY)==(i==0))1 else 0) }
        }
    }.take(24).toList().flatten()
    return CommunityCard("chart",symbol,frame.seconds,bars.last().timeMs/1000,
        bars.flatMap { listOf(y(it.open.toDouble()),y(it.high.toDouble()),y(it.low.toDouble()),y(it.close.toDouble())) },
        lines,paths,marks)
}

internal fun CommunityCard.redacted()=copy(lines=emptyList(),studies=emptyList(),markers=emptyList(),
    prices="",quantity="",pnl="")

@Composable
internal fun CaptureOptions(feed:CommunityFeed) {
    val raw=feed.original ?: return
    val card=feed.card
    @Composable fun option(title:String,on:Boolean,set:(Boolean)->Unit) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            WideLabel(title,Modifier.weight(1f),13)
            CompactSwitch(on,set)
        }
    }
    if(raw.kind=="review") {
        option("显示入场和出场价",card.prices.isNotEmpty()){feed.card=card.copy(prices=if(it)raw.prices else "")}
        option("显示数量",card.quantity.isNotEmpty()){feed.card=card.copy(quantity=if(it)raw.quantity else "")}
        if(raw.pnl.isNotEmpty())option("显示净盈亏",card.pnl.isNotEmpty()){feed.card=card.copy(pnl=if(it)raw.pnl else "")}
        else WideLabel("费用未知，净盈亏不会发布",color=TradingColors.Muted)
    } else {
        if(raw.lines.isNotEmpty())option("绘图线段",card.lines.isNotEmpty()){feed.card=card.copy(lines=if(it)raw.lines else emptyList())}
        if(raw.studies.isNotEmpty())option("主图指标曲线",card.studies.isNotEmpty()){feed.card=card.copy(studies=if(it)raw.studies else emptyList())}
        if(raw.markers.isNotEmpty())option("历史成交点",card.markers.isNotEmpty()){feed.card=card.copy(markers=if(it)raw.markers else emptyList())}
    }
    Text("仅发布下方预览及你填写的内容。请检查文字和附件内的隐私信息。",fontSize=12.sp,color=TradingColors.Muted)
}

@Composable
internal fun CardPreview(card:CommunityCard) {
    if(card.kind=="note")return
    val c=TradingColors
    val label=if(card.kind=="review")"交易复盘" else "图表快照"
    Column(Modifier.fillMaxWidth().background(c.Shell,RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement=Arrangement.spacedBy(6.dp)) {
        val frame=runCatching { Timeframe.ofSeconds(card.seconds).label }.getOrDefault("")
        WideLabel(listOf(card.symbol,frame,label).joinToString("  ·  "),bold=true)
        if(card.kind=="review") {
            val seconds=(card.at-card.start).coerceAtLeast(0)
            WideLabel(listOf(card.side,card.quantity.takeIf { it.isNotEmpty() }?.plus(" 手").orEmpty(),
                "持仓 ${seconds/60} 分 ${seconds%60} 秒",card.strategy).filter { it.isNotBlank() }.joinToString(" · "))
            WideLabel("入场  "+moment(card.start),size=12,color=c.Muted)
            WideLabel("出场  "+moment(card.at),size=12,color=c.Muted)
            if(card.prices.isNotBlank())WideLabel(card.prices,bold=true)
            if(card.pnl.isNotBlank())WideLabel("净盈亏  "+card.pnl,bold=true)
        } else {
            WideLabel("截至 "+moment(card.at)+"  ·  ${card.bars.size/4} 根 K 线",size=12,color=c.Muted)
            Canvas(Modifier.fillMaxWidth().heightIn(max=280.dp).aspectRatio(2.15f).clip(RoundedCornerShape(6.dp)).background(c.Surface)) {
                val step=size.width/(card.bars.size/4).coerceAtLeast(1)
                fun point(x:Int,y:Int)=Offset(x*size.width/1000,6+(1000-y)*(size.height-12)/1000)
                fun at(i:Int,y:Int)=Offset(step*(i+.5f),point(0,y).y)
                repeat(3) { drawLine(c.Border,point(0,250*(it+1)),point(1000,250*(it+1))) }
                card.bars.chunked(4).forEachIndexed { i,b->
                    if(b.size==4) {
                        val color=if(b[3]>=b[0])c.Profit else c.Loss
                        drawLine(color,at(i,b[1]),at(i,b[2]),1.dp.toPx())
                        drawLine(color,at(i,b[0]),at(i,b[3]).let { if(b[3]==b[0])it.copy(y=it.y+1) else it },step*.69f)
                    }
                }
                card.lines.forEach { path->path.windowed(4,2).forEach { v->
                    drawLine(c.Accent,point(v[0],v[1]),point(v[2],v[3]),1.5.dp.toPx())
                } }
                card.studies.forEach { path->for(i in 1 until path.size)if(path[i]>=0&&path[i-1]>=0)
                    drawLine(c.Muted,at(i-1,path[i-1]),at(i,path[i]),1.3.dp.toPx()) }
                card.markers.windowed(3,3).forEach { v->
                    drawCircle(c.Ink,4.dp.toPx(),point(v[0],v[1]))
                    drawCircle(if(v[2]==1)c.Profit else c.Loss,3.dp.toPx(),point(v[0],v[1]))
                }
            }
        }
    }
}
