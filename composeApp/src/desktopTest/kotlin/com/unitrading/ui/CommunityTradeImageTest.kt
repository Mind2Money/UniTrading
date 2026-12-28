package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.broker.*
import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import kotlin.test.*
import kotlin.time.Instant

class CommunityTradeImageTest {
    private val broker=OfflineOrderBroker()
    private val spec=broker.spec.copy(symbol="MNQZ5")
    private val start=1766073600000L
    private val trade=ClosedTrade("private-id","private-position",spec.symbol,Side.BUY,300,2150000,2151000,
        start,start+12*60000,57300000,"private reason",60000000,2700000)
    private val other=trade.copy(id="private-two",side=Side.SELL,entryPrice=2151500,exitPrice=2152000,
        openedAtMs=start+18*60000,closedAtMs=start+26*60000,netPnlMicros=-32700000,grossPnlMicros=-30000000)
    private val day=reportDay(trade.closedAtMs)
    private var history=listOf(trade,other)
    private fun book()=ReportBook(broker,"private-child",history,mapOf(spec.symbol to spec),
        DailyPnl(24600000,24600000,tradingDay=day,updatedAtMs=start+27*60000),true){history}

    @Test fun correctSessionDateAndNoDailyCherryPicking() {
        fun sessionDate(t:String)=reportDay(Instant.parse(t).toEpochMilliseconds())
        assertEquals("2025-12-18",sessionDate("2025-12-18T22:59:59Z"))
        assertEquals("2025-12-19",sessionDate("2025-12-18T23:00:00Z"))
        assertEquals("2025-06-19",sessionDate("2025-06-18T22:00:00Z"))
        history+=trade
        val report=book().select(ReportMode.DAY,day,setOf(trade.id),Timeframe.M5)
        assertEquals(listOf(trade,other),report.rows)
        assertEquals(listOf(0L,57300000L,24600000L),report.curve)
        assertEquals(5400000L,report.fees)
        assertTrue(report.reconciled)
        assertTrue(report.book.current(report))
        history+=trade.copy(id="third",symbol="MESZ5")
        assertFalse(report.book.current(report))
        assertFails { book().select(ReportMode.MULTI,day,setOf("third",trade.id),Timeframe.M1) }
        assertFails { book().select(ReportMode.MULTI,day,setOf(trade.id),Timeframe.M1) }
        assertFails { book().select(ReportMode.SINGLE,day,setOf(trade.id),Timeframe.H1) }
        history=listOf(other.copy(netPnlMicros=null,feesMicros=null))
        val missing=book().select(ReportMode.DAY,day,emptySet(),Timeframe.M1)
        assertTrue(missing.curve.isEmpty())
        assertNull(missing.net)
        assertNull(missing.fees)
        assertFalse(missing.reconciled)
        assertFalse(reportEligible(BrokerEnvironment.LOCAL_DEMO))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun pickerDisallowsMixedContractsAndDailyFiltering()=runDesktopComposeUiTest(width=1360,height=860) {
        val third=trade.copy(id="third",symbol=broker.other.symbol,closedAtMs=other.closedAtMs+60000)
        history+=third
        val book=ReportBook(broker,"private-child",history,listOf(spec,broker.other).associateBy { it.symbol },
            null,false){history}
        val api=CommunityPine({1L}) { _,_,_->error("preview must not upload") }
        val feed=CommunityFeed(api,1L,"reviewer")
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f),LocalChartPlatform provides ChartPlatform.DESKTOP) {
                TradingTheme { TradePicker(feed,book){} }
            }
        }
        onNodeWithTag("report-mode-1").performClick()
        onNodeWithTag("report-row-1").performClick()
        onNodeWithTag("report-row-0").assertIsNotEnabled()
        onNodeWithTag("report-attach").assertIsNotEnabled()
        onNodeWithTag("report-row-2").performClick()
        onNodeWithTag("report-frame-2").performClick()
        onNodeWithTag("report-attach").assertIsEnabled().performClick()
        runOnIdle {
            assertEquals(listOf(trade,other),feed.tradeReport?.rows)
            assertEquals(Timeframe.M15,feed.tradeReport?.frame)
            assertEquals(ReportPrivacy(),feed.disclosure)
        }
        onNodeWithTag("report-mode-2").performClick()
        onNodeWithTag("report-row-0").assertDoesNotExist()
        onNodeWithTag("report-attach").performClick()
        runOnIdle {
            assertEquals(listOf(trade,other,third),feed.tradeReport?.rows)
            assertEquals("self",feed.privacy)
            assertTrue(feed.photos.isEmpty())
            assertEquals(ReportMode.DAY,feed.tradeReport?.mode)
            feed.detachReport()
            assertNull(feed.tradeReport)
            assertTrue(feed.snapshot().empty)
        }
    }

    @Test fun jpegPairsAndPrivateHeaders()=runBlocking {
        for(mode in ReportMode.entries) {
            val ids=if(mode==ReportMode.SINGLE)setOf(trade.id) else history.map { it.id }.toSet()
            val report=book().select(mode,day,ids,Timeframe.M1)
            assertEquals(40.0,report.ticks(trade))
            assertEquals(-20.0,report.ticks(other))
            assertTrue(report.bars().isEmpty())
            val bars=(-30..41).map { i->
                val o=2150000L+75*i+(i%5)*20
                Candle(start+i*60000L,o,o+240,o-210,o+(if(i%3==0)-115 else 120))
            }
            val image=renderTradeImage(report,bars,ReportPrivacy(),mode==ReportMode.MULTI)
            for((data,width,height) in listOf(Triple(image.full,1692,900),Triple(image.thumbnail,752,400))) {
                val decoded=ImageIO.read(data.inputStream())
                assertEquals(width,decoded.width)
                assertEquals(height,decoded.height)
            }
            val packet=report.packet(image)
            val header=packet.decodeToString(0,packet.size-image.full.size-image.thumbnail.size)
            assertTrue(header.startsWith("UTR1\n"))
            val fields=Json.parseToJsonElement(header.substringAfter('\n')).jsonObject
            assertEquals(mode.name,fields.getValue("kind").jsonPrimitive.content)
            assertEquals(image.full.size,fields.getValue("bytes").jsonPrimitive.int)
            for(token in listOf("private","2150000","57300000","quantity","prices","fees","pnl","reason","account"))
                assertFalse(token in header,token)
            assertTrue(packet.copyOfRange(packet.size-image.thumbnail.size,packet.size).contentEquals(image.thumbnail))
            System.getProperty("community.testOutput")?.let { File(it,"fixture-$mode.bin").writeBytes(packet) }
        }
        assertTrue(broker.placed.isEmpty())
    }
}
