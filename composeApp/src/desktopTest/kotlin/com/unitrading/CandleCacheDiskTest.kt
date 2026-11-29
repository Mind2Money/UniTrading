package com.unitrading

import com.unitrading.app.CandleCacheSettings
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.nio.file.Files
import kotlin.test.*

class CandleCacheDiskTest {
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
