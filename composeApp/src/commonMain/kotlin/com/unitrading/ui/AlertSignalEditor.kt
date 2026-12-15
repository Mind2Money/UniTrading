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
    val selected = when { rule.signal == null -> 0; rule.signal.gap -> 2; else -> 1 }
    Row(Modifier.fillMaxWidth().clip(AlertShape).background(alertFill).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        listOf("价格", "指标", "FVG").forEachIndexed { index, title ->
            val active = index == selected
            Box(Modifier.weight(1f).height(34.dp).clip(AlertShape)
                .then(if (active) Modifier.background(TradingColors.Accent.copy(alpha = .15f)) else Modifier)
                .testTag("alert-type-$index").selectable(active, role = Role.Tab) {
                    if (!active) {
                        val next = when (index) {
                            0 -> null
                            1 -> initial.signal?.takeUnless { it.gap } ?: IndicatorSignal(IndicatorConfig("alert", IndicatorKind.EXPMA))
                            else -> IndicatorSignal(IndicatorConfig("gap", IndicatorKind.MA), SignalMode.GAP_ENTER)
                        }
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
internal fun AlertSignalFields(rule: AlertRule, initial: AlertRule, pine: List<Pair<String, String>>, change: (AlertRule) -> Unit) {
    val s = checkNotNull(rule.signal)
    val config = s.config
    val kind = config.kind
    fun update(next: IndicatorSignal) = change(rule.withSignal(next))
    val modes = if (s.gap) listOf(SignalMode.GAP_ENTER, SignalMode.GAP_FILL) else kind.signalModes()
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!s.gap && kind != IndicatorKind.PINE) {
            AlertSelect("指标", "alert-kind", kind, IndicatorKind.entries.filter { it != IndicatorKind.PINE },
                { if (it == IndicatorKind.EXPMA) "EMA · EXPMA" else it.label }, Modifier.weight(1f)) { selected ->
                update(initial.signal?.takeIf { !it.gap && it.config.kind == selected }
                    ?: IndicatorSignal(IndicatorConfig("alert", selected)))
            }
        }
        AlertSelect("周期", "alert-frame", rule.frame, (listOf(initial.frame) + Timeframe.presets).distinct(),
            { it.label }, Modifier.weight(1f)) { change(rule.copy(frame = it)) }
        if (s.gap) AlertSelect("触发条件", "alert-mode", s.mode, modes, { it.label }, Modifier.weight(1f)) {
            update(s.copy(mode = it))
        }
    }
    if (s.gap) {
        AlertNote("监控最近一个尚未完全回补的三根 K 线缺口，每个缺口仅提醒一次。")
        return
    }
    if (kind == IndicatorKind.PINE) {
        val dynamic = remember(config.pineSource) { hasDynamicAlerts(config.pineSource.orEmpty()) }
        val original = initial.signal?.takeIf { it.config.pineSource == config.pineSource && it.pineIndex >= 0 }
        val options = (pine.indices.toList() + (if (dynamic && !rule.combined) listOf(-1) else emptyList()) +
            listOfNotNull(original?.pineIndex, s.pineIndex)).distinct()
        AlertSelect("Pine 条件", "alert-pine", s.pineIndex, options,
            { i -> if (i == -1) "alert() · 动态消息" else
                (pine.getOrNull(i)?.first ?: original?.takeIf { it.pineIndex == i }?.pineTitle ?: s.pineTitle)
                    .ifBlank { "#${i+1}" } },
            enabled = options.size > 1) { index ->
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
