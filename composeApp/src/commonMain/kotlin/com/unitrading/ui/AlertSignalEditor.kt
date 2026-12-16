package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.Timeframe
import com.unitrading.chart.*
import com.unitrading.ui.LocalizedText as Text

internal fun AlertRule.withSignal(next: IndicatorSignal?, message: String? = null): AlertRule {
    val auto = name == "$symbol · ${signal?.description ?: com.unitrading.broker.formatFixed(price, decimals)}".take(80)
    val display = next?.description ?: com.unitrading.broker.formatFixed(price, decimals)
    return copy(signal = next, name = if (auto) "$symbol · $display".take(80) else name,
        condition = if (next?.mode == signal?.mode && next?.config?.kind == signal?.config?.kind) condition
            else next?.defaultCondition ?: AlertCondition.CROSS,
        frequency = when {
            next?.dynamic == true && signal?.dynamic != true -> AlertFrequency.EVERY
            next != null && signal == null -> AlertFrequency.BAR
            else -> frequency
        },
        source = if (next == null) source else AlertPrice.AUTO, upper = null,
        template = message?.take(1000) ?: if (signal?.mode == SignalMode.PINE && next?.mode != SignalMode.PINE) "" else template)
}

@Composable
internal fun AlertTypePicker(rule: AlertRule, initial: AlertRule, change: (AlertRule) -> Unit) {
    val selected = if (rule.signal == null) 0 else 1
    Row(Modifier.fillMaxWidth().clip(AlertShape).background(alertFill).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        listOf("价格", "指标").forEachIndexed { index, title ->
            val active = index == selected
            Box(Modifier.weight(1f).height(34.dp).clip(AlertShape)
                .then(if (active) Modifier.background(TradingColors.Accent.copy(alpha = .15f)) else Modifier)
                .testTag("alert-type-$index").selectable(active, role = Role.Tab) {
                    if (!active) {
                        val next = if (index == 0) null else initial.signal
                            ?: IndicatorSignal(IndicatorConfig("alert", IndicatorKind.EXPMA))
                        change(rule.withSignal(next, initial.template.takeIf { next?.mode == SignalMode.PINE }))
                    }
                }, contentAlignment = Alignment.Center) {
                Text(title, color = if (active) TradingColors.Accent else TradingColors.Muted, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun SignalNumber(label: String, tag: String, value: Double, modifier: Modifier, change: (Double) -> Unit) {
    var text by remember(tag) { mutableStateOf(formatParam(value)) }
    AlertInput(label, tag, text, modifier, numeric = true) { raw ->
        text = raw.take(14)
        change(text.toDoubleOrNull()?.takeIf { it.isFinite() } ?: Double.NaN)
    }
}

@Composable
internal fun AlertSignalFields(rule: AlertRule, initial: AlertRule, choices: List<PineAlertChoice>,
    fromLegend: List<Pair<String, String>>, change: (AlertRule) -> Unit) {
    val s = checkNotNull(rule.signal)
    val config = s.config
    val kind = config.kind
    fun update(next: IndicatorSignal) = change(rule.withSignal(next))
    val modes = kind.signalModes()
    // Keep an edited rule's original snapshot selectable even after the chart indicator was removed.
    val options = remember(choices, initial.signal, fromLegend) {
        val saved = initial.signal?.takeIf { it.mode == SignalMode.PINE }
        val available = choices.toMutableList()
        if (saved != null) {
            val old = available.firstOrNull { it.config == saved.config }
            if (old == null || fromLegend.isNotEmpty()) {
                available.remove(old)
                available.add(0, PineAlertChoice(saved.config, saved.config.indicatorTitle(), fromLegend,
                    hasDynamicAlerts(saved.config.pineSource.orEmpty())))
            }
        }
        available.mapIndexed { index, choice -> "pine-$index" to choice }.toMap()
    }
    val current = options.entries.firstOrNull { it.value.config == config }
    val kinds = IndicatorKind.entries.filter { it != IndicatorKind.PINE }.associateBy { it.name }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AlertSelect("指标", "alert-kind", current?.key ?: kind.name, options.keys.toList() + kinds.keys,
            { key ->
                val item = options[key]
                when {
                    item != null -> "Pine · ${item.title}"
                    key == IndicatorKind.EXPMA.name -> "EMA · EXPMA"
                    else -> kinds[key]?.label ?: config.indicatorTitle()
                }
            }, Modifier.weight(1f)) { selected ->
            val choice = options[selected]
            when {
                choice == null -> {
                    val next = kinds.getValue(selected)
                    update(initial.signal?.takeIf { it.config.kind == next } ?: IndicatorSignal(IndicatorConfig("alert", next)))
                }
                choice.config == config -> Unit
                choice.config == initial.signal?.config -> change(rule.withSignal(initial.signal, initial.template))
                else -> change(rule.withSignal(choice.firstSignal(), choice.conditions.firstOrNull()?.second.orEmpty()))
            }
        }
        AlertSelect("周期", "alert-frame", rule.frame, (listOf(initial.frame) + Timeframe.presets).distinct(),
            { it.label }, Modifier.weight(1f)) { change(rule.copy(frame = it)) }
    }
    if (kind == IndicatorKind.PINE) {
        val pine = current?.value?.conditions.orEmpty()
        val dynamic = current?.value?.dynamic ?: s.dynamic
        val original = initial.signal?.takeIf { it.config.pineSource == config.pineSource && it.pineIndex >= 0 }
        val indices = (pine.indices.toList() + (if (dynamic) listOf(-1) else emptyList()) +
            listOfNotNull(original?.pineIndex, s.pineIndex)).distinct()
        AlertSelect("Pine 条件", "alert-pine", s.pineIndex, indices,
            { i -> if (i == -1) "任意 alert() 函数调用" else
                (pine.getOrNull(i)?.first ?: original?.takeIf { it.pineIndex == i }?.pineTitle ?: s.pineTitle)
                    .ifBlank { "#${i+1}" } },
            enabled = indices.size > 1) { index ->
            if (index == s.pineIndex) return@AlertSelect
            val (title, message) = pine.getOrNull(index)
                ?: original?.takeIf { it.pineIndex == index }?.let { it.pineTitle to initial.template } ?: ("" to "")
            change(rule.withSignal(s.copy(pineIndex = index, pineTitle = title), message))
        }
        if (s.dynamic) AlertNote("默认按脚本频率发送。可用自定义消息中的脚本消息变量引用实时内容。")
    } else {
        if (kind.params.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            kind.params.forEach { param ->
                SignalNumber(if (param.key == "period") "指标周期" else param.label, "alert-param-$kind-${param.key}",
                    config.param(param.key), Modifier.weight(1f)) { value ->
                    update(s.copy(config = config.copy(params = config.params + (param.key to value))))
                }
            }
        }
        if (modes.size > 1) AlertSelect("比较方式", "alert-mode", s.mode, modes, { it.label }) {
            update(s.copy(mode = it, line = 0, other = 1))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (kind.lines.size > 1) AlertSelect("指标线", "alert-line", s.line, kind.lines.indices.toList(),
                { kind.lines[it].name }, Modifier.weight(1f)) { update(s.copy(line = it, other = if (it == s.other) s.line else s.other)) }
            AlertSelect("触发条件", "alert-condition", rule.condition, AlertCondition.entries.filterNot { it.zone },
                { it.label }, Modifier.weight(1f)) { change(rule.copy(condition = it)) }
            when (s.mode) {
                SignalMode.LINES -> AlertSelect("对比线", "alert-other", s.other, kind.lines.indices.filter { it != s.line },
                    { kind.lines[it].name }, Modifier.weight(1f)) { update(s.copy(other = it)) }
                SignalMode.PAIR, SignalMode.VOLUME -> SignalNumber(if (s.mode == SignalMode.VOLUME) "均量周期" else "对比周期",
                    "alert-period-$kind", s.period.toDouble(), Modifier.weight(1f)) {
                    update(s.copy(period = if (it % 1.0 == 0.0) it.toInt() else 0))
                }
                SignalMode.LEVEL -> SignalNumber("阈值", "alert-threshold-$kind", s.level, Modifier.weight(1f)) {
                    update(s.copy(level = it))
                }
                else -> Unit
            }
        }
        if (s.mode == SignalMode.VOLUME) SignalNumber("前 N 根已收盘均量的倍数", "alert-multiplier",
            s.level, Modifier.fillMaxWidth()) { update(s.copy(level = it)) }
    }
    AlertNote("保存当前参数，使用该行情源的完整时段。切换品种或关闭图表后继续本机监控。")
}
