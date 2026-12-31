package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import com.unitrading.app.*

// Both desktop workspaces use the terminal's actual palette, including custom price colours.
internal class IndicatorPalette(c: TradingPalette) {
    val ink = c.Ink
    val text = lerp(c.Ink, c.Muted, .23f)
    val sub = c.Muted
    val dim = lerp(c.Muted, c.Surface, .14f)
    val icon = lerp(c.Muted, c.Surface, .23f)
    val bg = c.Surface
    val screen = c.Chart
    val rail = lerp(c.Surface, c.Shell, .58f)
    val tray = lerp(c.Surface, c.Shell, .52f)
    val input = lerp(c.Surface, c.Raised, .72f)
    val line = c.Border
    val soft = lerp(c.Surface, c.Border, .62f)
    val blue = c.Accent
    val solid = c.Brand
    val onSolid = c.OnBrand
    val selected = c.Selection
    val hi = lerp(c.Surface, c.Selection, .56f)
    val edge = lerp(c.Border, c.Accent, .34f)
    val up = c.UpBody
    val down = c.DownBody
    val upWick = c.UpWick
    val downWick = c.DownWick
    val mint = c.Profit
    val coral = c.Loss
    val gold = c.Caution
    val purple = lerp(c.Accent, c.Loss, .42f)
    val grid = c.Grid
    val scrim = Color.Black.copy(alpha = if (c.Surface.luminance() < .4f) .53f else .25f)
}

internal val LocalIndicatorPalette = staticCompositionLocalOf { IndicatorPalette(themePalette(ThemeSettings())) }
