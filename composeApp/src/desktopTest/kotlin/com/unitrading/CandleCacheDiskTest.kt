package com.unitrading

import com.unitrading.app.CandleCacheProvider
import com.unitrading.app.CandleCacheSettings
import com.unitrading.app.rithmicChartIdentity
import com.unitrading.broker.Candle
import com.unitrading.broker.CandleCache
import com.unitrading.broker.Timeframe
import com.unitrading.rithmic.RithmicCredentials
import com.unitrading.rithmic.RithmicEnvironment
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.nio.file.Files
import kotlin.test.*

class CandleCacheDiskTest {
    @Test fun verifiedRithmicSnapshotsReopenOnDiskAndSurviveATdvClear() = runBlocking {
        val directory = Files.createTempDirectory("unitrading-chart-reopen-")
        try {
            val credentials = RithmicCredentials(RithmicEnvironment.TEST, "wss://rituz00100.rithmic.com:443",
                "Rithmic Test", "private-login", "private-password")
            val id = rithmicChartIdentity(credentials)
            val now = 1_800_000_000_000L
            val key = "MESZ6" to Timeframe.M1
            val bars = List(10_000) { i -> Candle(now - (10_000 - i) * 60_000L, 501, 504, 500, 503, 1) }
            val first = CandleCacheSettings(DesktopSnapshotStore(directory), 10_000)
            val writer = first.cacheStore.newSession()
            CandleCache(writer, "rithmic-v4-$id", 10_000).saveChart(key, bars, now)
            val reopened = DesktopSnapshotStore(directory)
            assertTrue(reopened.keys().none { "private" in it })
            val second = CandleCacheSettings(reopened, 10_000)
            val chart = CandleCache(second.cacheStore.newSession(), "rithmic-v4-$id", 10_000)
            assertTrue(second.clear(null, CandleCacheProvider.TRADOVATE))
            assertEquals(bars, chart.read(key, now))
            val correction = bars.last().copy(high = 506, volume = 3)
            chart.saveChart(key, listOf(correction), now)
            assertEquals(bars.dropLast(1) + correction, chart.read(key, now))
            assertTrue(second.clear(setOf(key.first), CandleCacheProvider.RITHMIC))
            chart.saveChart(key, bars, now)
            assertTrue(chart.read(key, now).isEmpty())
        } finally {
            Files.walk(directory).use { files -> files.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }

    @Test fun chartCacheSurvivesStoreRecreationAndCanBeDeleted() = runBlocking {
        val directory = Files.createTempDirectory("unitrading-candle-cache-")
        try {
            val key = "candles-v1-v2-demo-shared-404d4553-1"
            DesktopSnapshotStore(directory).write(key, "sample")
            val reopened = DesktopSnapshotStore(directory)
            assertEquals("sample", reopened.read(key))
            val settings = CandleCacheSettings(reopened, 50_000)
            settings.refresh()
            assertEquals(mapOf("@MES" to 6L), settings.usage.value)
            assertTrue(settings.clear(setOf("@MES")))
            assertNull(DesktopSnapshotStore(directory).read(key))
        } finally {
            Files.walk(directory).use { files -> files.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }
}
