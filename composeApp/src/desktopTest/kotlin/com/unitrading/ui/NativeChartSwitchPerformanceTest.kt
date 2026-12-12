package com.unitrading.ui

import com.unitrading.DesktopSnapshotStore
import com.unitrading.app.SnapshotCandleCacheStore
import com.unitrading.tradovate.NativeHistoricalCalendarRegressionTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test

class NativeChartSwitchPerformanceTest {
    @Test fun threeDailyBarsExpandToTheWholeVisibleAreaOnIndependentSessionEvidence() {
        val root = Files.createTempDirectory("continuous-daily-")
        try {
            NativeHistoricalCalendarRegressionTest().shortDailyFrontCompletesVisibleAreaWithWitnessedHistoricalSessions(
                { SnapshotCandleCacheStore(DesktopSnapshotStore(root)) }, Thread::sleep)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun missingVendorSessionsRepairTheExactGapAndReuseTheCompletedPage() {
        val root = Files.createTempDirectory("continuous-gap-")
        try {
            NativeHistoricalCalendarRegressionTest().controlledMiddleGap(
                { SnapshotCandleCacheStore(DesktopSnapshotStore(Files.createTempDirectory(root, "round-"))) }, Thread::sleep)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun realDiskAndDelayedMarketRepeatProductAndIntervalSwitches() {
        val scratch = Files.createTempDirectory(Files.createDirectories(Path.of("build", "native-switch")), "run-")
        try {
            val baseline = System.getProperty("unitrading.nativeSwitchBaseline") == "true"
            NativeHistoricalCalendarRegressionTest().benchmarkSwitches(
                { SnapshotCandleCacheStore(DesktopSnapshotStore(Files.createTempDirectory(scratch, "series-"))) },
                Thread::sleep, 6, expectResident = !baseline)
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    @Test fun degreeOfRetentionIsIndependentOfTransportAndLocalDiskCanRestoreTheOldViewport() {
        val scratch = Files.createTempDirectory(Files.createDirectories(Path.of("build", "native-switch")), "disk-")
        try {
            repeat(5) {
                NativeHistoricalCalendarRegressionTest().diskLifecycle(
                    { SnapshotCandleCacheStore(DesktopSnapshotStore(Files.createTempDirectory(scratch, "series-"))) }, Thread::sleep)
            }

        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    @Test fun coldWindowsAndFailedOfficialHistoryHaveSeparateBoundedDemand() {
        val scratch = Files.createTempDirectory(Files.createDirectories(Path.of("build", "native-switch")), "budgets-")
        try {
            NativeHistoricalCalendarRegressionTest().startupCapacityAndProviderFailure(
                { SnapshotCandleCacheStore(DesktopSnapshotStore(Files.createTempDirectory(scratch, "series-"))) }, Thread::sleep)
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    @Test fun offscreenRollRepricesCachedBarsAndOnlyJoinsNewMarketDataOnReturn() {
        val scratch = Files.createTempDirectory(Files.createDirectories(Path.of("build", "native-switch")), "roll-")
        try {
            NativeHistoricalCalendarRegressionTest().offscreenBarsAndRoll(
                { SnapshotCandleCacheStore(DesktopSnapshotStore(Files.createTempDirectory(scratch, "series-"))) }, Thread::sleep)
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }
}
