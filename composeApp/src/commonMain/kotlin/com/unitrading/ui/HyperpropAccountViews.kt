package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.unitrading.app.HyperpropChartBroker
import com.unitrading.app.HyperpropJournalDay
import com.unitrading.app.HyperpropJournalState
import com.unitrading.app.hyperpropJournalDayStart
import com.unitrading.broker.money
import com.unitrading.chart.beijingDateTime
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Clock

@Composable
internal fun HyperpropAccountDetailsCard(broker: HyperpropChartBroker, accountId: String) {
    val details by broker.accountDetails.collectAsState()
    val journals by broker.journals.collectAsState()
    val rules = details[accountId]
    val journal = journals[accountId] ?: HyperpropJournalState()
    var showJournal by remember(broker, accountId) { mutableStateOf(false) }
    var day by remember(broker, accountId) { mutableStateOf(HyperpropJournalDay.NEW_YORK_SESSION) }
    fun rangeStart() = hyperpropJournalDayStart(Clock.System.now().toEpochMilliseconds(), day)
    val scope = rememberCoroutineScope()
    LaunchedEffect(broker, accountId, showJournal, day) {
        while (showJournal) {
            broker.refreshJournal(accountId, rangeStart())
            delay(60_000)
        }
    }
    Surface(shape = MaterialTheme.shapes.large, color = TradingColors.Surface) {
        Column(Modifier.fillMaxWidth().padding(16.dp).testTag("hyperprop-account-details"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Traders Launch 账户", style = MaterialTheme.typography.titleMedium)
            Text("账户方案：${rules?.plan ?: "券商未提供"}", style = MaterialTheme.typography.bodyMedium)
            Text("交易规则：${rules?.rule ?: "券商未提供"}", style = MaterialTheme.typography.bodyMedium)
            val names = listOfNotNull(rules?.plan, rules?.rule).joinToString(" ")
            Text(if (rules?.sessionStart != null && rules.sessionEnd != null)
                "账户交易时段：${rules.sessionStart}–${rules.sessionEnd} ${rules.sessionTimezone ?: "时区未提供"}"
            else if (names.contains("NYC", ignoreCase = true)) "美盘账户：方案名称含 NYC，请与 TL 核对" else "美盘账户：接口未明确标识",
                Modifier.testTag("hyperprop-session-type"), style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
            Text(rules?.capacityMessage ?: "合约上限等待券商数据", Modifier.testTag("hyperprop-rule-capacity"), style = MaterialTheme.typography.bodySmall)
            Text(rules?.drawdown?.levelMicros?.let { "券商爆仓线：${money(it)} USD" } ?: "EOD 爆仓线：个人接口未提供，需到 Hyperprop 核对",
                Modifier.testTag("hyperprop-eod-floor"), color = TradingColors.Muted, style = MaterialTheme.typography.bodySmall)
            Text("浮动盈亏使用所选行情源估算；费用和风控判断以 Hyperprop 为准。", color = TradingColors.Muted, style = MaterialTheme.typography.bodySmall)
            TextButton({ showJournal = true }, Modifier.testTag("hyperprop-open-orders")) { Text("查看订单记录") }
        }
    }
    if (showJournal) Dialog(onDismissRequest = { showJournal = false }) {
        val rangeMatches = journal.fromMs == rangeStart()
        val visibleOrders = if (rangeMatches) journal.orders else emptyList()
        Surface(Modifier.fillMaxWidth().widthIn(max = 720.dp).fillMaxHeight(.82f), shape = MaterialTheme.shapes.large, color = TradingColors.Surface) {
            Column(Modifier.fillMaxSize().padding(16.dp).testTag("hyperprop-order-history"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text("TL 订单记录", style = MaterialTheme.typography.titleLarge)
                        Text("${day.label} · 按订单更新时间筛选 · 显示北京时间", color = TradingColors.Muted, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton({ scope.launch { broker.refreshJournal(accountId, rangeStart()) } }, enabled = !journal.loading,
                        modifier = Modifier.testTag("hyperprop-refresh-orders")) { Text(if (journal.loading) "读取中" else "刷新") }
                    TextButton({ showJournal = false }) { Text("关闭") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    HyperpropJournalDay.entries.forEach { choice ->
                        TextButton({ day = choice }, modifier = Modifier.weight(1f).testTag("hyperprop-day-${choice.name}"),
                            enabled = !journal.loading, contentPadding = PaddingValues(horizontal = 2.dp)) {
                            Text((if (day == choice) "✓ " else "") + choice.label, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                Text("换日方式可切换；TL 实际结算时间以账户规则为准。", color = TradingColors.Muted, style = MaterialTheme.typography.labelSmall)
                journal.message?.let { Text(it, color = TradingColors.Caution, style = MaterialTheme.typography.bodySmall) }
                if (!journal.loaded && !journal.loading && journal.message == null) Text("等待读取")
                if (journal.loaded && rangeMatches && visibleOrders.isEmpty()) Text("所选时间内没有订单", color = TradingColors.Muted)
                if (!rangeMatches && !journal.loading && journal.message != null) Text("所选时间范围未加载。", color = TradingColors.Caution)
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    items(visibleOrders, key = { it.id }) { order ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("hyperprop-history-order-${order.id}"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            val side = when (order.side) { "buy" -> "买入"; "sell" -> "卖出"; else -> order.side }
                            val status = when (order.status) { "filled" -> "已成交"; "partially_filled" -> "部分成交"; "cancelled" -> "已撤销"; "rejected" -> "已拒绝"; "working", "pending" -> "挂单中"; else -> order.status }
                            val kind = when (order.kind) { "market" -> "市价"; "limit" -> "限价"; "stop" -> "止损／突破"; else -> order.kind }
                            Text("${order.contract} · $side · $kind · $status", style = MaterialTheme.typography.titleSmall)
                            Text("数量 ${order.quantity} · 已成交 ${order.filled ?: "—"} · 成交均价／委托价 ${order.price ?: "—"}", style = MaterialTheme.typography.bodySmall)
                            Text(order.timeMs?.let { beijingDateTime(it, true) } ?: "时间未提供", color = TradingColors.Muted, style = MaterialTheme.typography.bodySmall)
                            order.reason?.takeIf { it.isNotBlank() }?.let { Text(it, color = TradingColors.Muted, style = MaterialTheme.typography.bodySmall) }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}
