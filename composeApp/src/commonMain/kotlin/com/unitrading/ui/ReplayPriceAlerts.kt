package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.MAX_ALERT_RULES
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.chart.ChartAlertLevel
import com.unitrading.ui.LocalizedText as Text

internal data class ReplayPriceAlert(val instrument: Instrument, val price: Long, val fromMs: Long) {
    val label get() = "${instrument.symbol} · ${instrument.formatPrice(price)}"

    fun matches(symbol: String, previous: Long?, bar: Candle): Boolean {
        if (instrument.symbol != symbol || bar.timeMs < fromMs) return false
        // A wick or a gap through the level counts. With no previous mark only the revealed range is known.
        return price in bar.low..bar.high || previous != null &&
            (previous < price && bar.low > price || previous > price && bar.high < price)
    }
}

/** One per replay record, shared by all panes. Never subscribes to a feed or touches the live alert book. */
internal class ReplayPriceAlerts {
    private val pending = mutableStateListOf<ReplayPriceAlert>()
    val levels: List<ReplayPriceAlert> get() = pending
    val triggered = mutableStateListOf<ReplayPriceAlert>()
    data class Editor(val instrument: Instrument, val price: Long?, val original: ReplayPriceAlert?)
    var editor by mutableStateOf<Editor?>(null)
        private set

    fun open(instrument: Instrument, price: Long?, edit: Boolean = false) {
        val existing = pending.firstOrNull { it.instrument.symbol == instrument.symbol && it.price == price }
        editor = Editor(instrument, price, existing.takeIf { edit })
    }

    fun dismiss() { editor = null }
    fun remove(alert: ReplayPriceAlert) {
        pending.remove(alert)
        if (editor?.original == alert) dismiss()
    }

    fun error(input: Editor, price: Long?): String? = when {
        price == null || price <= 0L -> "请输入有效价格"
        input.instrument.tickSize <= 0L || price % input.instrument.tickSize != 0L -> "价格须符合最小变动单位"
        pending.any { it != input.original && it.instrument.symbol == input.instrument.symbol && it.price == price } -> "目标价已存在"
        input.original == null && pending.size >= MAX_ALERT_RULES -> "回放警报最多添加 30 个"
        else -> null
    }

    fun save(input: Editor, price: Long, fromMs: Long) {
        if (editor != input || error(input, price) != null) return
        input.original?.let { pending.remove(it) }
        pending.add(ReplayPriceAlert(input.instrument, price, fromMs))
        dismiss()
    }

    fun chartLevels(symbol: String) = pending.filter { it.instrument.symbol == symbol }.map {
        ChartAlertLevel(it.price.toString(), it.label, it.price, movable = false)
    }

    fun advance(symbol: String, previous: Long?, bar: Candle) {
        if (pending.isEmpty()) return
        for (i in pending.lastIndex downTo 0) {
            if (pending[i].matches(symbol, previous, bar)) triggered.add(pending.removeAt(i))
        }
    }
}

@Composable
internal fun ReplayPriceAlertDialogs(alerts: ReplayPriceAlerts, fromMs: Long) {
    val colors = TradingColors
    if (alerts.triggered.isNotEmpty()) {
        AlertDialog(onDismissRequest = alerts.triggered::clear,
            modifier = Modifier.testTag("replay-alert-fired"), containerColor = colors.Surface,
            icon = { Icon(AppIcons.Notifications, null, tint = colors.Accent) },
            title = { Text("已触发价格警报") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    alerts.triggered.forEach { Text(it.label, color = colors.Ink, style = MaterialTheme.typography.titleMedium) }
                    Text("回放已暂停", color = colors.Muted)
                }
            },
            confirmButton = { TextButton(alerts.triggered::clear, Modifier.testTag("replay-alert-ok")) { Text("确定") } })
    }
    val input = alerts.editor ?: return
    val spec = input.instrument
    var text by remember(input) { mutableStateOf(input.price?.let(spec::formatPrice).orEmpty()) }
    val price = spec.parsePrice(text)
    val error = alerts.error(input, price)
    AlertDialog(onDismissRequest = alerts::dismiss,
        modifier = Modifier.testTag("replay-alert-editor"), containerColor = colors.Surface, shape = MaterialTheme.shapes.medium,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(AppIcons.Notifications, null, tint = colors.Accent)
                Text("回放价格警报", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(spec.symbol, color = colors.Accent, style = MaterialTheme.typography.labelLarge)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AlertPriceInput("replay-alert-price", text, spec.priceDecimals, spec.tickSize) { text = it }
                if (error != null && text.isNotEmpty()) Text(error, color = colors.Loss, style = MaterialTheme.typography.bodySmall)
                Text("仅本次回放。触价或跳空越过目标价时暂停一次，不发送实盘通知。",
                    color = colors.Muted, style = MaterialTheme.typography.bodySmall)
                if (alerts.levels.isNotEmpty()) {
                    DividerLine()
                    AlertLabel("待触发")
                    alerts.levels.forEach { level ->
                        val selected = level == input.original
                        Row(Modifier.fillMaxWidth().background(if (selected) colors.Selection else colors.Shell, MaterialTheme.shapes.small)
                            .clickable { alerts.open(level.instrument, level.price, edit = true) }.padding(start = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(level.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = colors.Ink)
                            ActionIcon(AppIcons.Edit, "编辑", "replay-alert-edit-${level.instrument.symbol}-${level.price}",
                                onClick = { alerts.open(level.instrument, level.price, edit = true) })
                            ActionIcon(AppIcons.Delete, "删除", "replay-alert-remove-${level.instrument.symbol}-${level.price}",
                                tint = colors.Loss, onClick = { alerts.remove(level) })
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(alerts::dismiss) { Text("取消") } },
        confirmButton = {
            Button({ if (price != null) alerts.save(input, price, fromMs) }, Modifier.testTag("replay-alert-save"), enabled = error == null) {
                Text(if (input.original == null) "添加" else "保存")
            }
        })
}
