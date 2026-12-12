package com.unitrading.chart.pine

import com.unitrading.DesktopSnapshotStore
import com.unitrading.app.SnapshotCandleCacheStore
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.tradovate.NativeHistoricalCalendarRegressionTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HybridContinuityMilestonesTest {
    @Test fun smaRestartsOnTheConnectedSegmentAndRecalculatesAfterGapRepair() {
        val root = Files.createTempDirectory("pine-gap-")
        try {
            val script = compilePine("//@version=6\nindicator(\"History gap\")\nplot(ta.sma(close, 120))")
            val instrument = Instrument("ES1!", "Index futures", "Futures", 6, 250_000, 1)
            NativeHistoricalCalendarRegressionTest().controlledMiddleGap(
                { SnapshotCandleCacheStore(DesktopSnapshotStore(Files.createTempDirectory(root, "series-"))) },
                Thread::sleep, rounds = 1
            ) { before, after, expected ->
                assertTrue(before.size in 1 until 120)
                assertTrue(runPine(script, before, instrument, Timeframe.H1).plots.single().values.all { it.isNaN() })
                val output = runPine(script, after, instrument, Timeframe.H1).plots.single().values
                assertEquals(expected.size, output.size)
                assertTrue(output.take(119).all { it.isNaN() })
                expected.windowed(120).forEachIndexed { i, bars ->
                    assertEquals(bars.map { it.close / 1_000_000.0 }.average(), output[i + 119], 1e-9)
                }
            }
        } finally { root.toFile().deleteRecursively() }
    }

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
