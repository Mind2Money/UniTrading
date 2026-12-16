package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.delay

private val dayLabels = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

// Preserve partially typed times while changing alert type or configuring a channel.
internal data class AlertScheduleDraft(
    val custom: Boolean, val selection: AlertSchedule, val start: String, val end: String,
) {
    companion object {
        fun from(schedule: AlertSchedule?): AlertScheduleDraft {
            val base = schedule ?: AlertSchedule()
            return AlertScheduleDraft(schedule != null, base, clockText(base.startMinute), clockText(base.endMinute))
        }
    }
    fun value(): AlertSchedule? = if (!custom) null else selection.copy(
        startMinute = alertMinute(start) ?: -1, endMinute = alertMinute(end) ?: -1)
}

internal fun AlertSchedule.summary(language: UiLanguage): String {
    val week = when (days) {
        alertWeekdays -> language.render("周一至周五")
        alertEveryDay -> language.render("每天")
        else -> days.sorted().joinToString(" ") { language.render(dayLabels[it - 1]) }
    }
    val next = if (overnight) language.render("次日") + " " else ""
    val region = if (zone.fixedOffsetHours == null) language.render(zone.region) else zone.label.substringBefore(' ')
    return "$week  ·  ${clockText(startMinute)}–$next${clockText(endMinute)}  ·  $region"
}

@Composable
internal fun ScheduleBoundary(schedule: AlertSchedule, now: Long, expires: Long? = null) {
    val lang = LocalLanguage.current
    val window = schedule.currentOrNext(now)
    if (expires != null && window.start >= expires) {
        AlertLabel("到期前无监控时段")
    } else if (window.end != Long.MAX_VALUE) {
        val open = now in window
        val edge = if (open) window.end else window.start
        val label = if (open) "本次结束（设备时间）" else "下次开始（设备时间）"
        AlertLabel(lang.render(label) + "  " + alertTime(edge).take(16))
    }
}

@Composable
internal fun AlertScheduleFields(draft: AlertScheduleDraft, change: (AlertScheduleDraft) -> Unit) {
    val c = TradingColors
    val style = MaterialTheme.typography.labelLarge
    val selected = draft.selection
    val language = LocalLanguage.current
    Column(Modifier.fillMaxWidth().testTag("alert-schedule"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { AlertLabel("监控时段") }
            Row(Modifier.clip(AlertShape).background(alertFill).padding(3.dp)) {
                for (custom in listOf(false, true)) {
                    val active = draft.custom == custom
                    val tag = if (custom) "alert-schedule-custom" else "alert-schedule-always"
                    Box(Modifier.heightIn(min = 34.dp).clip(AlertShape)
                        .then(if (active) Modifier.background(c.Accent.copy(alpha = .13f)) else Modifier)
                        .testTag(tag).selectable(active, role = Role.RadioButton) { change(draft.copy(custom = custom)) }
                        .padding(horizontal = 14.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
                        Text(if (custom) "自定义" else "不限时段", style = style, color = if (active) c.Accent else c.Muted)
                    }
                }
            }
        }
        if (!draft.custom) return@Column
        var now by remember { mutableLongStateOf(alertNow()) }
        LaunchedEffect(Unit) {
            while (true) { delay(60_000L - alertNow().mod(60_000L)); now = alertNow() }
        }
        var pickZone by remember { mutableStateOf(false) }
        if (pickZone) ChartTimeZoneDialog("监控时区", selected.zone, now, "alert-schedule-zone",
            { pickZone = false }, regionsFirst = true) { zone ->
            change(draft.copy(selection = selected.copy(zone = zone)))
            true
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 42.dp).clip(AlertShape).background(alertFill)
            .border(1.dp, alertBorder, AlertShape).testTag("alert-schedule-zone")
            .clickable(role = Role.Button) { pickZone = true }.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(AppIcons.History, null, Modifier.size(17.dp), c.Muted)
            Text("监控时区", color = c.Muted, style = style)
            Spacer(Modifier.weight(1f))
            Text(selected.zone.labelAt(now), color = c.Ink, style = style)
            Icon(AppIcons.ExpandMore, null, Modifier.size(16.dp), c.Muted)
        }
        val schedule = remember(draft) { checkNotNull(draft.value()) }
        val valid = schedule.validation() == null
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AlertInput("开始时间", "alert-schedule-start", draft.start, Modifier.weight(1f), placeholder = "09:30") {
                change(draft.copy(start = it))
            }
            AlertInput(if (valid && schedule.overnight) "结束时间（次日）" else "结束时间",
                "alert-schedule-end", draft.end, Modifier.weight(1f), placeholder = "16:00") {
                change(draft.copy(end = it))
            }
        }
        fun choose(days: Set<Int>) = change(draft.copy(selection = selected.copy(days = days)))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { AlertLabel("监控日") }
            Text("周一至周五", Modifier.clip(AlertShape).testTag("alert-days-weekdays")
                .clickable { choose(alertWeekdays) }.padding(7.dp), style = style, color = c.Accent)
            Text("每天", Modifier.clip(AlertShape).testTag("alert-days-all")
                .clickable { choose(alertEveryDay) }.padding(7.dp), style = style, color = c.Accent)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (day in 1..7) {
                val on = day in selected.days
                Box(Modifier.weight(1f).heightIn(min = 38.dp).clip(AlertShape)
                    .background(if (on) c.Accent.copy(alpha = .12f) else alertFill)
                    .border(1.dp, if (on) c.Accent.copy(alpha = .55f) else alertBorder, AlertShape)
                    .testTag("alert-day-$day").toggleable(on, role = Role.Checkbox) { enable ->
                        choose(if (enable) selected.days + day else selected.days - day)
                    }, contentAlignment = Alignment.Center) {
                    Text(dayLabels[day - 1], color = if (on) c.Accent else c.Muted, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        if (valid) {
            ScheduleBoundary(schedule, now)
            val zoneNote = if (schedule.zone.fixedOffsetHours == null) "地区时区自动适配夏令时。" else "固定 UTC 偏移不随夏令时变化。"
            val dayNote = if (schedule.overnight) "跨午夜时按开始日选择星期。" else "到结束时间即停止监控。"
            AlertNote(language.render(zoneNote) + " " + language.render(dayNote))
        }
    }
}
