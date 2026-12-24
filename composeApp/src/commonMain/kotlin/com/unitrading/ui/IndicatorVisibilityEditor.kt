package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import com.unitrading.app.UiLanguage
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.unitrading.chart.IndicatorInterval
import com.unitrading.chart.IndicatorIntervalRange
import com.unitrading.chart.IndicatorVisibility
import kotlin.math.roundToInt

internal data class IndicatorRangeDraft(val enabled: Boolean = true, val from: String = "1", val through: String = "") {
    fun value(unit: IndicatorInterval): IndicatorIntervalRange? {
        val start = from.toIntOrNull()?.takeIf { it in 1..unit.maximum } ?: return null
        val end = if (through.isEmpty()) null else through.toIntOrNull()?.takeIf { it in start..unit.maximum } ?: return null
        return IndicatorIntervalRange(enabled, start, end)
    }
}

internal data class IndicatorVisibilityDraft(val intervals: Map<IndicatorInterval, IndicatorRangeDraft> = emptyMap(), val rangeBars: Boolean = true) {
    fun value(): IndicatorVisibility? {
        val ranges = intervals.mapValues { (unit, entry) -> entry.value(unit) ?: return null }
        return IndicatorVisibility(ranges.filterValues { it != IndicatorIntervalRange() }, rangeBars)
    }

    companion object {
        fun from(value: IndicatorVisibility) = IndicatorVisibilityDraft(value.intervals.mapValues { (_, item) ->
            IndicatorRangeDraft(item.enabled, item.from.toString(), item.through?.toString().orEmpty())
        }, value.rangeBars)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun IndicatorVisibilityEditor(draft: IndicatorVisibilityDraft, enabled: Boolean,
    filter: PineSettingsFilter = PineSettingsFilter(), onChange: (IndicatorVisibilityDraft) -> Unit) {
    val type = MaterialTheme.typography
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 460.dp * LocalDensity.current.fontScale
        val unlimited = when {
            maxWidth < 278.dp * LocalDensity.current.fontScale -> "∞"
            !english -> "不限"
            compact -> "∞"
            else -> "Unlimited"
        }
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            var matches = 0
            for (unit in IndicatorInterval.entries) {
                val entry = draft.intervals[unit] ?: IndicatorRangeDraft()
                if (filter.changedOnly && entry == IndicatorRangeDraft()) continue
                if (!filter.matches(unit.label) && !filter.matches(unit.name) &&
                    !filter.matches(when (unit) {
                        IndicatorInterval.MINUTES -> "分钟"
                        IndicatorInterval.SECONDS -> "秒钟"
                        IndicatorInterval.HOURS -> "小时"
                        IndicatorInterval.DAYS -> "日线"
                    })) continue
                matches++
                val label = if (!english) unit.label else when (unit) {
                    IndicatorInterval.SECONDS -> if (compact) "sec" else "Seconds"
                    IndicatorInterval.MINUTES -> if (compact) "min" else "Minutes"
                    IndicatorInterval.HOURS -> if (compact) "hr" else "Hours"
                    IndicatorInterval.DAYS -> if (compact) "day" else "Days"
                }
                val range = entry
                val key = unit.name.lowercase()
                val valid = range.value(unit)
                val defaultMaximum = if (unit == IndicatorInterval.DAYS) unit.maximum else minOf(59, unit.maximum)
                val sliderTop = maxOf(defaultMaximum, range.from.toIntOrNull() ?: 1, range.through.toIntOrNull() ?: 1)
                    .coerceAtMost(unit.maximum)
                fun change(next: IndicatorRangeDraft) = onChange(draft.copy(intervals = draft.intervals + (unit to next)))
                val numbersEnabled = enabled && range.enabled
                val minimum = range.from.toIntOrNull()?.coerceIn(1, sliderTop) ?: 1
                val maximum = range.through.toIntOrNull()?.coerceIn(minimum, sliderTop) ?: sliderTop
                val tag = "indicator-visibility-$key"
                @Composable fun slider(modifier: Modifier) {
                    VisibilitySlider(minimum.toFloat()..maximum.toFloat(), sliderTop.toFloat(), { values ->
                        val start = values.start.roundToInt()
                        val end = values.endInclusive.roundToInt()
                        change(range.copy(from = start.toString(), through = if (end == sliderTop && range.through.isBlank()) "" else end.toString()))
                    }, modifier.testTag("$tag-slider"), enabled = numbersEnabled)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IndicatorCheckbox(label, range.enabled, enabled, tag, Modifier.width(
                        if (english && !compact) 104.dp else if (compact) 68.dp else 78.dp)) {
                        change(if (!it && valid == null) IndicatorRangeDraft(enabled = false) else range.copy(enabled = it))
                    }
                    IndicatorValueField(range.from, { change(range.copy(from = it.filter(Char::isDigit).take(8))) },
                        if (english) "$label minimum" else "$label 最小值", Modifier.weight(1f).testTag("$tag-from"),
                        numbersEnabled, invalid = valid == null, keyboardType = KeyboardType.Number)
                    if (compact) Text("–", color = TradingColors.Muted) else slider(Modifier.weight(2f))
                    IndicatorValueField(range.through, { change(range.copy(through = it.filter(Char::isDigit).take(8))) },
                        if (english) "$label maximum" else "$label 最大值", Modifier.weight(1f).testTag("$tag-through"),
                        numbersEnabled, invalid = valid == null, keyboardType = KeyboardType.Number, placeholder = unlimited)
                }
                if (compact) slider(Modifier.fillMaxWidth())
            }
            if ((!filter.changedOnly || !draft.rangeBars) && (filter.matches("范围图") || filter.matches("Range bars"))) {
                matches++
                IndicatorCheckbox("范围图", draft.rangeBars, enabled, "indicator-visibility-range") { onChange(draft.copy(rangeBars = it)) }
            }
            if (matches == 0) PineEmptyFilter(filter)
            if (draft.value() == null) Text("请输入有效的起止范围。", color = MaterialTheme.colorScheme.error, style = type.bodySmall)
        }
    }
}

@Composable
internal fun IndicatorCheckbox(label: String, checked: Boolean, enabled: Boolean, tag: String, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    Row(modifier.heightIn(min = 42.dp).testTag(tag).toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Checkbox(checked, onCheckedChange = null, modifier = Modifier.size(22.dp), enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun IndicatorValueField(value: String, onChange: (String) -> Unit, label: String, modifier: Modifier = Modifier,
    enabled: Boolean = true, invalid: Boolean = false, keyboardType: KeyboardType = KeyboardType.Text,
    placeholder: String? = null, transformation: VisualTransformation = VisualTransformation.None) {
    val language = LocalLanguage.current
    val scheme = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    var focused by remember { mutableStateOf(false) }
    val border = when {
        invalid -> scheme.error
        focused -> scheme.primary
        else -> scheme.outlineVariant
    }
    BasicTextField(value, onChange, modifier.onFocusChanged { focused = it.isFocused }.semantics { contentDescription = language.render(label) },
        enabled = enabled, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        visualTransformation = transformation, cursorBrush = SolidColor(scheme.primary),
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant),
        decorationBox = { inner ->
            Box(Modifier.fillMaxWidth().heightIn(min = 40.dp)
                .background(if (enabled) TradingColors.Surface else TradingColors.Shell, shape)
                .border(1.dp, border, shape).padding(horizontal = 10.dp),
                contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty() && placeholder != null) Text(placeholder, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                inner()
            }
        })
}
