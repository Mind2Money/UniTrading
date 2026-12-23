package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.unitrading.app.AlertRule
import com.unitrading.broker.formatFixed
import kotlinx.coroutines.launch

/** Keep the reviewed values and a retry path if persistence or price validation fails. */
@Composable
private fun AlertChange(
    title: String, icon: ImageVector, action: String, tag: String,
    dismiss: () -> Unit, save: suspend () -> Boolean, moving: Boolean = false,
    body: @Composable ColumnScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    ActionDialog(title, icon, action, dismiss, onAction = {
        if (!pending) {
            pending = true
            failed = false
            scope.launch {
                try {
                    if (save()) dismiss() else failed = true
                } finally { pending = false }
            }
        }
    }, danger = !moving, tag = tag, busy = pending) {
        body()
        if (failed) Text(if (moving)
            reviewText("改价失败，请检查警报状态、区间上下限和本机存储。", "Price change failed. Check the alert status, range and local storage.")
        else reviewText("保存失败，请检查本机存储后重试。", "Save failed. Check local storage and retry."),
            Modifier.testTag("alert-change-error"), color = TradingColors.Loss)
    }
}

@Composable
private fun AlertIdentity(rule: AlertRule, moving: Boolean = false) {
    val lang = LocalLanguage.current
    val c = TradingColors
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val condition = if (moving) lang.render(rule.frame.label) + "  ·  " + lang.render(rule.condition.label)
            else rule.summary(lang)
        Text(rule.symbol + "  ·  " + condition, style = MaterialTheme.typography.titleSmall, color = c.Ink)
        // Names are user data. Never translate them or use a number from a name as the alert price.
        Text(reviewText("名称　", "Name   ") + rule.name, Modifier.testTag("alert-review-name"),
            style = MaterialTheme.typography.bodySmall, color = c.Muted)
    }
}

@Composable
internal fun DeleteAlertDialog(rule: AlertRule, tag: String, template: Boolean = false,
    dismiss: () -> Unit, delete: suspend () -> Boolean) {
    val action = if (template) reviewText("删除模板", "Delete template") else reviewText("删除警报", "Delete alert")
    AlertChange(action, AppIcons.Delete, action, tag, dismiss, delete) {
        Box(Modifier.fillMaxWidth().background(TradingColors.Raised, RoundedCornerShape(10.dp)).padding(14.dp, 12.dp)) {
            AlertIdentity(rule)
        }
        Text(if (template) reviewText("已使用此模板创建的警报不受影响。", "Existing alerts created from this template will stay in place.")
            else reviewText("此警报将停止监控，已触发的记录仍保留在日志中。", "Monitoring will stop for this alert. Previous entries will stay in the log."),
            color = TradingColors.Muted)
    }
}

@Composable
internal fun ClearLogDialog(count: Int, dismiss: () -> Unit, clear: suspend () -> Boolean) {
    val title = reviewText("清空日志", "Clear log")
    AlertChange(title, AppIcons.DeleteSweep, title, "alert-confirm-remove", dismiss, clear) {
        ReviewSummary(reviewText("将删除全部 ${count} 条触发记录", "All log entries will be deleted ($count)"),
            reviewText("包括各渠道的送达结果，清空后无法恢复。", "This includes delivery results and cannot be undone."))
        Text(reviewText("已创建的警报和监控状态保持不变。", "Alerts and monitoring settings will stay unchanged."), color = TradingColors.Muted)
    }
}

@Composable
internal fun MoveAlertDialog(rule: AlertRule, from: Long, to: Long, dismiss: () -> Unit, move: suspend () -> Boolean) {
    val title = when {
        !rule.condition.zone -> reviewText("修改警报价格", "Change alert price")
        from == rule.upper -> reviewText("修改区间上限", "Change upper bound")
        else -> reviewText("修改区间下限", "Change lower bound")
    }
    AlertChange(title, AppIcons.Edit, reviewText("确认改价", "Change price"), "alert-move-confirm", dismiss, move, moving = true) {
        AlertIdentity(rule, moving = true)
        val c = TradingColors
        val type = MaterialTheme.typography
        @Composable fun Price(next: Boolean, value: Long, modifier: Modifier) {
            Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(if (next) reviewText("新价", "New price") else reviewText("原价", "Original price"),
                    style = type.bodySmall, color = c.Muted)
                Text(formatFixed(value, rule.decimals), Modifier.testTag(if (next) "alert-new-price" else "alert-old-price"),
                    style = type.titleLarge, fontWeight = FontWeight.SemiBold, color = if (next) c.Accent else c.Ink)
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().background(c.Raised, RoundedCornerShape(10.dp)).padding(14.dp, 12.dp)) {
            val digits = maxOf(formatFixed(from, rule.decimals).length, formatFixed(to, rule.decimals).length)
            if (maxWidth < (maxOf(210, digits * 28 + 36)).dp) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Price(false, from, Modifier)
                    Price(true, to, Modifier)
                }
            } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Price(false, from, Modifier.weight(1f))
                Text("→", Modifier.padding(horizontal = 14.dp), style = type.titleLarge, color = c.Muted)
                Price(true, to, Modifier.weight(1f))
            }
        }
    }
}
