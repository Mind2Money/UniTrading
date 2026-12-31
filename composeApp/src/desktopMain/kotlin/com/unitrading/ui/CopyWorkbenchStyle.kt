package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import java.util.Locale

internal class WorkbenchPalette(c: TradingPalette) {
    val dark = c.Surface.luminance() < .4f
    val bg = c.Shell
    val paper = c.Surface
    val soft = lerp(paper, c.Raised, .67f)
    val border = c.Border
    val rule = lerp(paper, border, .66f)
    val ink = c.Ink
    val body = lerp(ink, c.Muted, .22f)
    val sub = c.Muted
    val dim = lerp(sub, paper, .16f)
    val blue = c.Accent
    val hover = lerp(paper, c.Selection, .45f)
    val blueBg = c.Selection
    val blueLine = lerp(border, blue, .24f)
    val master = lerp(paper, blueBg, .32f)
    val green = c.Profit
    val greenBg = lerp(paper, green, .10f)
    val red = c.Loss
    val redBg = lerp(paper, red, .10f)
    val redLine = lerp(paper, red, .32f)
    val amber = c.Caution
    val amberBg = lerp(paper, amber, .11f)
    val track = lerp(border, sub, .16f)
    val primary = c.Brand
    val onPrimary = c.OnBrand

    fun tone(value: Long?) = when {
        value == null -> dim
        value > 0 -> green
        value < 0 -> red
        else -> ink
    }
}

internal val LocalWorkbenchPalette = staticCompositionLocalOf {
    WorkbenchPalette(themePalette(com.unitrading.app.ThemeSettings()))
}

@Composable
internal fun WorkbenchTheme(content: @Composable () -> Unit) {
    val base = TradingColors
    val palette = remember(base) { WorkbenchPalette(base) }
    CompositionLocalProvider(LocalWorkbenchPalette provides palette, LocalContentColor provides palette.ink, content = content)
}

internal fun workbenchMoney(value: Long?, usd: Boolean = false): String {
    if (value == null) return "—"
    val cents = value / 10_000
    val sign = when { cents > 0 -> "+"; cents < 0 -> "−"; else -> "" }
    return sign + (if (usd) "$" else "") + String.format(Locale.US, "%,.2f", cents.toBigDecimal().abs().movePointLeft(2))
}

// Vector paths and stroke weights from the approved workbench design.
private val workbenchIcons by lazy {
    mapOf(
        "plus" to "M12 5v14M5 12h14",
        "close" to "M6 6l12 12M18 6 6 18",
        "search" to "M17.5 10.5a7 7 0 1 1-14 0 7 7 0 1 1 14 0ZM16 16l5 5",
        "down" to "m6 9 6 6 6-6",
        "up" to "m6 15 6-6 6 6",
        "right" to "m9 6 6 6-6 6",
        "left" to "m15 6-6 6 6 6",
        "next" to "M4 12h16m-6-6 6 6-6 6",
        "panel" to "M5 4h14q2 0 2 2v12q0 2-2 2H5q-2 0-2-2V6q0-2 2-2ZM9 4v16",
        "copy" to "M9 4h9a2 2 0 0 1 2 2v10M6 8h8q2 0 2 2v9q0 2-2 2H6q-2 0-2-2v-9q0-2 2-2Z",
        "layers" to "m12 3 10 5-10 5L2 8Zm-10 9 10 5 10-5M2 16l10 5 10-5",
        "grid" to "M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z",
        "pulse" to "M2 12h5l3-9 4 18 3-9h5",
        "pause" to "M8 5v14M16 5v14",
        "play" to "m7 4 12 8-12 8z",
        "refresh" to "M20.5 11a8.5 8.5 0 0 0-14-5.5L3.4 9M3.5 4v5h5M3.5 13a8.5 8.5 0 0 0 14 5.5l3.1-3.5M20.5 20v-5h-5",
        "settings" to "M10 3h4l.6 2.3 1.9 1.1 2.3-.6 2 3.4-1.7 1.7v2.2l1.7 1.7-2 3.4-2.3-.6-1.9 1.1L14 21h-4l-.6-2.3-1.9-1.1-2.3.6-2-3.4 1.7-1.7v-2.2L3.2 9.2l2-3.4 2.3.6 1.9-1.1ZM15.2 12a3.2 3.2 0 1 1-6.4 0 3.2 3.2 0 1 1 6.4 0",
        "sliders" to "M3 7h4m4 0h10M3 17h10m4 0h4M11 7a2 2 0 1 1-4 0 2 2 0 1 1 4 0ZM17 17a2 2 0 1 1-4 0 2 2 0 1 1 4 0Z",
        "square" to "M5 4h14q1 0 1 1v14q0 1-1 1H5q-1 0-1-1V5q0-1 1-1ZM9 9l6 6M15 9l-6 6",
        "flat" to "M3 7h12m-4-4 4 4-4 4M21 17H9m4 4-4-4 4-4M19 4v6M5 14v6",
        "info" to "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM12 11v5M12 8h.01",
        "clock" to "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM12 7v5l3.5 2",
        "bell" to "M5 16c1-2 1.5-3.5 1.5-7a5.5 5.5 0 0 1 11 0c0 3.5.5 5 1.5 7l.5 1H4.5zM10 20q2 2 4 0",
        "moon" to "M20.8 14.3A9 9 0 1 1 9.7 3.2a7.5 7.5 0 0 0 11.1 11.1Z",
        "sun" to "M17 12a5 5 0 1 1-10 0 5 5 0 0 1 10 0ZM12 2v2m0 16v2M2 12h2m16 0h2M5 5l1.5 1.5M19 19l-1.5-1.5M5 19l1.5-1.5M19 5l-1.5 1.5",
        "expand" to "M4 9V4h5m6 0h5v5m0 6v5h-5M9 20H4v-5",
        "shrink" to "M9 4v5H4m16 0h-5V4M4 15h5v5m6 0v-5h5",
        "check" to "m4 12 5 5L20 6",
        "checked" to "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM8 12l3 3 5-6",
        "warn" to "M10.3 4Q12 1 13.7 4l8.1 14q1.1 2-1.2 2H3.4q-2.3 0-1.2-2ZM12 9v4M12 16.5h.01",
        "help" to "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM9.5 9a2.5 2.5 0 1 1 3.9 2.1Q12 12 12 13.5M12 16.8h.01",
        "signal" to "M4 19v-2m5 2v-6m5 6V9m5 10V5",
        "network" to "M10 3h4q1 0 1 1v4q0 1-1 1h-4q-1 0-1-1V4q0-1 1-1ZM12 9v4M5 15v-2h14v2M2 15h6v6H2zM16 15h6v6h-6z",
        "filter" to "M3 5h18M6 12h12M9 19h6",
        "download" to "M12 3v12m-5-5 5 5 5-5M4 15v5h16v-5",
        "shield" to "M12 2.5Q16 5 20 5v6q0 7-8 10.5Q4 18 4 11V5q4 0 8-2.5Zm-4 9.4 2.8 2.8 5.3-5.4",
        "crown" to "m3 6 4.8 4.5L12 4l4.2 6.5L21 6l-2.2 10H5.2zM6 20h12",
        "user" to "M16 8a4 4 0 1 1-8 0 4 4 0 1 1 8 0ZM4 20a8 6 0 0 1 16 0",
        "add" to "M13 8a4 4 0 1 1-8 0 4 4 0 1 1 8 0ZM2 20a7 6 0 0 1 13-3m4-7v8m-4-4h8",
        "link" to "M10 13.5a4.5 4.5 0 0 0 6.5 0L20 10a4.5 4.5 0 0 0-6.5-6.5l-2 2m1 13-2 2A4.5 4.5 0 1 1 4 14l3.5-3.5a4.5 4.5 0 0 1 6.5 0",
        "more" to "M5 12h.01M12 12h.01M19 12h.01",
        "edit" to "M4 20l4.5-1L20 7.5 16.5 4 5 15.5ZM14 6.5l3.5 3.5",
        "reset" to "M3 5v5h5M4 10a8.5 8.5 0 1 1 .6 5M12 8v4l3 2",
        "log" to "M6 3h12q1 0 1 1v16q0 1-1 1H6q-1 0-1-1V4q0-1 1-1ZM9 8h6M9 12h6M9 16h3",
        "chart" to "M4 4v16h17M8 15l4-5 3 2 5-7",
        "swap" to "M3 7h17l-4-4M21 17H4l4 4",
        "trash" to "M4 6h16M9 6V3h6v3m-9 1 1 14h10l1-14M10 10v7m4-7v7",
        "flask" to "M9 3h6M10 3v6L4 19q-1 2 2 2h12q3 0 2-2L14 9V3M8 14h8",
        "eye" to "M2 12q10-16 20 0-10 16-20 0ZM15 12a3 3 0 1 1-6 0 3 3 0 1 1 6 0Z",
        "tool" to "m15 3-4 4 5 5 4-4A6 6 0 0 1 13 15l-6 6a2.8 2.8 0 0 1-4-4l6-6a6 6 0 0 1 6-8Z",
    ).mapValues { (name, data) ->
        val width = when (name) { "more" -> 3.4f; "pause", "signal" -> 2.7f; else -> 1.8f }
        ImageVector.Builder("Workbench$name", 24.dp, 24.dp, 24f, 24f).apply {
            addPath(addPathNodes(data), stroke = SolidColor(Color.Black), strokeLineWidth = width,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
        }.build()
    }
}

@Composable
internal fun WorkbenchIcon(name: String, tint: Color, size: Dp = 16.dp) {
    Icon(workbenchIcons.getValue(name), null, Modifier.size(size), tint)
}

@Composable
internal fun WorkbenchButton(label: String, icon: String, tag: String, primary: Boolean = false,
                             danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val p = LocalWorkbenchPalette.current
    val sizing = LocalCopySizing.current
    val narrow = sizing.width <= 920.dp
    val interaction = remember { MutableInteractionSource() }
    val hover by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(7.dp)
    val ink = when { !enabled -> p.dim; primary -> p.onPrimary; danger -> p.red; hover -> p.blue; else -> p.body }
    val bg = when {
        !enabled -> p.track
        primary -> if (hover) lerp(p.primary, p.onPrimary, .10f) else p.primary
        !hover -> p.paper
        danger -> p.redBg
        else -> p.hover
    }
    val edge = when { primary -> bg; danger -> p.redLine; hover -> p.blueLine; else -> p.border }
    Row(Modifier.height(if (sizing.compact) 34.dp else 36.dp).testTag(tag).clip(shape)
        .background(bg).border(1.dp, edge, shape).hoverable(interaction)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = if (narrow) 10.dp else 15.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        WorkbenchIcon(icon, ink)
        Text(label, color = ink, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        if (danger) WorkbenchIcon("down", ink, 13.dp)
    }
}
