package com.unitrading.ui

import com.unitrading.app.TradingRuntime
import com.unitrading.app.mergeAnalyticsTrades
import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.*
import kotlinx.serialization.json.*
import kotlin.time.Clock
import kotlin.time.Instant

internal enum class ReportMode(val title: String) { SINGLE("单笔复盘"), MULTI("多笔复盘"), DAY("每日战报") }
internal data class ReportPrivacy(
    val prices: Boolean = false, val quantity: Boolean = false, val net: Boolean = false,
    val fees: Boolean = false, val ticks: Boolean = true,
)
internal data class HistoryRequest(val broker: BrokerPlugin, val account: String, val trade: ClosedTrade, val frame: Timeframe)
internal data class RenderedTrade(val full: ByteArray, val thumbnail: ByteArray)
internal typealias ReportRenderer = (TradeReport, List<Candle>, ReportPrivacy, Boolean) -> RenderedTrade
internal val reportFrames = listOf(Timeframe.M1,Timeframe.M5,Timeframe.M15)
private val exchangeZone = TimeZone.of("America/Chicago")

// Daily rows follow the futures session ending on this date, including US daylight saving time.
internal fun reportDay(ms:Long): String {
    val local = Instant.fromEpochMilliseconds(ms).toLocalDateTime(exchangeZone)
    return (if (local.hour >= 17) local.date.plus(1,DateTimeUnit.DAY) else local.date).toString()
}

internal fun reportTime(ms:Long): String =
    Instant.fromEpochMilliseconds(ms).toLocalDateTime(exchangeZone).time.toString().take(5)

internal fun reportEligible(env:BrokerEnvironment) = env in setOf(BrokerEnvironment.REMOTE_DEMO,
    BrokerEnvironment.LIVE, BrokerEnvironment.RITHMIC_TEST,BrokerEnvironment.RITHMIC_PAPER,BrokerEnvironment.RITHMIC_LIVE)

internal class ReportBook(
    val broker:BrokerPlugin, val account:String, trades:List<ClosedTrade>,
    val specs:Map<String,Instrument>, val daily:DailyPnl?, val synchronized:Boolean,
    private val refresh:()->List<ClosedTrade>
) {
    val rows=trades.distinctBy { it.id }.sortedWith(compareByDescending<ClosedTrade>{ it.closedAtMs }.thenBy { it.id })
    val days=rows.groupBy { reportDay(it.closedAtMs) }
    fun current(report:TradeReport):Boolean {
        val live=refresh().associateBy { it.id }
        return report.book===this && report.rows.all { live[it.id]==it } &&
            (report.mode!=ReportMode.DAY || live.values.count { reportDay(it.closedAtMs)==report.day }==report.rows.size)
    }
    fun select(mode:ReportMode,day:String,ids:Set<String>,frame:Timeframe):TradeReport {
        require(reportEligible(broker.descriptor.environment) && frame in reportFrames)
        val all=days.getValue(day)
        val selected=if(mode==ReportMode.DAY) all else all.filter { it.id in ids }
        require(selected.isNotEmpty() && if(mode==ReportMode.DAY) selected.size<=100000 else selected.size==ids.size)
        if(mode!=ReportMode.DAY) {
            require(if(mode==ReportMode.SINGLE) selected.size==1 else selected.size in 2..12)
            require(selected.all { it.symbol==selected.first().symbol && it.directionKnown })
            require(specs[selected.first().symbol]?.tickSize?.let { it>0 }==true)
        }
        require(selected.all { it.openedAtMs>0 && it.closedAtMs>=it.openedAtMs && it.lotsHundredths>0 &&
            it.closedAtMs<=Clock.System.now().toEpochMilliseconds()+180000 && it.entryPrice>0 && it.exitPrice>0 })
        return TradeReport(this,mode,day,selected.asReversed(),frame)
    }
}

internal fun reportBook(runtime:TradingRuntime, broker:BrokerPlugin, child:String):ReportBook? {
    if(!reportEligible(broker.descriptor.environment))return null
    val session=broker.openSession(child)
    if(session.account.id!=child || session.account.currency.uppercase()!="USD")return null
    fun rows():List<ClosedTrade> {
        val snapshot=session.state.value
        if(runtime.registry.state.value.none { it===broker } || snapshot.accountId!=child ||
            broker.catalog.value.accounts.none { it.id==child })return emptyList()
        val cached=runtime.analyticsCache.rows.value[broker.descriptor.id]?.get(child).orEmpty()
        return mergeAnalyticsTrades(cached,snapshot.trades)
    }
    val state=session.state.value
    return ReportBook(broker,child,rows(),broker.catalog.value.instruments.filterNot { it.isContinuous }.associateBy { it.symbol },
        state.dailyPnl,broker.market.value.connected && state.holdingsComplete,::rows)
}

internal fun List<ClosedTrade>.knownTotal(value:(ClosedTrade)->Long?):Long? {
    var sum=0L
    for(row in this) sum=checkedAdd(sum,value(row)?:return null)
    return sum
}

// Session handles, position IDs and fill IDs only live in this in-memory object. Never serialize a ReportBook.
internal class TradeReport(val book:ReportBook,val mode:ReportMode,val day:String,val rows:List<ClosedTrade>,val frame:Timeframe) {
    val symbol=if(mode==ReportMode.DAY)"DAY" else rows.first().symbol
    val spec=book.specs[symbol]
    val first=rows.minOf { it.openedAtMs }
    val last=rows.maxOf { it.closedAtMs }
    val origin=shareProvider(book.broker.descriptor.environment)
    val board=shareGroup(book.broker.descriptor.environment)
    val net=rows.knownTotal { it.netPnlMicros }
    val fees=rows.knownTotal { it.feesMicros }
    val gross=rows.knownTotal { it.grossPnlMicros }
    val reconciled=mode==ReportMode.DAY && book.synchronized && net!=null && book.daily?.tradingDay==day &&
        book.daily.realizedMicros==net && book.daily.updatedAtMs>=last
    val single=rows.singleOrNull()?.takeIf { mode==ReportMode.SINGLE }
    val card=CommunityCard(kind="review",symbol=symbol,seconds=if(mode==ReportMode.DAY)86400 else frame.seconds,
        start=first/1000,at=last/1000,side=single?.let { if(it.side==Side.BUY)"多单" else "空单" }?:mode.title)
    val profits=rows.mapNotNull { it.netPnlMicros }
    val wins=profits.filter { it>0 }
    val losses=profits.filter { it<0 }
    val curve=if(net==null) emptyList() else profits.runningFold(0L,::checkedAdd)
    fun ticks(row:ClosedTrade):Double? {
        val tick=book.specs[row.symbol]?.tickSize?.takeIf { it>0 }?:return null
        if(!row.directionKnown)return null
        return (row.exitPrice-row.entryPrice).toDouble()/tick*(if(row.side==Side.BUY)1 else -1)
    }
    fun packet(image:RenderedTrade):ByteArray {
        val header=buildJsonObject {
            put("version",1);put("kind",mode.name);put("source",origin);put("board",board)
            put("day",day);put("count",rows.size);put("card",Json.encodeToJsonElement(card))
            put("bytes",image.full.size)
        }.toString()
        require(image.full.size in 1..2097152 && image.thumbnail.size in 1..409600)
        return "UTR1\n$header\n".encodeToByteArray()+image.full+image.thumbnail
    }

    suspend fun bars():List<Candle> {
        if(mode==ReportMode.DAY)return emptyList()
        val step=frame.millis
        val begin=first/step*step-30*step
        val end=minOf(last/step*step+16*step,Clock.System.now().toEpochMilliseconds())
        if(end<=begin || (end-begin)/step>4000)return emptyList()
        val broker=book.broker
        val result=mutableMapOf<Long,Candle>()
        fun add(bars:List<Candle>){
            for(b in bars) if(b.timeMs in begin until end && b.low<=minOf(b.open,b.close) &&
                b.high>=maxOf(b.open,b.close) && b.low>0)result[b.timeMs]=b
        }
        try {
            add(broker.cachedHistory(symbol,frame).candles)
            add(broker.history(symbol,frame))
            if(broker.market.value.connected && (result.keys.minOrNull()?.let { it>begin }!=false ||
                result.keys.maxOrNull()?.let { it+step<end }!=false || !covers(result.values))) {
                withTimeoutOrNull(12000) { add(broker.historicalRange(symbol,frame,begin,end).candles) }
            }
        } catch(e:CancellationException) { throw e } catch(_:Exception) { /* fall back to verified cached candles */ }
        return result.values.sortedBy { it.timeMs }.takeIf { covers(it) }.orEmpty()
    }
    private fun covers(bars:Collection<Candle>)=rows.all { row ->
        fun valid(time:Long,price:Long)=bars.any { time>=it.timeMs && time-it.timeMs<frame.millis && price in it.low..it.high }
        valid(row.openedAtMs,row.entryPrice) && valid(row.closedAtMs,row.exitPrice)
    }
}
