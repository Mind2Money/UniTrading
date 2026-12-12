package com.unitrading.chart.pine

import com.unitrading.DesktopSnapshotStore
import com.unitrading.app.SnapshotCandleCacheStore
import com.unitrading.broker.Instrument
import com.unitrading.tradovate.NativeHistoricalCalendarRegressionTest
import java.nio.file.Files
import kotlin.test.Test

class HybridContinuityMilestonesTest {
    @Test fun coldVisibleCoverageAndPineAreMeasuredIndependently() {
        val disk = Files.createTempDirectory("native-chart-milestones-")
        try {
            val script = compilePine("//@version=6\nindicator(\"Milestones\")\nplot(ta.sma(close, 14))")
            val instrument = Instrument("ES1!", "Index futures", "Futures", 6, 250_000, 1)
            NativeHistoricalCalendarRegressionTest().continuityMilestones(
                { SnapshotCandleCacheStore(DesktopSnapshotStore(Files.createTempDirectory(disk, "market-"))) },
                Thread::sleep) { bars, frame -> runPine(script, bars, instrument, frame).plots.single().values.last().isFinite() }
        } finally { disk.toFile().deleteRecursively() }
    }
}
