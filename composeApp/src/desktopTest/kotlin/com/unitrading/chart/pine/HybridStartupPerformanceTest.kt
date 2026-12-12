package com.unitrading.chart.pine

import com.unitrading.DesktopSnapshotStore
import com.unitrading.app.SnapshotCandleCacheStore
import java.nio.file.Files
import java.nio.file.Path
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.tradovate.NativeHistoricalCalendarRegressionTest
import kotlin.test.Test

class HybridStartupPerformanceTest {
    @Test fun completeDefaultHistoryAndFirstPine() {
        val instrument = Instrument("ES1!", "Index futures", "Futures", 6, 250_000, 1)
        val scratch = Files.createTempDirectory(Files.createDirectories(Path.of("build", "hybrid-benchmark")), "run-")
        try {
            NativeHistoricalCalendarRegressionTest().benchmark2500({ bars ->
                val script = compilePine("//@version=6\nindicator(\"Startup SMA\")\nplot(ta.sma(close, 14))")
                check(runPine(script, bars, instrument, Timeframe.M1).plots.single().values.isNotEmpty())
            }, { Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() } },
                { SnapshotCandleCacheStore(DesktopSnapshotStore(Files.createTempDirectory(scratch, "market-"))) }, Thread::sleep, 5)
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }
}
