package com.unitrading.chart

import androidx.compose.ui.geometry.Rect
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.*

class ChartOverlayTest {
    private val es = Instrument("ESZ6", "E-Mini S&P 500", "期货 · 202612", 6, 250_000, 12_500_000, displayPriceDecimals = 2)

    @Test fun floatingPlaybackControlsLeaveCrosshairDateVisibleOnlyMovingItOnCollision() {
        val label = Rect(410f, 700f, 570f, 722f)
        val controls = Rect(250f, 698f, 450f, 744f)
        assertEquals(672f, crosshairLabelTop(label, controls, 4f))
        assertEquals(700f, crosshairLabelTop(label, null, 4f))
        assertEquals(700f, crosshairLabelTop(label, controls.translate(-50f, 0f), 4f))
        assertEquals(700f, crosshairLabelTop(label, controls.translate(0f, -60f), 4f))
        assertEquals(0f, crosshairLabelTop(Rect(1f, 4f, 99f, 26f), Rect(4f, 1f, 70f, 23f), 4f))
    }

    @Test fun barChangeUsesPreviousCloseAndFallsBackToOpen() {
        val previous = Candle(0, 7_770_000_000, 7_775_000_000, 7_769_000_000, 7_773_750_000)
        val bar = Candle(3_600_000, 7_773_750_000, 7_776_500_000, 7_768_500_000, 7_770_750_000)
        val change = barChange(bar, previous)
        assertEquals(-3_000_000, change.diff)
        assertEquals("-3.00 (-0.04%)", change.label(es))
        assertEquals("+0.00 (+0.00%)", barChange(bar.copy(close = bar.open), null).label(es))
        assertEquals("+2.50 (+0.03%)", barChange(bar.copy(close = 7_776_250_000), null).label(es))
        assertEquals(0, barChange(Candle(0, 0, 0, 0, 0), null).basisPoints)
    }

    @Test fun volumeFormatting() {
        assertEquals("—", formatVolume(null))
        assertEquals("—", formatVolume(-1))
        assertEquals("850", formatVolume(850))
        assertEquals("1.00K", formatVolume(1_000))
        assertEquals("34.84K", formatVolume(34_840))
        assertEquals("10.00K", formatVolume(9_995))
        assertEquals("1.23M", formatVolume(1_234_567))
    }

    @Test fun countdownOnlyInsideTheOpenBar() {
        val open = 57_600_000L // 16:00 UTC
        assertEquals("32:26", barCountdown(open, 3_600_000, open + 27 * 60_000 + 34_000))
        assertEquals("1:00:00", barCountdown(0, 7_200_000, 3_600_000))
        assertEquals("00:00", barCountdown(0, 60_000, 60_000))
        assertNull(barCountdown(open, 3_600_000, open + 3_600_001))
        assertNull(barCountdown(open, 3_600_000, open - 1))
        assertNull(barCountdown(open, 0, open))
    }

    @Test fun axisLabelsSwitchFromClockToDateForDailyBars() {
        val midnight = 1_798_588_800_000L // 2026-12-30 00:00 UTC
        assertEquals("08:00", axisTimeLabel(midnight, Timeframe.M5))
        assertEquals("09:00", axisTimeLabel(midnight + 3_600_000, Timeframe.ofMinutes(240)))
        assertEquals("12-30", axisTimeLabel(midnight, Timeframe.ofMinutes(1440)))
        assertEquals("12-30", axisTimeLabel(midnight + 3_600_000, Timeframe.ofMinutes(2 * 1440)))
        assertEquals("12-30", axisTimeLabel(midnight + 3_600_000, Timeframe.ofMinutes(1500)), "any interval of a day or longer shows the date")
    }

    @Test fun intradayLabelsCrossMidnightInBeijingButDailyBarsKeepTheirTradingDate() {
        val before = kotlin.time.Instant.parse("2026-12-31T15:59:59Z").toEpochMilliseconds()
        assertEquals("23:59:59", axisTimeLabel(before, Timeframe.ofSeconds(1)))
        assertEquals("00:00:00", axisTimeLabel(before + 1000, Timeframe.ofSeconds(1)))
        assertEquals("2027-01-01 周五 00:00", crosshairTimeLabel(before + 1000, Timeframe.M5))
        val dateOnly = kotlin.time.Instant.parse("2026-12-31T20:00:00Z").toEpochMilliseconds()
        assertEquals("12-31", axisTimeLabel(dateOnly, Timeframe.D1))
        assertEquals("2026-12-31 周四", crosshairTimeLabel(dateOnly, Timeframe.D1))
    }

    @Test fun secondIntervalsLabelTheAxisToTheSecond() {
        val midnight = 1_798_588_800_000L // 2026-12-30 00:00 UTC
        assertEquals("08:00:05", axisTimeLabel(midnight + 5_000, Timeframe.ofSeconds(5)))
        assertEquals("09:02:30", axisTimeLabel(midnight + 3_750_000, Timeframe.ofSeconds(30)))
        assertEquals("09:02", axisTimeLabel(midnight + 3_750_000, Timeframe.M1), "minute intervals keep the short label")
    }
}
