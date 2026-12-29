package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Instrument
import com.unitrading.broker.Quote

/** Replace entry fields entirely so an already focused text field, shortcut or popup
 * cannot submit a new entry. The account guard continues to validate every exit. */
@Composable
internal fun RestrictedOrderPanel(
    code: String?, spec: Instrument, quote: Quote?, draft: OrderDraft, account: String?,
    modifier: Modifier, close: () -> Unit, closeTag: String, canReduce: Boolean, ticket: @Composable () -> Unit,
) {
    var reducing by remember(code, spec.symbol, spec.executionSymbol, account, canReduce) { mutableStateOf(false) }
    if (code == null || reducing && canReduce) {
        ticket()
        return
    }
    val colors = TradingColors
    Column(modifier.background(colors.Surface).testTag("order-restricted").verticalScroll(rememberScrollState())
        .padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(listOfNotNull(account, spec.executionLabel).joinToString(" · "), Modifier.weight(1f),
                color = colors.Muted, style = MaterialTheme.typography.bodySmall)
            ActionIcon(AppIcons.Close, reviewText("收起下单面板", "Close ticket"), closeTag, onClick = close)
        }
        Surface(Modifier.fillMaxWidth(), color = colors.Muted.copy(alpha = .10f), shape = MaterialTheme.shapes.small) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(reviewText("风控已禁止 $code 开仓", "Risk controls block new $code positions"),
                    Modifier.testTag("order-restricted-reason"), style = MaterialTheme.typography.titleSmall, color = colors.Ink)
                Text(reviewText("仍可减仓、平仓、撤单和管理保护单。", "You can reduce or close positions, cancel orders and manage protection."),
                    style = MaterialTheme.typography.bodySmall, color = colors.Muted)
            }
        }
        Column(Modifier.fillMaxWidth().semantics { disabled() }.testTag("order-restricted-fields"),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({}, Modifier.weight(1f), enabled = false) { Text(reviewText("卖出", "Sell") + " " + (quote?.let { spec.formatPrice(it.bid) } ?: "—")) }
                Button({}, Modifier.weight(1f), enabled = false) { Text(reviewText("买入", "Buy") + " " + (quote?.let { spec.formatPrice(it.ask) } ?: "—")) }
            }
            TextField(draft.quantity, {}, Modifier.fillMaxWidth(), enabled = false, label = { Text(reviewText("数量", "Quantity")) })
            Button({}, Modifier.fillMaxWidth(), enabled = false) { Text(reviewText("禁止开仓", "Entry disabled")) }
        }
        if (canReduce) OutlinedButton({ reducing = true }, Modifier.fillMaxWidth().testTag("order-reduce-only")) {
            Text(reviewText("仅减仓", "Reduce only"))
        }
    }
}
