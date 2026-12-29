package com.unitrading.chart.drawing

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Instrument
import com.unitrading.ui.*
import com.unitrading.ui.LocalizedText as Text
import kotlin.math.roundToInt

@Composable
private fun FieldRow(label: String, content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.fillMaxWidth(.30f), color = TradingColors.Ink, style = MaterialTheme.typography.bodyMedium)
        content()
    }
}

@Composable
private fun Pick(value: String, tag: String, modifier: Modifier, menu: @Composable ColumnScope.(() -> Unit) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        Surface({ expanded = true }, Modifier.fillMaxWidth().testTag(tag), shape = MaterialTheme.shapes.small,
            border = BorderStroke(1.dp, TradingColors.Border), color = TradingColors.Shell) {
            Row(Modifier.heightIn(min = 40.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(AppIcons.ExpandMore, null, Modifier.size(18.dp), tint = TradingColors.Muted)
            }
        }
        WorkspaceDropdown(expanded, { expanded = false }, shape = MaterialTheme.shapes.medium,
            containerColor = TradingColors.Surface) { menu { expanded = false } }
    }
}

@Composable
private fun RowScope.Choices(value: String, values: List<String>, tag: String, select: (String) -> Unit) {
    Pick(value, tag, Modifier.weight(.8f).widthIn(max = 118.dp)) { close ->
        values.forEach { item ->
            WorkspaceMenuItem(text = { Text(item) }, onClick = { select(item); close() },
                checked = value == item, trailingIcon = { if (value == item) Icon(AppIcons.Check, null, tint = TradingColors.Accent) },
                modifier = Modifier.testTag(tag + "-" + item))
        }
    }
}

// Accept full-width digits and decimal points from Chinese input methods without rounding to a different tick.
private fun String.positionNumber() = buildString {
    for (c in this@positionNumber.take(22)) append(when (c) {
        in '０'..'９' -> '0' + (c - '０')
        '．', '。' -> '.'
        else -> c
    })
}

@Composable
private fun RowScope.Number(value: String, label: String, tag: String, hint: String? = null, invalid: Boolean = false, edit: (String) -> Unit) {
    IndicatorValueField(value, { edit(it.positionNumber()) }, label, Modifier.weight(1f).testTag("settings-param-" + tag),
        invalid = invalid, keyboardType = KeyboardType.Decimal, placeholder = hint)
}

@Composable
internal fun PositionEditor(input: PositionInputs, d: Drawing, spec: Instrument, change: (PositionInputs) -> Unit) {
    val resolved = input.resolve(d, spec)
    val entryValid = spec.validPositionPrice(input.entry) != null
    val tick = spec.formatPrice(spec.tickSize)
    SettingsBlock("仓位与风险") {
        FieldRow("账户规模") {
            Number(input.account, "账户规模", "accountSize") { change(input.copy(account = it)) }
            Choices(input.currency, listOf(spec.currency, "USD", "EUR", "GBP", "CNY", "HKD", "JPY", "AUD", "CAD").distinct(), "position-currency") {
                if (it != input.currency) change(input.copy(currency = it, rate = if (it == spec.currency) "1" else ""))
            }
        }
        if (input.currency != spec.currency) FieldRow("手动汇率") {
            Text("1 " + spec.currency + " =", style = MaterialTheme.typography.bodySmall)
            Number(input.rate, "手动汇率", "rate", input.currency) { change(input.copy(rate = it)) }
            Text(input.currency, style = MaterialTheme.typography.labelMedium)
        }
        FieldRow("手数") {
            Number(input.lots, "手数", "lots", "自动") { change(input.copy(lots = it)) }
        }
        FieldRow("风险") {
            Number(input.risk, "风险", "riskPercent") { change(input.copy(risk = it)) }
            Choices(if (input.fixed) input.currency else "%", listOf("%", input.currency), "position-risk-unit") {
                if ((it != "%") != input.fixed) change(input.switchRisk())
            }
        }
        FieldRow("进场价格") {
            Number(input.entry, "进场价格", "entry", invalid = !entryValid) {
                change(input.moved(it, spec))
            }
        }
        if (!entryValid) {
            Text("进场价格须大于零并符合最小跳动。" + spec.symbol + " · 1 tick = " + tick,
                Modifier.testTag("position-entry-error"), color = TradingColors.Loss, style = MaterialTheme.typography.bodySmall)
        }
        FieldRow("杠杆") {
            Number(input.leverage, "杠杆", "leverage", "不限") { change(input.copy(leverage = it)) }
        }
        FieldRow("数量精度") {
            Choices(input.precision?.toString() ?: "默认", listOf("默认", "0", "1", "2", "3", "4", "5", "6"), "position-precision") {
                change(input.copy(precision = it.toIntOrNull()))
            }
        }
        Text("留空按风险计算手数。手动手数和杠杆只限制最大数量。", style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
    }
    SettingsBlock {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(spec.symbol + " · " + tick + "/tick", Modifier.fillMaxWidth(.30f).testTag("position-tick-size"),
                style = MaterialTheme.typography.labelMedium, color = TradingColors.Muted)
            Text("Ticks", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = TradingColors.Muted)
            Text("价格", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = TradingColors.Muted)
        }
        for (profit in listOf(true, false)) {
            val level = if (profit) input.target else input.stop
            val tag = if (profit) "tp" else "sl"
            val label = if (profit) "止盈水平" else "止损水平"
            fun update(value: PositionInputs.Level) = change(if (profit) input.copy(target = value) else input.copy(stop = value))
            FieldRow(label) {
                Number(level.ticks, label + " Ticks", tag + "-ticks", invalid = entryValid && level.ticks.isBlank()) {
                    update(input.level(spec, profit, ticks = it))
                }
                Number(level.price, label, tag + "-price", invalid = entryValid && (level.price.isBlank() || level.ticks.isBlank())) {
                    update(input.level(spec, profit, price = it))
                }
            }
        }
    }
    if (!entryValid) return
    if (resolved == null) {
        Text("检查账户、手数、风险和价格。止盈止损须符合方向和最小跳动。", color = TradingColors.Loss, style = MaterialTheme.typography.bodySmall)
    } else {
        val quantity = resolved.positionHundredths(spec)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("预计数量", style = MaterialTheme.typography.labelLarge, color = TradingColors.Muted)
            Text(spec.formatQuantity(quantity.toLong()), style = MaterialTheme.typography.titleSmall, color = TradingColors.Accent)
            if (quantity < spec.minLotsHundredths || quantity > spec.maxLotsHundredths)
                Text("超出合约手数范围", style = MaterialTheme.typography.bodySmall, color = TradingColors.Loss)
        }
    }
}

@Composable
internal fun PositionStyle(d: Drawing, change: (Drawing) -> Unit) {
    val p = d.position
    val language = LocalLanguage.current
    fun edit(options: PositionOptions) = change(d.copy(position = options))
    SettingsBlock {
        for (profit in listOf(false, true)) {
            val tag = if (profit) "position-target" else "position-stop"
            val label = if (profit) "目标颜色" else "止损颜色"
            val alpha = if (profit) p.targetOpacity else p.stopOpacity
            FieldRow(label) {
                ChartColorButton(label, if (profit) p.targetColor else p.stopColor, tag, showAlpha = false) {
                    edit(if (profit) p.copy(targetColor = it) else p.copy(stopColor = it))
                }
                ChartSettingsSlider(alpha, { edit(if (profit) p.copy(targetOpacity = it) else p.copy(stopOpacity = it)) },
                    Modifier.weight(1f).testTag(tag + "-opacity"))
                Text((alpha * 100).roundToInt().toString() + "%", style = MaterialTheme.typography.labelMedium)
            }
        }
        FieldRow("文本") {
            ChartColorButton("文字颜色", d.style.textColor ?: d.style.color, "settings-text-color") {
                change(d.copy(style = d.style.copy(textColor = it)))
            }
            Choices(d.style.fontSize.toString(), listOf("10", "11", "12", "13", "14", "16", "18", "20", "24", "28"), "position-font") {
                change(d.copy(style = d.style.copy(fontSize = it.toInt())))
            }
        }
        IndicatorCheckbox("价格标签", d.style.showPrices, true, "settings-prices") { change(d.copy(style = d.style.copy(showPrices = it))) }
    }
    SettingsBlock("信息") {
        FieldRow("统计数据") {
            val summary = PositionStat.entries.filter { it in p.statistics }.joinToString(", ") { language.render(it.label) }
            Pick(summary.ifEmpty { "无" }, "position-statistics", Modifier.weight(1f)) { close ->
                Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("统计数据", style = MaterialTheme.typography.titleSmall)
                    TextButton(close, Modifier.testTag("position-statistics-done")) { Text("完成") }
                }
                DividerLine()
                PositionStat.entries.forEach { stat ->
                    if (stat == PositionStat.PL || stat == PositionStat.SL_PRICE) DividerLine()
                    IndicatorCheckbox(stat.label, stat in p.statistics, true, "position-stat-" + stat.name, Modifier.padding(horizontal = 14.dp)) {
                        edit(p.copy(statistics = if (it) p.statistics + stat else p.statistics - stat))
                    }
                }
            }
        }
        IndicatorCheckbox("精简统计模式", p.compact, true, "position-compact") { edit(p.copy(compact = it)) }
        IndicatorCheckbox("始终显示统计信息", p.alwaysShow, true, "position-always") { edit(p.copy(alwaysShow = it)) }
    }
}
