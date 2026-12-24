package com.unitrading.chart

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons
import com.unitrading.ui.TradingColors
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Timeframe
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.render
import kotlin.math.abs
import kotlin.math.roundToInt

/** Swiping cycles favorites only. The full list remains reachable even with no favorites. */
internal fun phoneFavoritePeriods(favorites: List<Timeframe>) = favorites.distinct().sortedBy { it.seconds }

@Composable
internal fun PhoneIntervalPicker(
    current: Timeframe, rangeTicks: Int?, options: IntervalOptions, choose: (Timeframe) -> Unit, inline: Boolean = false,
) = key(current, rangeTicks) {
    val entries = remember(options.favorites) { phoneFavoritePeriods(options.favorites) }
    val allPeriods = remember(options.custom, options.favorites, current) {
        (Timeframe.presets + options.custom + options.favorites + current).distinct().sortedBy { it.seconds }
    }
    var custom by remember { mutableStateOf(false) }
    val index = entries.indexOf(current)
    val insertion = if (index < 0) entries.count { it.seconds < current.seconds } else null
    val initial = insertion?.mod(entries.size.coerceAtLeast(1)) ?: index
    val colors = TradingColors
    val language = LocalLanguage.current
    if (custom) Dialog({ custom = false }, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.imePadding().widthIn(max = 346.dp).fillMaxWidth(.92f),
            shape = RoundedCornerShape(14.dp), color = colors.Surface, border = BorderStroke(1.dp, colors.Border)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                CustomIntervalRow { frame ->
                    custom = false
                    options.onAddCustom(frame)
                    if (frame != current || rangeTicks != null) choose(frame)
                }
                TextButton({ custom = false }, Modifier.align(Alignment.End).padding(end = 10.dp)) { Text("取消") }
            }
        }
    }
    val scheme = MaterialTheme.colorScheme
    val favorite: @Composable (Timeframe) -> Unit = { frame ->
        val starred = frame in entries
        ActionIcon(if (starred) AppIcons.Star else AppIcons.StarBorder,
            if (starred) "取消收藏 ${frame.label}" else "收藏 ${frame.label}",
            "interval-favorite-${frame.id}", Modifier.size(40.dp),
            tint = if (starred) colors.Accent else colors.Muted, iconSize = 18.dp) {
            options.onToggleFavorite(frame)
        }
    }
    PhoneChartWheel(entries, initial, "phone-interval-wheel", { it.label },
        LocalLanguage.current.render("选择图表周期"),
        if (inline) Modifier.fillMaxHeight().widthIn(min = 48.dp)
        else Modifier.fillMaxHeight().widthIn(min = 56.dp).background(scheme.secondaryContainer),
        choose = { if (rangeTicks != null || it != current) choose(it) },
        panel = { wheel, dismiss ->
            var browse by remember { mutableStateOf(entries.isEmpty() || current !in entries) }
            Column(Modifier.width(268.dp).padding(vertical = 6.dp).testTag("phone-period-panel"),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("周期", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    TextButton({ dismiss(); custom = true }, Modifier.testTag("phone-period-custom")) {
                        Icon(AppIcons.Add, null, Modifier.size(16.dp))
                        Text("自定义周期", style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (options.favorites.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp).horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(AppIcons.Star, language.render("收藏"), Modifier.size(16.dp), tint = colors.Accent)
                        options.favorites.forEach { frame ->
                            TextButton({ dismiss(); if (frame != current || rangeTicks != null) choose(frame) },
                                Modifier.widthIn(min = 44.dp).testTag("phone-quick-${frame.id}"), contentPadding = PaddingValues(horizontal = 7.dp)) {
                                Text(frame.shortLabel, style = MaterialTheme.typography.labelMedium,
                                    color = if (frame == current) colors.Accent else colors.Ink)
                            }
                        }
                    }
                }
                HorizontalDivider(color = colors.Border)
                if (entries.isEmpty()) {
                    Text("点击星标，将周期加入滚轮", Modifier.padding(8.dp),
                        style = MaterialTheme.typography.labelMedium, color = colors.Muted)
                } else {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                        for (all in listOf(false, true)) {
                            TextButton({ browse = all }, Modifier.weight(1f)
                                .testTag(if (all) "phone-period-all" else "phone-period-stars")) {
                                Text(if (all) "全部周期" else "收藏周期",
                                    color = if (browse == all) colors.Accent else colors.Muted)
                            }
                        }
                    }
                }
                if (browse || entries.isEmpty()) {
                    Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())
                        .testTag("phone-period-list")) {
                        for (frame in allPeriods) {
                            Row(Modifier.fillMaxWidth().heightIn(min = 42.dp)
                                .clickable { dismiss(); if (frame != current || rangeTicks != null) choose(frame) }
                                .padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(frame.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                                    color = if (frame == current) colors.Accent else colors.Ink)
                                favorite(frame)
                            }
                        }
                    }
                } else wheel()
            }
        },
        accessory = favorite, insertion = insertion) { position ->
        val cursor = position ?: initial.toFloat()
        val nearest = cursor.roundToInt()
        val style = MaterialTheme.typography.labelMedium
        // Keep the touch target fixed while passing longer labels.
        Text(rangeTicks?.let { "${it}r" } ?: current.shortLabel, Modifier.padding(start = if (inline) 5.dp else 10.dp, end = if (inline) 18.dp else 10.dp), style = style, maxLines = 1,
            color = if (position == null) scheme.onSecondaryContainer else Color.Transparent)
        if (position == null && inline) {
            Icon(AppIcons.ExpandMore, null, Modifier.align(Alignment.CenterEnd).size(17.dp), tint = colors.Ink)
        } else if (position == null && entries.isNotEmpty()) {
            Icon(AppIcons.ExpandLess, null, Modifier.align(Alignment.TopCenter).offset(y = (-2).dp).size(12.dp)
                .testTag("period-roll-up"), tint = scheme.onSecondaryContainer.copy(alpha = .72f))
            Icon(AppIcons.ExpandMore, null, Modifier.align(Alignment.BottomCenter).offset(y = 2.dp).size(12.dp)
                .testTag("period-roll-down"), tint = scheme.onSecondaryContainer.copy(alpha = .72f))
        } else if (position != null && entries.isNotEmpty()) {
            val first = if (entries.size > 2 || (entries.size == 2 && cursor < nearest)) nearest - 1 else nearest
            for (i in first until first + minOf(3, entries.size)) {
                Text(entries[i.mod(entries.size)].shortLabel, Modifier.graphicsLayer {
                    translationY = (i - cursor) * 17.dp.toPx()
                    alpha = (1f - .72f * abs(i - cursor)).coerceIn(0f, 1f)
                }, style = style, color = scheme.onSecondaryContainer, maxLines = 1)
            }
        }
    }
}
