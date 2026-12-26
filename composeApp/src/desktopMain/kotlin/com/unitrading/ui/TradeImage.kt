package com.unitrading.ui

import com.unitrading.broker.*
import java.awt.*
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Locale
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageOutputStream
import javax.imageio.IIOImage
import kotlin.math.*

/** Render both sizes locally. Only the typed report is drawn, never screen pixels, notes or account labels. */
internal fun renderTradeImage(report:TradeReport, bars:List<Candle>, show:ReportPrivacy, dark:Boolean):RenderedTrade {
    val full=BufferedImage(1692,900,BufferedImage.TYPE_INT_RGB)
    val g=full.createGraphics()
    try { TradeCanvas(g,report,show,dark).paint(bars) } finally { g.dispose() }
    val thumb=BufferedImage(752,400,BufferedImage.TYPE_INT_RGB)
    val small=thumb.createGraphics()
    try {
        small.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        small.drawImage(full,0,0,752,400,null)
    } finally { small.dispose() }
    return RenderedTrade(jpeg(full,.94f),jpeg(thumb,.89f))
}

private fun jpeg(image:BufferedImage,quality:Float):ByteArray {
    val bytes=ByteArrayOutputStream()
    val encoder=ImageIO.getImageWritersByFormatName("jpeg").next()
    try {
        MemoryCacheImageOutputStream(bytes).use {
            encoder.output=it
            val options=encoder.defaultWriteParam.apply { compressionMode=ImageWriteParam.MODE_EXPLICIT; compressionQuality=quality }
            encoder.write(null,IIOImage(image,null,null),options)
        }
    } finally { encoder.dispose() }
    return bytes.toByteArray()
}

private class TradeCanvas(val g:Graphics2D,val report:TradeReport,val show:ReportPrivacy,dark:Boolean) {
    private val paper=Color(if(dark)0x0D1626 else 0xF3F6FB)
    private val panel=Color(if(dark)0x152237 else 0xFFFFFF)
    private val ink=Color(if(dark)0xEFF5FF else 0x132342)
    private val dim=Color(if(dark)0xA3B3CC else 0x576A86)
    private val grid=Color(if(dark)0x263851 else 0xE4EAF3)
    private val blue=Color(if(dark)0x72ABFF else 0x2159CF)
    private val up=Color(if(dark)0x2CCDAA else 0x008773)
    private val down=Color(if(dark)0xFF7781 else 0xD23C50)
    private val face=if(Font("Microsoft YaHei UI",0,22).canDisplay('单') && !System.getProperty("os.name").startsWith("Linux"))
        "Microsoft YaHei UI" else "Noto Sans CJK SC"
    private fun color(v:Long?)=when { v==null || v==0L -> ink; v>0 -> up; else -> down }
    private fun text(s:String,x:Int,y:Int,size:Int=26,c:Color=ink,bold:Boolean=false,right:Boolean=false,maxWidth:Int=1500) {
        g.color=c
        var pt=size
        g.font=Font(face,if(bold)Font.BOLD else Font.PLAIN,pt)
        while(g.fontMetrics.stringWidth(s)>maxWidth && pt>14)g.font=g.font.deriveFont((--pt).toFloat())
        val old=g.clip
        g.clipRect(if(right)x-maxWidth else x,y-size-8,maxWidth,size*2+12)
        g.drawString(s,if(right)x-g.fontMetrics.stringWidth(s) else x,y)
        g.clip=old
    }
    private fun line(x:Int,y:Int,x2:Int,y2:Int,c:Color,width:Float=2f) {
        g.stroke=BasicStroke(width,BasicStroke.CAP_ROUND,BasicStroke.JOIN_ROUND)
        g.color=c;g.drawLine(x,y,x2,y2)
    }
    private fun box(x:Int,y:Int,w:Int,h:Int,c:Color,r:Int=26) {
        g.color=c;g.fillRoundRect(x,y,w,h,r,r)
    }
    private fun tickText(row:ClosedTrade)=report.ticks(row)?.let {
        (if(it>0)"+" else "")+String.format(Locale.ROOT,"%.2f",it).trimEnd('0').trimEnd('.')+" ticks"
    }?:"—"
    private fun result(value:Long?)=when {value==null->"待确认";show.net->money(value,true);else->"已隐藏"}
    private fun metric(i:Int,title:String,value:String,fg:Color=ink) {
        val x=86+i*398
        text(title,x,728,23,dim)
        text(value,x,788,38,fg,true,maxWidth=360)
        if(i>0)line(x-28,715,x-28,792,grid)
    }

    fun paint(bars:List<Candle>) = with(report) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.color=paper;g.fillRect(0,0,1692,900)
        val daily=mode==ReportMode.DAY
        text(if(daily)"每日交易战报" else symbol+"   "+mode.title,54,76,47,ink,true,maxWidth=960)
        val boardName=if(board=="live")"实盘" else "模拟 / 考核"
        val period=if(daily)"" else "    /    "+frame.label
        text("$day    /    芝加哥时间$period    /    $origin · $boardName",56,126,25,dim)
        text("UniTrading",1638,74,39,blue,true,true)
        text("交易历史导入  ·  未经券商核验",1638,124,23,dim,right=true)
        box(48,158,1064,495,panel)
        box(1132,158,512,495,panel)
        box(48,675,1596,148,panel)
        if(daily)daily() else executions(bars)
        val fee=when {fees==null->"待确认";show.fees->money(fees);else->"已隐藏"}
        val winRate=if(net!=null)String.format(Locale.ROOT,"%.1f%%",wins.size*100.0/rows.size) else "待确认"
        val entry=single
        metric(0,if(daily)"已平仓记录" else "成交配对",rows.size.toString()+" 笔")
        metric(1,if(entry!=null)"价格变动" else "胜率",if(entry!=null) {
            if(show.ticks)tickText(entry) else "已隐藏"
        } else winRate)
        metric(2,"手续费 · USD",fee)
        metric(3,"净盈亏 · USD",result(net),if(show.net)color(net) else ink)
        val info=when {
            daily && !reconciled->"当日全部可用记录 · 完整性未确认"
            daily->"当日全部可用记录 · 与已实现盈亏金额一致"
            mode==ReportMode.MULTI->"仅统计选中的平仓记录"
            else->"仅展示所选交易"
        }
        text(info+(if(net==null)"    /    费用或盈亏未齐，未计算净值" else ""),56,873,22,dim)
        text("UT   /   TRADE REVIEW",1636,873,21,blue,true,true)
    }

    private fun daily()=with(report) {
        text(if(show.net)"累计已实现净盈亏 · USD" else "累计已实现净盈亏 · 相对走势",82,211,28,ink,true)
        if(curve.isEmpty()) {
            text("记录不完整，暂不绘制净盈亏曲线",218,435,35,dim)
        } else {
            val lo=curve.min().toDouble(); val hi=curve.max().toDouble()
            fun y(v:Long)=if(hi==lo)406 else (556-(v-lo)/(hi-lo)*280).roundToInt()
            fun x(i:Int)=100+(i*930.0/curve.lastIndex).roundToInt()
            repeat(5) { line(100,276+70*it,1030,276+70*it,grid) }
            val path=Path2D.Double().apply {
                moveTo(100.0,y(0).toDouble())
                for(i in 1..curve.lastIndex)lineTo(x(i).toDouble(),y(curve[i]).toDouble())
            }
            val c=color(net)
            val area=Path2D.Double(path).apply {lineTo(1030.0,y(0).toDouble());closePath()}
            g.color=Color(c.red,c.green,c.blue,27);g.fill(area)
            line(100,y(0),1030,y(0),dim)
            g.stroke=BasicStroke(5f,BasicStroke.CAP_ROUND,BasicStroke.JOIN_ROUND);g.color=c;g.draw(path)
            g.fillOval(1021,y(curve.last())-9,18,18)
            if(show.net) {
                text(money(curve.max(),true),1045,263,21,dim,right=true)
                text(money(curve.min(),true),1045,583,21,dim,right=true)
            }
            text("开盘基准",96,621,22,dim)
            text("第 ${rows.size} 笔平仓",1040,621,22,dim,right=true)
        }
        text("当日统计",1166,212,28,ink,true)
        fun row(i:Int,label:String,value:String) {
            val y=278+i*61
            text(label,1166,y,23,dim)
            text(value,1610,y,25,ink,true,true,252)
        }
        val ratio=if(net!=null && wins.isNotEmpty() && losses.isNotEmpty())
            String.format(Locale.ROOT,"%.2f",wins.average()/-losses.average()) else "—"
        row(0,"盈利 / 亏损",if(net==null)"待确认" else "${wins.size} / ${losses.size}")
        row(1,"持平",if(net==null)"待确认" else profits.count { it==0L }.toString())
        row(2,"平均盈亏比",ratio)
        row(3,"最大盈利",if(net!=null && wins.isEmpty())"—" else result(wins.maxOrNull().takeIf { net!=null }))
        row(4,"最大亏损",if(net!=null && losses.isEmpty())"—" else result(losses.minOrNull().takeIf { net!=null }))
        row(5,"合约数",rows.distinctBy { it.symbol }.size.toString())
    }

    private fun executions(bars:List<Candle>)=with(report) {
        val spec=checkNotNull(spec)
        text(if(bars.isEmpty())"成交轨迹 · 缺少匹配行情，仅连接成交点" else "历史 K 线 · ${frame.label}",82,211,27,ink,true)
        text("▲ 买入     ▼ 卖出",1070,211,22,dim,right=true)
        val lo=min(rows.minOf { min(it.entryPrice,it.exitPrice) }, bars.minOfOrNull { it.low }?:Long.MAX_VALUE)
        val hi=max(rows.maxOf { max(it.entryPrice,it.exitPrice) }, bars.maxOfOrNull { it.high }?:Long.MIN_VALUE)
        val span=(hi-lo).coerceAtLeast(spec.tickSize)
        val left=100;val right=if(show.prices)917 else 1057
        fun y(price:Long)=(558-(price-lo).toDouble()/span*278).roundToInt()
        val step=(right-left).toDouble()/bars.size.coerceAtLeast(1)
        fun x(t:Long):Int {
            val cursor=if(bars.isEmpty())(t-first).toDouble()/(last-first).coerceAtLeast(1)
                else (bars.indexOfLast { it.timeMs<=t }+.5)/bars.size
            return left+((right-left)*cursor).roundToInt()
        }
        repeat(5){i->
            val price=lo+((hi-lo)*(i/4.0)).roundToLong()
            line(left,y(price),right,y(price),grid)
            if(show.prices && (hi-lo>=4 || i==0))text(spec.formatPrice(price),1085,y(price)+7,20,dim,right=true,maxWidth=148)
        }
        // Combine crowded bars into pixel columns while retaining their OHLC extremes.
        bars.chunked(ceil(bars.size/174.0).toInt().coerceAtLeast(1)).forEachIndexed { i,block->
            val chunk=ceil(bars.size/174.0).toInt().coerceAtLeast(1)
            val cx=(left+step*(i*chunk+block.size/2.0)).roundToInt()
            val a=block.first().open;val b=block.last().close
            val c=if(b>=a)up else down
            line(cx,y(block.minOf { it.low }),cx,y(block.maxOf { it.high }),c,1.6f)
            val w=(step*block.size*.68).roundToInt().coerceIn(2,18)
            g.color=c;g.fillRect(cx-w/2,min(y(a),y(b)),w,abs(y(a)-y(b)).coerceAtLeast(2))
        }
        rows.forEachIndexed { i,row->
            var x1=x(row.openedAtMs);var x2=x(row.closedAtMs)
            if(x1==x2){ x1-=8;x2+=8 }
            val y1=y(row.entryPrice);val y2=y(row.exitPrice)
            val outcome=row.netPnlMicros?:row.grossPnlMicros
            val c=if(show.net && outcome!=null) color(outcome) else if((ticks(row)?:0.0)>=0)up else down
            g.color=c;g.stroke=BasicStroke(3.5f,BasicStroke.CAP_BUTT,BasicStroke.JOIN_MITER,10f,floatArrayOf(8f,5f),0f)
            g.drawLine(x1,y1,x2,y2)
            fun mark(x:Int,y:Int,buy:Boolean) {
                val sign=if(buy)1 else -1
                val shape=Polygon(intArrayOf(x-11,x,x+11),intArrayOf(y+sign*25,y+sign*4,y+sign*25),3)
                g.color=panel;g.stroke=BasicStroke(5f);g.draw(shape)
                g.color=if(buy)up else down;g.fill(shape)
            }
            mark(x1,y1,row.side==Side.BUY);mark(x2,y2,row.side!=Side.BUY)
            if(rows.size>1)text((i+1).toString(),x1+11,y1+(if(row.side==Side.BUY)27 else -12),18,ink,true)
        }
        text(reportTime(bars.firstOrNull()?.timeMs?:first),93,624,22,dim)
        text(reportTime(bars.lastOrNull()?.timeMs?:last),right,624,22,dim,right=true)
        text(if(single!=null)"交易明细" else "逐笔记录",1166,212,28,ink,true)
        val row=single
        if(row!=null) {
            val duration=(last-first)/1000
            text(if(row.side==Side.BUY)"多单" else "空单",1166,280,34,blue,true)
            if(show.quantity)text(spec.formatQuantity(row.lotsHundredths)+" 手",1608,280,29,ink,true,true,266)
            listOf("入场" to first,"出场" to last).forEachIndexed { index,(name,time)->
                text(name+"   "+reportTime(time),1166,347+index*58,25,dim)
                if(show.prices)text(spec.formatPrice(if(index==0)row.entryPrice else row.exitPrice),1608,347+index*58,26,ink,true,true,243)
            }
            line(1166,443,1608,443,grid)
            text("持仓时长",1166,508,24,dim)
            text("${duration/60} 分 ${duration%60} 秒",1608,508,26,ink,true,true,298)
            text("毛盈亏 · USD",1166,584,24,dim)
            text(result(gross),1608,584,28,ink,true,true,253)
        } else {
            rows.forEachIndexed { i,r->
                val y=258+i*33
                val side=if(r.side==Side.BUY)"多" else "空"
                val qty=if(show.quantity)" ×"+spec.formatQuantity(r.lotsHundredths) else ""
                text("${i+1}   ${reportTime(r.closedAtMs)}   $side$qty",1166,y,21,ink,maxWidth=222)
                val value=when {show.net->result(r.netPnlMicros);show.ticks->tickText(r);else->"已隐藏"}
                text(value,1608,y,22,if(show.net)color(r.netPnlMicros) else dim,true,true,210)
            }
        }
    }
}
