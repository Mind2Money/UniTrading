package com.unitrading.broker.marketdata

import com.unitrading.broker.*
import java.io.File
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class TapeArchiveTest {
    private val ms = 1798412400000L
    private val day = CmeElectronicSession(ms, ms+23*3_600_000L)
    private val hours = listOf(day)
    private val key = TradeContract(MarketSession(MarketProvider.RITHMIC),
        Instrument("NQH7","NQ","CME",2,25,5_000_000),day)
    private val t = MarketTrade(ms+3, 2734525, 4, Side.BUY, tradeId=null, bid=2734500, ask=2734525,
        directionSource=DirectionSource.BID_ASK_INFERRED, timeUs=ms*1000+3345)
    private val rows = listOf(t,t,t.copy(timeMs=ms+7, tradeId=9987L, timeUs=null, bid=null,ask=null,
        aggressor=Side.SELL,directionSource=DirectionSource.NATIVE),
        MarketTrade(ms+8,2734525,1,tradeId=9990L),t.copy(timeMs=ms+10,timeUs=ms*1000+10065))
        .mapIndexed { i, it -> TapePrint(i+1L,it) }
    private fun testDisk(block: suspend (File, DesktopTapeArchive) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("unitrading-tape").toFile()
        try { block(dir,DesktopTapeArchive(dir,"one")) } finally { dir.deleteRecursively() }
    }
    @Test fun restorePreservesDuplicatesQuotesAndIdentity() = testDisk { dir,disk ->
        disk.save(key,hours,rows.take(3),true)
        disk.save(key,hours,rows.drop(3),false)
        val cold = DesktopTapeArchive(dir,"one")
        val window = assertNotNull(cold.restore(key,hours,ms+11))
        assertEquals(rows.dropLast(1),window.snapshot().added)
        assertEquals(ms+8,window.throughMs)
        window.accept(listOf(rows[2].trade,rows.last().trade),TapeStatus.LIVE)
        assertEquals(rows.map { it.trade },window.snapshot().added.map { it.trade })
        assertNull(DesktopTapeArchive(dir,"other").restore(key,hours,ms+11))
        assertNull(cold.restore(key.copy(session=MarketSession(MarketProvider.TRADOVATE)),hours,ms+11))
        assertNull(cold.restore(key.copy(instrument=key.instrument.copy(symbol="NQM7")),hours,ms+11))
        assertNull(cold.restore(key.copy(instrument=key.instrument.copy(tickSize=5)),hours,ms+11))
        assertNull(cold.restore(key,listOf(CmeElectronicSession(ms,ms+500),CmeElectronicSession(ms+550,day.closeMs)),ms+11))
        val tomorrow = CmeElectronicSession(ms+86400000L,day.closeMs+86400000L)
        assertNull(cold.restore(key.copy(tradingDay=tomorrow),listOf(tomorrow),tomorrow.openMs+1000))
    }

    @Test fun expiryIsLimitedToOldTapeFiles() = testDisk { dir,disk ->
        disk.save(key,hours,rows,true)
        val saved = dir.listFiles()!!.single()
        val unrelated = File(dir,"orders.csv").apply { writeText("untouched") }
        val date = ms+30L*86_400_000
        DesktopTapeArchive(dir,"one").purge(date-1)
        assertTrue(saved.isFile)
        DesktopTapeArchive(dir,"one").purge(date)
        assertFalse(saved.exists())
        assertEquals("untouched",unrelated.readText())
    }

    @Test fun oldWriterCannotAppendAfterAnotherSessionReplacesIt() = testDisk { dir,disk ->
        disk.save(key,hours,rows.take(3),true)
        val newer = DesktopTapeArchive(dir,"one")
        newer.save(key,hours,rows,true)
        assertFails { disk.save(key,hours,rows.drop(3),false) }
        assertEquals(4,newer.restore(key,hours,ms+50)!!.snapshot().added.size)
        val file = dir.listFiles()!!.single()
        file.writeBytes(file.readBytes().dropLast(4).toByteArray())
        assertFails { newer.restore(key,hours,ms+50) }
    }

    @Test fun rejectedOrGappedTapeIsNeverCached() = testDisk { dir,disk ->
        coroutineScope {
            for (status in listOf(TapeReplayStatus.FAILED,TapeReplayStatus.EMPTY,TapeReplayStatus.FINISHED)) {
                val stream=TradeStream(key,this,hours)
                stream.recordTo(disk)
                stream.expectHistory()
                stream.offerHistory { TradePacket(rows.map { it.trade },incomplete=status==TapeReplayStatus.FINISHED) }
                stream.finishHistory(status)
                withTimeout(3000) { stream.replayStatus.first { it==status } }
                assertNull(stream.closeAndDetach())
            }
        }
        assertTrue(dir.listFiles()!!.isEmpty())
    }
    @Test fun closingLastViewFlushesIncrementalTail() = testDisk { _,disk ->
        coroutineScope {
            val stream=TradeStream(key,this,hours)
            stream.recordTo(disk)
            stream.expectHistory()
            stream.offerHistory { TradePacket(rows.take(3).map { it.trade }) }
            stream.finishHistory()
            withTimeout(3000) { stream.replayStatus.first { it==TapeReplayStatus.FINISHED } }
            stream.offer { TradePacket(rows.drop(3).map { it.trade }) }
            withTimeout(3000) { stream.updates(true).first { it.added.lastOrNull()?.trade==rows.last().trade } }
            assertNotNull(stream.closeAndDetach())
        }
        assertEquals(rows.dropLast(1),disk.restore(key,hours,ms+100)!!.snapshot().added)
    }
}
