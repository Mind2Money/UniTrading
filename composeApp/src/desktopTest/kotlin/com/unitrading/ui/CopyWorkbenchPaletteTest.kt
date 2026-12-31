package com.unitrading.ui

import com.unitrading.app.*
import kotlin.test.*

class CopyWorkbenchPaletteTest {
    @Test fun workbenchAndShelfUseTerminalColorsIncludingCustomOverrides() {
        val custom = ThemeSettings(ThemePreset.TRADINGV, mapOf("PROFIT" to "#39CBB8", "LOSS" to "#EA605D",
            "UP" to "#4DACB9", "UP_WICK" to "#7BCA14", "DOWN" to "#FB237D", "ACCENT" to "#786CED",
            "PAGE" to "#151824", "SURFACE" to "#22273B"))
        val presets = ThemePreset.entries.map { ThemeSettings(it) } + custom
        for (preset in presets) {
            val palette = themePalette(preset, desktop = true)
            val copy = WorkbenchPalette(palette)
            val shelf = IndicatorPalette(palette)
            assertEquals(palette.Surface, copy.paper)
            assertEquals(copy.paper, shelf.bg)
            assertEquals(palette.Shell, copy.bg)
            assertEquals(palette.Brand, shelf.solid)
            assertEquals(shelf.solid, copy.primary)
            assertEquals(palette.OnBrand, copy.onPrimary)
            assertEquals(palette.Selection, shelf.selected)
            assertEquals(shelf.selected, copy.blueBg)
            assertEquals(palette.Profit, copy.tone(1))
            assertEquals(palette.Loss, copy.tone(-1))
            assertEquals(palette.UpBody, shelf.up)
            assertEquals(palette.UpWick, shelf.upWick)
            assertEquals(palette.DownBody, shelf.down)
        }
    }

    @Test fun missingAccountsDatesAndOverflowCannotProduceMisleadingTotals() {
        val leader = CopyAccount("TDV", "SIM-A")
        val other = CopyAccount("Rithmic", "SIM-A")
        val group = CopyGroup(master = leader, followers = listOf(CopyFollower(other)))
        val base = CopyPnl(150, 100, 50, "2026-12-31", 12)
        fun totals(second: CopyPnl) = CopyView(pnl = mapOf(leader to base, other to second)).groupPnl(group)
        assertNull(CopyView(pnl = mapOf(leader to base)).groupPnl(group).total)
        assertNull(totals(base.copy(tradingDay = "2027-01-04")).total)
        assertNull(totals(base.copy(total = Long.MAX_VALUE)).total)
        assertNull(totals(base.copy(floating = null)).floating)
        assertEquals(CopyPnl(300, 200, 100, "2026-12-31", 10), totals(base.copy(updatedAtMs = 10)))
    }
}
