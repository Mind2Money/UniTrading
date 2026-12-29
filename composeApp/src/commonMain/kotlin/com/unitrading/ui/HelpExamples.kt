package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/** Only local sample values. No account, order or active alert is involved. */
@Composable
internal fun HelpExample(id: String) {
    if (id != "11-04" && id != "12-02") return
    val c = TradingColors
    Column(
        Modifier.fillMaxWidth().testTag("help-example-$id")
            .background(c.Accent.copy(alpha = .08f), RoundedCornerShape(10.dp)).padding(13.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("试一试 · 离线示例", color = c.Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        if (id == "11-04") QuantityExample() else AlertExample()
    }
}

@Composable
private fun QuantityExample() {
    var quantity by rememberSaveable { mutableIntStateOf(2) }
    val c = TradingColors
    Text("调整持仓数量，观察两种单位的变化。", color = c.Ink, fontSize = 14.sp)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Slider(
            value = quantity.toFloat(), onValueChange = { quantity = it.roundToInt() },
            valueRange = 1f..8f, steps = 6,
            modifier = Modifier.weight(1f).testTag("help-example-quantity").semantics {
                contentDescription = "示例持仓数量"
                stateDescription = "$quantity 张"
            },
        )
        Text("$quantity 张", color = c.Ink, fontSize = 14.sp)
    }
    Text("每手 +4 Ticks，合计 +${2 * quantity}.00 美元", Modifier.testTag("help-example-amount"),
        color = c.Accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun AlertExample() {
    var price by rememberSaveable { mutableStateOf("26240.00") }
    val c = TradingColors
    Text("目标价为 26240.00，上一笔为 26239.75。请选择当前成交价。", color = c.Ink, fontSize = 14.sp)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (value in listOf("26239.75", "26240.00", "26241.25")) {
            FilterChip(selected = price == value, onClick = { price = value }, label = { Text(value) },
                modifier = Modifier.testTag("help-example-price-$value"))
        }
    }
    val current = price.toDouble()
    val crossed = if (current >= 26240.0) "触发" else "未触发"
    val above = if (current > 26240.0) "触发" else "未触发"
    Text("「上穿」$crossed，「大于」$above", Modifier.testTag("help-example-alert"),
        color = c.Accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
}
