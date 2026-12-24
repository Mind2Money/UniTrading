package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.launch
import kotlin.math.*

internal val LocalPhoneWide = staticCompositionLocalOf { false }

@Composable
internal fun WideLabel(label: String, modifier: Modifier = Modifier, size: Int = 14,
                       color: Color = TradingColors.Ink, bold: Boolean = false, end: Boolean = false) {
    Text(label, modifier, color = color, fontSize = size.sp, lineHeight = (size+4).sp,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1,
        overflow = TextOverflow.Ellipsis, textAlign = if (end) TextAlign.End else TextAlign.Start)
}

@Composable
internal fun CompactOptions(values: List<String>, at: Int, tag: String, select: (Int) -> Unit) {
    val c = TradingColors
    Row(Modifier.clip(RoundedCornerShape(10.dp)).background(c.Shell).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        values.forEachIndexed { i, name ->
            val active = i == at
            Box(Modifier.clip(RoundedCornerShape(7.dp)).background(if (active) c.Surface else Color.Transparent)
                .testTag("$tag-$i").clickable { select(i) }.heightIn(min=30.dp).padding(horizontal=9.dp),
                contentAlignment = Alignment.Center) {
                WideLabel(name, size=13, color=if (active) c.Accent else c.Muted, bold=active)
            }
        }
    }
}

@Composable
internal fun WideTabs(labels: List<String>, at: Int, tag: String, select: (Int) -> Unit) {
    val c = TradingColors
    Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        labels.forEachIndexed { i, name ->
            Box(Modifier.height(44.dp).testTag("$tag-$i").clickable { select(i) }.padding(horizontal=7.dp),
                contentAlignment=Alignment.Center) {
                WideLabel(name, size=15, color=if (i==at) c.Accent else c.Muted, bold=i==at)
                if(i==at) Box(Modifier.align(Alignment.BottomCenter).width(32.dp).height(3.dp).background(c.Accent,RoundedCornerShape(2.dp)))
            }
        }
    }
}

@Composable
internal fun WideTrend(values: List<Double>, ink: Color, modifier: Modifier, shade: Boolean = true) {
    Canvas(modifier) {
        if(values.size < 2 || size.minDimension <= 0f) return@Canvas
        val lo = values.min()
        val range = (values.max()-lo).coerceAtLeast(1.0)
        fun x(i:Int) = size.width*i/values.lastIndex
        fun y(v:Double) = size.height*(.92f-.84f*((v-lo)/range).toFloat())
        val path = Path().apply {
            moveTo(0f,y(values.first()))
            for (i in 1..values.lastIndex) lineTo(x(i), y(values[i]))
        }
        drawPath(path,ink,style=Stroke(1.7.dp.toPx(),cap=StrokeCap.Round,join=StrokeJoin.Round))
        if(shade) {
            path.lineTo(size.width,size.height); path.lineTo(0f,size.height); path.close()
            drawPath(path,Brush.verticalGradient(listOf(ink.copy(alpha=.20f),ink.copy(alpha=.01f))))
        }
    }
}

@Composable
internal fun WideAccount(plugin: BrokerPlugin, child: AccountInfo, snapshot: AccountSnapshot,
    market: MarketSnapshot, accountName: String, company: String, trades: List<ClosedTrade>,
    page: Int, select: (Int)->Unit, modifier: Modifier, picker: @Composable (() -> Unit)->Unit,
    sync: (() -> Unit)?, openPosition: (Position)->Unit, riskNotice: @Composable ()->Unit,
    other: @Composable ColumnScope.()->Unit) {
    val c=TradingColors
    val catalog by plugin.catalog.collectAsState()
    var hidden by rememberSaveable { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    val local = plugin.descriptor.environment == BrokerEnvironment.LOCAL_DEMO
    val day = snapshot.dailyPnl
    val equity = snapshot.equityMicros.takeIf { snapshot.equityKnown }
    val margin = snapshot.marginMicros.takeIf { snapshot.marginKnown }
    val floating = snapshot.floatingPnlMicros.takeIf { snapshot.equityKnown && snapshot.balanceKnown }
    val series = remember(trades) {
        val recent = trades.sortedBy { it.closedAtMs }.takeLast(40)
        if (recent.any { it.netPnlMicros == null }) emptyList()
        else recent.runningFold(0.0) { n,t -> n + (t.netPnlMicros ?: 0).toDouble() }
    }
    val delta = day?.totalMicros
    fun figure(v:Long?, sign:Boolean=false) = if(hidden) "••••" else v?.let { money(it,sign) } ?: "—"
    fun tint(v:Long?)=when { hidden || v==null || v==0L -> c.Ink; v>0 -> c.Profit; else -> c.Loss }
    if(choosing) AlertDialog(onDismissRequest={ choosing=false }, title={WideLabel(reviewText("切换子账户","Switch account"),size=17,bold=true)},
        text={Column(Modifier.verticalScroll(rememberScrollState())) { picker { choosing=false } }},
        confirmButton={TextButton({ choosing=false }) { WideLabel(reviewText("关闭","Close"),color=c.Accent) }})
    BoxWithConstraints(modifier.background(c.Surface).testTag("account-hub")) {
        val small = maxWidth < 690.dp || maxHeight < 345.dp
        val pad = if (small) 12.dp else 18.dp
        Row(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxHeight().fillMaxWidth(.36f).background(c.Shell)
                .padding(horizontal=pad).verticalScroll(rememberScrollState())) {
                Row(Modifier.fillMaxWidth().height(44.dp).testTag("wide-switch-account").clickable { choosing=true },
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                    if(!small) Box(Modifier.size(23.dp).background(c.Profit,RoundedCornerShape(7.dp)),contentAlignment=Alignment.Center) {
                        WideLabel(company.take(1).uppercase(),color=c.Surface,bold=true)
                    }
                    WideLabel(company,Modifier.weight(1f,fill=false),if(small) 13 else 14,bold=true)
                    VerticalDivider(Modifier.height(14.dp),color=c.Border)
                    WideLabel(accountName,Modifier.weight(1f,fill=false),13,bold=true)
                    Icon(AppIcons.ExpandMore,reviewText("切换子账户","Switch account"),Modifier.size(17.dp),tint=c.Muted)
                }
                Row(verticalAlignment=Alignment.CenterVertically) {
                    WideLabel(reviewText("账户净值","Equity")+" · "+child.currency,size=13,color=c.Muted)
                    IconButton({hidden=!hidden},Modifier.size(32.dp).testTag("wide-hide-assets")) {
                        Icon(if(hidden) AppIcons.VisibilityOff else AppIcons.Visibility,reviewText("金额可见性","Toggle balances"),Modifier.size(16.dp),tint=c.Muted)
                    }
                }
                WideLabel((if(snapshot.equityEstimated&&!hidden) "≈ " else "")+figure(equity),size=if(small) 23 else 28,bold=true)
                Row(Modifier.height(27.dp),verticalAlignment=Alignment.CenterVertically) {
                    WideLabel(if(day!=null) reviewText("今日盈亏","Day P&L") else reviewText("浮动盈亏","Open P&L"),size=12,color=c.Muted)
                    Spacer(Modifier.width(6.dp))
                    WideLabel(figure(delta ?: floating,true),size=14,color=tint(delta ?: floating),bold=true)
                }
                // An execution curve, never interpolate invented intraday equity observations.
                Box(Modifier.fillMaxWidth().height((this@BoxWithConstraints.maxHeight - if(small) 245.dp else 273.dp).coerceAtLeast(42.dp)),
                    contentAlignment=Alignment.Center) {
                    if(!hidden && series.size>1) WideTrend(series,if(series.last()>=0) c.Profit else c.Loss,Modifier.fillMaxSize())
                    else WideLabel(if(hidden) "••••" else reviewText("暂无已结算成交","No settled trades"),size=12,color=c.Muted)
                }
                if(!hidden && series.size>1) WideLabel(reviewText("近期逐笔累计盈亏","Recent closed P&L"),size=12,color=c.Muted)
                HorizontalDivider(Modifier.padding(vertical=7.dp),color=c.Border)
                @Composable fun RowScope.metric(label:String,v:Long?,signed:Boolean=false) {
                    Column(Modifier.weight(1f)) {
                        WideLabel(label,size=12,color=c.Muted)
                        WideLabel(figure(v,signed),size=if(small) 13 else 15,bold=true,color=if(signed)tint(v) else c.Ink)
                    }
                }
                Row { metric(reviewText("账户余额","Balance"),snapshot.balanceMicros.takeIf { snapshot.balanceKnown })
                    metric(reviewText("浮动盈亏","Open P&L"), floating,true) }
                Spacer(Modifier.height(7.dp))
                Row { metric(reviewText("已用保证金","Margin"),margin)
                    metric(reviewText("可用资金","Available"),snapshot.freeMarginMicros.takeIf { equity!=null && margin!=null }) }
                Spacer(Modifier.height(8.dp))
            }
            VerticalDivider(color=c.Border)
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Row(Modifier.fillMaxWidth().padding(horizontal=pad),verticalAlignment=Alignment.CenterVertically) {
                    WideTabs(listOf(reviewText("总览","Overview"),reviewText("交易","Trade"),reviewText("分析","Stats")),page,"account-tab",select)
                    Spacer(Modifier.weight(1f))
                    WideLabel(when {local->reviewText("本地模拟","Demo");market.connected->reviewText("已连接","Online");else->reviewText("已断开","Offline")},
                        size=12,color=if(local||market.connected)c.Profit else c.Loss)
                    if(sync!=null) IconButton(sync,Modifier.size(36.dp)) { Icon(AppIcons.Sync,reviewText("同步账户","Sync"),Modifier.size(17.dp)) }
                }
                HorizontalDivider(color=c.Border)
                riskNotice()
                if(page!=0) other() else Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=pad)) {
                    Row(Modifier.fillMaxWidth().height(38.dp),verticalAlignment=Alignment.CenterVertically) {
                        WideLabel(reviewText("当前持仓","Positions")+" "+snapshot.positions.size,bold=true)
                        Spacer(Modifier.weight(1f))
                        TextButton({select(1)},Modifier.testTag("overview-open-${child.id}"),contentPadding=PaddingValues(horizontal=3.dp)) {
                            WideLabel(reviewText("挂单","Orders")+" "+snapshot.orders.size,color=c.Accent)
                            Icon(AppIcons.ExpandMore,null,Modifier.size(15.dp))
                        }
                    }
                    Row {
                        listOf(reviewText("品种","Symbol"),reviewText("开仓均价","Entry"),reviewText("最新价","Last"),reviewText("浮动盈亏","P&L")).forEachIndexed { i,t ->
                            WideLabel(t, Modifier.weight(if(i==0)1.22f else 1f),12,c.Muted,end=i!=0)
                        }
                    }
                    if(snapshot.positions.isEmpty()) Box(Modifier.fillMaxWidth().height(64.dp),contentAlignment=Alignment.Center) {
                        WideLabel(if(snapshot.holdingsComplete) reviewText("暂无持仓","No positions") else reviewText("持仓待同步","Sync pending"),color=c.Muted)
                    }
                    snapshot.positions.take(3).forEach { pos ->
                        val spec = catalog.instruments.firstOrNull { it.symbol == pos.symbol }
                        val q = market.quotes[pos.symbol]
                        val pnl = if (q!=null && spec!=null && market.connected) runCatching { positionPnl(spec,pos,q) }.getOrNull() else null
                        Row(Modifier.fillMaxWidth().height(if(small) 44.dp else 54.dp).clickable {openPosition(pos)},verticalAlignment=Alignment.CenterVertically) {
                            Column(Modifier.weight(1.22f)) {
                                WideLabel(pos.symbol,bold=true)
                                WideLabel((if(pos.side==Side.BUY) reviewText("多 ","Buy ") else reviewText("空 ","Sell "))+
                                    (spec?.formatQuantity(pos.lotsHundredths) ?: formatFixed(pos.lotsHundredths,2)),size=12,
                                    color=if(pos.side==Side.BUY)c.Profit else c.Loss)
                            }
                            WideLabel(spec?.formatPrice(pos.entryPrice)?:"—",Modifier.weight(1f),13,bold=true,end=true)
                            WideLabel(q?.lastTrade?.let { spec?.formatPrice(it) }?:"—",Modifier.weight(1f),13,bold=true,end=true)
                            WideLabel(figure(pnl,true),Modifier.weight(1f),13,tint(pnl),true,true)
                        }
                        HorizontalDivider(color=c.Border)
                    }
                    if(snapshot.positions.size>3) TextButton({select(1)}) { WideLabel(reviewText("查看全部持仓","All positions"),color=c.Accent) }
                    Spacer(Modifier.height(if(small)10.dp else 18.dp))
                    WideLabel(reviewText("回撤与风险","Drawdown & risk"),bold=true)
                    @Composable fun gauge(name:String,value:Long?,ratio:Double?,ink:Color) {
                        Spacer(Modifier.height(7.dp))
                        Row { WideLabel(name,Modifier.weight(1f),12,c.Muted);WideLabel(figure(value),size=13,bold=true) }
                        if(ratio!=null&&!hidden) Box(Modifier.fillMaxWidth().padding(top=4.dp).height(5.dp).background(c.Border,RoundedCornerShape(4.dp))) {
                            Box(Modifier.fillMaxHeight().fillMaxWidth(ratio.coerceIn(0.0,1.0).toFloat()).background(ink,RoundedCornerShape(4.dp)))
                        }
                    }
                    gauge(reviewText("剩余回撤空间","Drawdown room"),snapshot.drawdown?.roomMicros,snapshot.drawdown?.danger,c.Accent)
                    gauge(reviewText("保证金占用","Margin used"),margin,if(equity!=null&&equity>0)margin?.toDouble()?.div(equity) else null,c.Profit)
                    Spacer(Modifier.height(14.dp))
                }
            }
        }
    }
}

@Composable
internal fun WideMarket(plugin:BrokerPlugin, market:MarketSnapshot, current:String, lists:MarketWatchPreferences,
    modifier:Modifier, frame:Timeframe, subscribe:(Pair<String,Timeframe>?)->Unit, open:(String,Timeframe)->Unit,
    manage:()->Unit) {
    val c = TradingColors
    val catalog by plugin.catalog.collectAsState()
    val source=plugin.chartSourceId
    val stored by lists.lists.collectAsState()
    val favorites=stored[source].orEmpty()
    val error by lists.error.collectAsState()
    var query by remember {mutableStateOf("")}
    var search by remember {mutableStateOf(false)}
    var all by rememberSaveable(source) { mutableStateOf(false) }
    var chosen by rememberSaveable(source,current) {mutableStateOf(current)}
    var step by rememberSaveable(source,current,frame.seconds) {mutableIntStateOf(frame.seconds)}
    val period = Timeframe.ofSeconds(step)
    var warning by remember {mutableStateOf("")}
    val index=remember(catalog.instruments){catalog.instruments.associateBy { it.symbol }}
    val rows=remember(index,query,all,favorites) {
        when {
            query.isNotBlank()->marketSearchResults(catalog.instruments,query)
            all->catalog.instruments
            else->favorites.mapNotNull { index[it] }
        }.distinctBy { it.symbol }
    }
    val spec=index[chosen]
    val quote=spec?.let { market.quotes[it.priceSymbol] }
    val timeframeList=listOf(Timeframe.M1,Timeframe.M5,Timeframe.M15,Timeframe.H1)
    LaunchedEffect(source,catalog.instruments.isEmpty()) { lists.initialize(source,catalog.instruments,current) }
    LaunchedEffect(query,plugin,market.connected) {
        warning=""
        if(query.isNotBlank() && market.connected && plugin.descriptor.environment.remote) {
            kotlinx.coroutines.delay(350)
            try { kotlinx.coroutines.withTimeoutOrNull(15_000) { plugin.searchInstruments(query.trim()) } }
            catch(e:kotlinx.coroutines.CancellationException){ throw e }
            catch(_:Exception) {warning="搜索失败，请检查连接"}
        }
    }
    DisposableEffect(plugin, spec?.symbol,period) {
        subscribe(spec?.symbol?.let { it to period })
        onDispose { subscribe(null) }
    }
    val bars=remember(plugin,chosen,period,market.revision){
        if(spec==null)emptyList() else plugin.history(chosen,period).takeLast(90)
    }
    fun tone(n:Int)=if(n==0)c.Muted else if(n>0)c.Profit else c.Loss
    BoxWithConstraints(modifier.background(c.Surface).testTag("market-watch")) {
        val small=maxWidth<690.dp
        val space=if(small) 9.dp else 16.dp
        Row(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxWidth(.365f).fillMaxHeight().padding(horizontal=space)) {
                Row(Modifier.fillMaxWidth().height(46.dp),verticalAlignment=Alignment.CenterVertically) {
                    if(search) {
                        androidx.compose.foundation.text.BasicTextField(query,{query=it.take(50)},singleLine=true,
                            textStyle=LocalTextStyle.current.copy(color=c.Ink,fontSize=14.sp),
                            cursorBrush=SolidColor(c.Accent),modifier=Modifier.weight(1f).background(c.Shell,RoundedCornerShape(8.dp))
                                .padding(8.dp).testTag("market-search"),
                            decorationBox={ edit->if(query.isEmpty())WideLabel(reviewText("代码或名称","Symbol or name"),color=c.Muted,size=13);edit() })
                    } else {
                        WideTabs(listOf(reviewText("自选","List"),reviewText("全部","All")),if(all)1 else 0,"watch-tab"){ all=it==1 }
                        Spacer(Modifier.weight(1f))
                        IconButton(manage,Modifier.size(33.dp).testTag("wide-manage-list")) {
                            Icon(AppIcons.Tune,reviewText("管理行情","Manage list"),Modifier.size(18.dp))
                        }
                    }
                    IconButton({search=!search;query=""},Modifier.size(34.dp).testTag("wide-find")) {
                        Icon(if(search)AppIcons.Close else AppIcons.Search,reviewText("搜索品种","Search"),Modifier.size(19.dp))
                    }
                }
                HorizontalDivider(color=c.Border)
                if(warning.isNotEmpty() || error!=null) WideLabel(error?:warning,color=c.Loss,size=12)
                if(rows.isEmpty()) TextButton({all=true;query="";search=false}) { WideLabel(reviewText("查看全部品种","All instruments"),color=c.Accent) }
                LazyColumn(Modifier.weight(1f).testTag("market-quotes"),contentPadding=PaddingValues(vertical=6.dp)) {
                    items(rows,key={it.symbol}) { item->
                        val q=market.quotes[item.priceSymbol]
                        val (percent,direction)=marketChangePercent(q)
                        val price=q?.lastTrade ?: q?.bid
                        val ink=tone(direction)
                        Row(Modifier.fillMaxWidth().height(if(small) 51.dp else 61.dp).clip(RoundedCornerShape(9.dp))
                            .background(if(chosen==item.symbol)c.Selection else Color.Transparent)
                            .testTag("symbol-${item.symbol}").clickable {chosen=item.symbol;search=false;query=""}
                            .padding(horizontal=7.dp),verticalAlignment=Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                WideLabel(item.symbol,bold=true)
                                WideLabel(watchSubtitle(item),size=12,color=c.Muted)
                            }
                            if(!small) {
                                val line=remember(plugin,item.symbol,market.revision) {
                                    plugin.history(item.symbol,Timeframe.M5).takeLast(30).map { it.close.toDouble() }
                                }
                                WideTrend(line,ink,Modifier.weight(.62f).height(30.dp).padding(horizontal=4.dp))
                            }
                            Column(Modifier.weight(1.03f),horizontalAlignment=Alignment.End) {
                                WideLabel(price?.let { item.formatPrice(it) }?:"—",size=if(small)13 else 14,bold=true)
                                WideLabel(percent,size=12,color=ink)
                            }
                        }
                    }
                }
            }
            VerticalDivider(color=c.Border)
            if(spec!=null) Column(Modifier.weight(1f).fillMaxHeight().padding(horizontal=space)) {
                val included=chosen in favorites
                val (percent,direction)=marketChangePercent(quote)
                val color=tone(direction)
                Row(Modifier.height(45.dp),verticalAlignment=Alignment.CenterVertically) {
                    WideLabel(spec.symbol,size=16,bold=true)
                    Spacer(Modifier.width(7.dp))
                    WideLabel(watchSubtitle(spec),Modifier.weight(1f,fill=false),13,c.Muted)
                    IconButton({lists.update(source, if(included) favorites-chosen else favorites+chosen)},Modifier.size(36.dp).testTag("wide-favorite")) {
                        Icon(if(included)AppIcons.Star else AppIcons.StarBorder,
                            if(included) reviewText("移出自选","Remove") else reviewText("加入自选","Favorite"),Modifier.size(18.dp),
                            tint=if(included)Color(0xffe6a124) else c.Muted)
                    }
                    Spacer(Modifier.weight(.01f))
                    Row(Modifier.background(c.Selection,RoundedCornerShape(8.dp)).testTag("wide-open-chart").clickable { open(chosen,period) }
                        .padding(horizontal=9.dp, vertical=7.dp),verticalAlignment=Alignment.CenterVertically) {
                        Icon(AppIcons.Candlestick,null,Modifier.size(17.dp),tint=c.Accent)
                        WideLabel(reviewText(" 打开图表"," Chart"),size=13,bold=true,color=c.Accent)
                    }
                }
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    WideLabel((quote?.lastTrade ?: quote?.bid)?.let(spec::formatPrice)?:"—",Modifier.weight(1f,fill=false),if(small)19 else 23,color,true)
                    Spacer(Modifier.width(6.dp))
                    WideLabel(if(market.connected)percent else reviewText("已断开","Offline"),size=12,color=if(market.connected)color else c.Loss)
                    Spacer(Modifier.weight(.03f))
                    val frames=if(period in timeframeList)timeframeList else timeframeList+period
                    CompactOptions(frames.map { if(it==Timeframe.H1)"1h" else it.id+"m" },frames.indexOf(period),"wide-period"){step=frames[it].seconds}
                }
                CandlePreview(bars,spec,Modifier.weight(1f).fillMaxWidth().padding(vertical=7.dp))
                HorizontalDivider(color=c.Border)
                Row(Modifier.fillMaxWidth().padding(vertical=8.dp),horizontalArrangement=Arrangement.spacedBy(8.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    @Composable fun RowScope.bookSide(title:String, v:Long?,ink:Color) {
                        Row(Modifier.weight(1f).background(ink.copy(alpha=.08f),RoundedCornerShape(8.dp)).padding(horizontal=8.dp, vertical=9.dp),
                            verticalAlignment=Alignment.CenterVertically) {
                            WideLabel(title,size=12,color=ink)
                            WideLabel(v?.let(spec::formatPrice)?:"—",Modifier.weight(1f),if(small)13 else 15,ink,true,true)
                        }
                    }
                    val q=quote.takeIf {market.connected}
                    bookSide(reviewText("卖出","Bid"),q?.bid,c.Loss)
                    spreadLabel(spec,q,LocalSpreadDisplay.current,LocalLanguage.current==UiLanguage.ENGLISH)?.let {
                        WideLabel(reviewText("点差 ","Spread ")+it,Modifier.widthIn(max=if(small)110.dp else 140.dp),12,c.Muted)
                    }
                    bookSide(reviewText("买入","Ask"),q?.ask,c.Profit)
                }
            } else Box(Modifier.weight(1f).fillMaxHeight(),contentAlignment=Alignment.Center) {
                WideLabel(reviewText("选择品种查看行情","Choose an instrument"),color=c.Muted)
            }
        }
    }
}

@Composable
private fun CandlePreview(rows:List<Candle>, spec:Instrument, modifier:Modifier) {
    val c=TradingColors
    if(rows.isEmpty()) {
        Box(modifier,contentAlignment=Alignment.Center) {WideLabel(reviewText("等待 K 线数据","Waiting for bars"),color=c.Muted)}
        return
    }
    val high=rows.maxOf{it.high}.toDouble()
    val low=rows.minOf{it.low}.toDouble()
    val volume=rows.maxOf{it.volume?:0}.coerceAtLeast(1)
    Column(modifier) {
        Row(Modifier.weight(1f).fillMaxWidth()) {
            Canvas(Modifier.weight(1f).padding(vertical=5.dp).fillMaxHeight()) {
                val w=size.width/rows.size
                val h=size.height*.79f
                fun y(v:Long)=((high-v)/(high-low).coerceAtLeast(1.0)*h).toFloat()
                repeat(4) {i->val py=h*i/3;drawLine(c.Grid,Offset(0f,py),Offset(size.width,py))}
                rows.forEachIndexed { i,b ->
                    val x=(i+.5f)*w
                    val ink=if(b.close>=b.open)c.UpBody else c.DownBody
                    drawLine(ink,Offset(x,y(b.high)),Offset(x,y(b.low)),1.dp.toPx())
                    drawRect(ink,Offset(x-w*.34f,y(max(b.open,b.close))),Size(w*.68f,max(1f,abs(y(b.close)-y(b.open)))))
                    val bar=((b.volume?:0).toFloat()/volume)*size.height*.16f
                    drawRect(ink.copy(alpha=.36f),Offset(x-w*.34f,size.height-bar),Size(w*.68f,bar))
                }
                val last=y(rows.last().close)
                drawLine(c.Accent,Offset(0f,last),Offset(size.width,last),pathEffect=PathEffect.dashPathEffect(floatArrayOf(6f,5f)))
            }
            Column(Modifier.fillMaxHeight(.85f).padding(start=5.dp),verticalArrangement=Arrangement.SpaceBetween,horizontalAlignment=Alignment.End) {
                listOf(high.toLong(),rows.last().close,low.toLong()).forEachIndexed {i,n ->
                    WideLabel(spec.formatPrice(n),size=12,color=if(i==1)c.Accent else c.Muted,bold=i==1)
                }
            }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            listOf(0,rows.size/2,rows.lastIndex).distinct().forEach { WideLabel(clockLabel(rows[it].timeMs),size=12,color=c.Muted) }
        }
    }
}


@Composable
internal fun WidePreference(label:String,content:@Composable ()->Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min=46.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        WideLabel(label,Modifier.weight(1f))
        content()
    }
    HorizontalDivider(color=TradingColors.Border)
}

@Composable
internal fun WideTradeSettings(controller:TradingPreferencesController, prefs:TradingPreferences, more:()->Unit) {
    val scope=rememberCoroutineScope()
    val audio=prefs.fillAudio
    val enabled by controller.saving.collectAsState()
    WidePreference(reviewText("下单前确认","Confirm orders")) {
        CompactSwitch(!prefs.skipConfirmation,{ v-> scope.launch { controller.setSkipConfirmation(!v) } },
            Modifier.testTag("wide-confirm"),enabled=!enabled)
    }
    WidePreference(reviewText("点差显示","Spread")) {
        val modes=listOf(SpreadDisplay.BOTH,SpreadDisplay.PRICE,SpreadDisplay.TICKS,SpreadDisplay.OFF)
        CompactOptions(listOf(reviewText("价格和跳数","Both"),reviewText("价格","Price"),reviewText("跳数","Ticks"),reviewText("关闭","Off")),
            modes.indexOf(prefs.spreadDisplay),"wide-spread"){ i -> scope.launch {controller.setSpreadDisplay(modes[i])} }
    }
    WidePreference(reviewText("成交音效","Fill alerts")) {
        CompactSwitch(prefs.tradeSounds,{v-> scope.launch{controller.setTradeSounds(v)}},Modifier.testTag("settings-trade-sounds"),enabled=!enabled)
    }
    WidePreference(reviewText("音效类型","Sound")) {
        CompactOptions(listOf(reviewText("原版音效","Original"),reviewText("品种语音","Voice"),reviewText("自定义","Custom")),
            audio.mode.ordinal,"wide-sound"){i->scope.launch{controller.setFillAudio(audio.copy(mode=FillMode.entries[i]))}}
    }
    if(audio.mode==FillMode.PRODUCT) WidePreference(reviewText("播报语言","Voice")) {
        CompactOptions(listOf(reviewText("跟随系统","App"),reviewText("中文女声","Chinese"),reviewText("英文女声","English")),
            audio.language.ordinal,"wide-language"){i->scope.launch{controller.setFillAudio(audio.copy(language=SpeechLanguage.entries[i]))}}
    }
    var volume by remember(audio.volume) {mutableFloatStateOf(audio.volume.toFloat())}
    PercentSlider(reviewText("音量","Volume"),volume,"wide-fill-volume",{volume=it},
        {scope.launch {controller.setFillAudio(audio.copy(volume=volume.roundToInt()))}},compact=true)
    TextButton(more,Modifier.testTag("fill-audio-settings")) {
        WideLabel(reviewText("更多音效设置与试听","Customize and preview"),color=TradingColors.Accent)
    }
}
