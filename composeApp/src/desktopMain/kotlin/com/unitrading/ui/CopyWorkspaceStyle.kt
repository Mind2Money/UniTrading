package com.unitrading.ui

import androidx.compose.foundation.*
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.unitrading.app.*

/** Thin line symbols from the desktop Copy workspace, tinted by the terminal theme. */
internal object CopyGlyph {
    private fun icon(name: String, path: String, width: Float = 1.8f) =
        ImageVector.Builder("Copy$name", 24.dp, 24.dp, 24f, 24f).apply {
            addPath(addPathNodes(path), stroke = SolidColor(Color.Black), strokeLineWidth = width,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
        }.build()

    val Crown by lazy { icon("crown", "M3 6l5 5 4-7 4 7 5-5-2 11H5zM6 20h12") }
    val Link by lazy { icon("link", "M9 15l6-6m-5-2 3-3a5 5 0 0 1 7 7l-3 3m-3 3-3 3a5 5 0 0 1-7-7l3-3") }
    val Shield by lazy { icon("shield", "M12 2l8 3v6q0 7-8 11-8-4-8-11V5zM8.5 12l2.5 2.5 4.5-5") }
    val Pause by lazy { icon("pause", "M8 5v14m8-14v14", 3f) }
    val Play by lazy { icon("play", "M6 4l13 8-13 8V4z") }
    val Filter by lazy { icon("filter", "M3 5h18M6 12h12M10 19h4") }
    val Out by lazy { icon("out", "M4 5h10v4m0 6v4H4zM9 12h12m-3-3 3 3-3 3") }
    val Info by lazy { icon("info", "M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0zM12 11v5m0-9v.2") }
    val Sync by lazy { icon("sync", "M3 10a9 9 0 0 1 15-5l2 2m0-5v5h-5M21 14a9 9 0 0 1-15 5l-2-2m0 5v-5h5") }
    val Download by lazy { icon("download", "M4 15v5h16v-5M12 3v12m-5-5 5 5 5-5") }
    val List by lazy { icon("list", "M3 5h18M3 12h18M3 19h18") }
    val Plus by lazy { icon("plus", "M12 4v16M4 12h16") }
    val Search by lazy { icon("search", "M18 10.5a7.5 7.5 0 1 1-15 0 7.5 7.5 0 0 1 15 0zM16 16l5 5") }
    val Adjust by lazy { icon("adjust", "M4 6h8m4 0h4M4 12h3m4 0h9M4 18h10m4 0h2M12 4v4m-5 2v4m7 2v4") }
    val Down by lazy { icon("down", "M6 9l6 6 6-6") }
    val Right by lazy { icon("right", "M9 5l7 7-7 7") }
    val Gear by lazy { icon("gear", "M9 3l.5-1h5l.8 2.6 2 .9L20 5l2 4-2 2v2l2 2-2.5 4-2.8-.6-1.7 1-.7 2.6H10l-.9-2.6-2-.9-2.5.5-2.4-4 2-2v-2l-2-2L4.5 5 7 5.6 9 4.5z M15.5 12a3.5 3.5 0 1 1-7 0 3.5 3.5 0 0 1 7 0z") }
    val Expand by lazy { icon("expand", "M4 9V4h5M15 4h5v5M4 15v5h5M15 20h5v-5") }
    val Shrink by lazy { icon("shrink", "M9 4v5H4m11-5v5h5M4 15h5v5m6 0v-5h5") }
    val Warn by lazy { icon("warn", "M10.3 4L2 18a2 2 0 0 0 2 3h16a2 2 0 0 0 2-3L13.7 4q-1.7-3-3.4 0zM12 9v5m0 3v.15") }
}

internal data class CopySizing(val width: Dp, val height: Dp, val english: Boolean = false) {
    val large = width >= 1580.dp
    val tight = width <= 1320.dp
    val compact = height <= 850.dp
    val drawer = width <= 1120.dp
    val side = when { large -> 244; tight -> 207; else -> 222 }.dp
    val inset = when { width <= 920.dp -> 12; tight -> 16; large -> 28; else -> 24 }.dp
    val row = when { width <= 920.dp -> 52; compact -> 51; large -> 62; else -> 59 }.dp
    val text = if (large) 14.sp else 13.sp
    val gap = when { compact || width <= 920.dp -> 12; large -> 18; tight -> 14; else -> 16 }.dp
    val header = when { compact || width <= 920.dp -> 48; large -> 58; else -> 55 }.dp
    val radius = if (compact || width <= 920.dp) 10.dp else 12.dp
}
internal val LocalCopySizing = staticCompositionLocalOf { CopySizing(1371.dp, 894.dp) }

internal val TradingPalette.copyBorder get() = Border.copy(alpha = .72f)
internal val TradingPalette.copyLine get() = Border.copy(alpha = .49f)
internal val TradingPalette.copyTint get() = Accent.copy(alpha = if (Surface.luminance() > .4f) .048f else .10f)
internal val TradingPalette.copyRaised get() = Raised.copy(alpha = .76f)

@Composable
internal fun CopyBadge(label: String, color: Color = TradingColors.Muted, dot: Boolean = false,
                       count: Boolean = false, selected: Boolean = false) {
    val c = TradingColors
    val bg = when {
        count && !selected -> c.copyRaised
        color == c.Accent || selected -> c.Selection
        else -> color.copy(alpha = .095f)
    }
    Row(Modifier.background(bg, RoundedCornerShape(5.dp)).padding(if (count) 6.dp else 7.dp, if (count) 2.dp else 3.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        if (dot) StatusDot(color, size = 6.dp)
        Text(label, fontSize = if (count) 11.sp else 12.sp, lineHeight = if (count) 15.sp else 17.sp,
            fontWeight = if (count) FontWeight.SemiBold else FontWeight.Medium,
            color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun CopyButton(label: String, icon: ImageVector, tag: String, modifier: Modifier = Modifier,
                        tone: Color = TradingColors.Muted, fill: Color = Color.Transparent, border: Color? = null,
                        down: Boolean = false, enabled: Boolean = true, height: Dp = 32.dp, fontSize: TextUnit = 12.sp,
                        padding: Dp = 9.dp, onClick: () -> Unit) {
    val shape = RoundedCornerShape(7.dp)
    val ink = if (enabled) tone else TradingColors.Muted
    Row(modifier.height(height).testTag(tag).clip(shape).background(if (enabled) fill else TradingColors.Raised)
        .then(if (border == null) Modifier else Modifier.border(1.dp, border, shape))
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = padding),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)) {
        Icon(icon, null, Modifier.size(if (height < 33.dp) 14.dp else 16.dp), ink)
        Text(label, Modifier.weight(1f, fill = false), fontSize = fontSize, lineHeight = 17.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis, color = ink, fontWeight = FontWeight.Medium)
        if (down) Icon(CopyGlyph.Down, null, Modifier.size(13.dp), ink)
    }
}

internal fun CopyView.label(key: CopyAccount) =
    accounts.firstOrNull { it.account == key }?.alias?.takeIf(String::isNotBlank) ?: key.account

internal fun CopyChoice?.channel(key: CopyAccount): String {
    val name = this?.login?.trim().orEmpty()
    val broker = when {
        key.broker.contains("rithmic", true) -> "Rithmic"
        key.broker.contains("tradovate", true) || key.broker.startsWith("TDV", true) -> "TDV"
        else -> ""
    }
    return when {
        name.isBlank() -> broker.ifBlank { key.broker }
        broker.isBlank() || name.contains(broker, true) || name.contains("Tradovate", true) -> name
        else -> "$broker · $name"
    }
}

internal fun Long.contracts() = toBigDecimal().movePointLeft(2).abs().stripTrailingZeros().toPlainString()

internal fun Long.positionLabel(t: CopyWords) = when {
    this > 0 -> t("多 ${contracts()}", "Long ${contracts()}")
    this < 0 -> t("空 ${contracts()}", "Short ${contracts()}")
    else -> t("空仓", "Flat")
}
