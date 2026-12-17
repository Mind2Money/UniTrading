package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.UiLanguage
import com.unitrading.app.utcOffsetLabel
import com.unitrading.ui.LocalizedText as Text
import kotlin.time.Instant
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

private data class ZoneOption(val zone: ChartTimeZone, val hours: Int?, val local: LocalDateTime?) {
    val offset = hours?.let(::utcOffsetLabel) ?: "等待行情"
}

private val offsetQuery = Regex("""(?:utc|gmt)?([+-]?[0-9]{1,2})(?::?00)?""", RegexOption.IGNORE_CASE)

private fun List<ZoneOption>.matching(query: String): List<ZoneOption> {
    val term = query.trim().replace('_', ' ')
    if (term.isEmpty()) return this
    val hours = offsetQuery.matchEntire(term.replace(" ", "").replace('−', '-'))?.groupValues?.get(1)?.toIntOrNull()
    if (hours != null) return filter { it.hours == hours }
    return filter { (zone) ->
        zone.region.contains(term) || UiLanguage.ENGLISH.render(zone.region).contains(term, ignoreCase = true) ||
            zone.zoneId.replace('_', ' ').contains(term, ignoreCase = true)
    }
}

@Composable
internal fun ChartTimeZoneDialog(title: String, selected: ChartTimeZone, atMs: Long?, tag: String,
    onDismiss: () -> Unit, navigation: SettingsNavigation? = null, onSelect: suspend (ChartTimeZone) -> Boolean) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    // All previews refer to the same quote, replay instant or alert time. The UI only shows minutes.
    val time = atMs?.takeIf { it > 0 }
    val options = remember(time?.div(60_000L)) {
        val instant = time?.let(Instant::fromEpochMilliseconds)
        ChartTimeZone.entries.map { zone ->
            val local = if (zone.fixedOffsetHours == null) instant?.toLocalDateTime(TimeZone.of(zone.zoneId)) else null
            ZoneOption(zone, zone.offsetHoursAt(time), local)
        }
    }
    val current = options[selected.ordinal]
    val results = remember(options, query) { options.matching(query) }
    fun select(zone: ChartTimeZone) {
        if (saving) return
        saving = true
        saveFailed = false
        scope.launch {
            try {
                if (onSelect(zone)) onDismiss() else saveFailed = true
            } finally { saving = false }
        }
    }
    val picker: @Composable ColumnScope.(Dp) -> Unit = { side ->
        Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = side), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PanelSearch(query, "搜索城市或 UTC 偏移", "$tag-search") { query = it }
            if (saveFailed) Text("时区保存失败，请重试。", color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
            key(query) {
                ZoneResults(results, selected, tag, !saving, ::select)
            }
        }
    }
    if (navigation != null) {
        SettingsPane(title, navigation, !saving, scroll = false, actions = { CurrentZone(current, tag) }) {
            Spacer(Modifier.height(16.dp))
            picker(16.dp)
        }
    } else {
        Dialog({ if (!saving) onDismiss() }, DialogProperties(usePlatformDefaultWidth = false)) {
            ChartSettingsPanel(title, AppIcons.Language, "$tag-picker", 804.dp, "$tag-close", onDismiss,
                emptyList(), 0, { "" }, {}, enabled = !saving, footer = { CurrentZone(current, tag) }, content = picker)
        }
    }
}

@Composable
private fun CurrentZone(option: ZoneOption, tag: String) {
    val text = if (option.zone.fixedOffsetHours == null) option.zone.region else "固定"
    val label = if (option.hours == null) text else "$text · ${option.offset}"
    Row(Modifier.testTag("$tag-current").semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("当前", style = MaterialTheme.typography.labelMedium, color = TradingColors.Muted)
        Row(Modifier.background(TradingColors.Selection, MaterialTheme.shapes.small).padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(AppIcons.Language, null, Modifier.size(16.dp), tint = TradingColors.Accent)
            Text(label, style = MaterialTheme.typography.labelLarge, color = TradingColors.Accent,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun ZoneResults(options: List<ZoneOption>, selected: ChartTimeZone, tag: String, enabled: Boolean, select: (ChartTimeZone) -> Unit) {
    if (options.isEmpty()) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(AppIcons.Search, null, Modifier.size(26.dp), tint = TradingColors.Muted)
            Text("没有匹配的时区", color = TradingColors.Muted, style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    val (regional, fixed) = remember(options) { options.partition { it.zone.fixedOffsetHours == null } }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f)
        val columns = when {
            width >= 690.dp -> 3
            width >= 460.dp -> 2
            else -> 1
        }
        fun Modifier.choice(zone: ChartTimeZone) = testTag("$tag-${zone.name}").selectable(
            selected == zone, enabled = enabled, role = Role.RadioButton, onClick = { select(zone) })
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).selectableGroup()
            .testTag("$tag-options").padding(bottom = 16.dp)) {
            if (regional.isNotEmpty()) {
                ZoneHeading("地区时区", "按当地规则自动调整夏令时")
                if (width >= 610.dp && regional.size >= 3) {
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (item in regional) {
                            val active = item.zone == selected
                            Surface(Modifier.weight(1f).fillMaxHeight(), shape = MaterialTheme.shapes.medium,
                                border = BorderStroke(1.dp, if (active) TradingColors.Accent else TradingColors.Border),
                                color = if (active) TradingColors.Selection else TradingColors.Surface) {
                                ZoneCard(item, active, Modifier.choice(item.zone))
                            }
                        }
                    }
                } else ZoneTable(regional, 1, selected) { Modifier.choice(it) }
            }
            if (fixed.isNotEmpty()) {
                if (regional.isNotEmpty()) Spacer(Modifier.height(18.dp))
                ZoneHeading("固定 UTC 偏移", "全年保持相同偏移")
                ZoneTable(fixed, minOf(columns, fixed.size), selected) { Modifier.choice(it) }
            }
        }
    }
}

@Composable
private fun ZoneHeading(title: String, hint: String) {
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = TradingColors.Ink)
        Text(hint, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
    }
}

@Composable
private fun ZoneCard(item: ZoneOption, active: Boolean, modifier: Modifier) {
    val c = TradingColors
    val type = MaterialTheme.typography
    val ink = if (active) c.Accent else c.Ink
    Column(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(item.zone.region, Modifier.weight(1f), style = type.titleSmall, color = ink)
            if (active) Icon(AppIcons.Check, null, Modifier.size(18.dp), tint = c.Accent)
        }
        item.local?.let { ZoneClock(it, active, compact = false) }
        Text(item.offset, style = type.labelMedium, color = if (active) ink else c.Muted)
    }
}

@Composable
private fun ZoneClock(time: LocalDateTime, active: Boolean, compact: Boolean) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        val style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleLarge
        Text(time.time.toString().take(5), style = style.copy(fontFeatureSettings = "tnum"), maxLines = 1,
            fontWeight = FontWeight.Medium, color = if (active) TradingColors.Accent else TradingColors.Ink)
        Text("周" + "一二三四五六日"[time.dayOfWeek.ordinal], style = MaterialTheme.typography.labelMedium, color = TradingColors.Muted)
    }
}

@Composable
private fun ZoneTable(items: List<ZoneOption>, columns: Int, selected: ChartTimeZone, choice: (ChartTimeZone) -> Modifier) {
    val c = TradingColors
    val type = MaterialTheme.typography
    val height = maxOf(48.dp, LocalMinimumInteractiveComponentSize.current)
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = c.Surface, border = BorderStroke(1.dp, c.Border)) {
        Column {
            items.chunked(columns).forEachIndexed { index, row ->
                if (index > 0) DividerLine()
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    row.forEachIndexed { column, item ->
                        if (column > 0) VerticalDivider(color = c.Border)
                        val active = item.zone == selected
                        Row(Modifier.weight(1f).fillMaxHeight().heightIn(min = height)
                            .background(if (active) c.Selection else Color.Transparent).then(choice(item.zone))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (item.zone.fixedOffsetHours != null) {
                                Box(Modifier.background(if (active) c.Surface else c.Shell, MaterialTheme.shapes.small)
                                    .widthIn(min = 68.dp).padding(horizontal = 6.dp, vertical = 4.dp), contentAlignment = Alignment.Center) {
                                    Text(item.offset, style = type.labelMedium.copy(fontFeatureSettings = "tnum"),
                                        color = if (active) c.Accent else c.Muted, maxLines = 1)
                                }
                            }
                            Text(item.zone.region, Modifier.weight(1f), style = type.bodyMedium,
                                color = if (active) c.Accent else c.Ink, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                            if (item.zone.fixedOffsetHours == null) {
                                item.local?.let { ZoneClock(it, active, compact = true) }
                                Text(item.offset, style = type.labelMedium, color = c.Muted)
                            }
                            if (active) Icon(AppIcons.Check, null, Modifier.size(18.dp), tint = c.Accent)
                        }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}
