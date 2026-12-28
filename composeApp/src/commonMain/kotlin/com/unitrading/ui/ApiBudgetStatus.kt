package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.UiLanguage
import com.unitrading.rithmic.RithmicApiUsage
import com.unitrading.tradovate.ApiPressure
import com.unitrading.tradovate.ApiUsage
import com.unitrading.tradovate.GLOBAL_HOURLY_WARNING
import com.unitrading.tradovate.DRYRUN_HOURLY_LIMIT
import kotlinx.coroutines.flow.StateFlow

/** Read only in the account strip. No network, timer or chart recomposition. */
@Composable
internal fun ApiPercent(usage: StateFlow<ApiUsage>) {
    val current by usage.collectAsState()
    Metric("API", "${current.totalPercent}%", color = apiTone(current), valueTag = "api-percent")
}

internal val ApiUsage.totalPercent get() = total.toLong() * 100 / GLOBAL_HOURLY_WARNING
internal val ApiUsage.dryPercent get() = dryrun.toLong() * 100 / DRYRUN_HOURLY_LIMIT

@Composable
internal fun apiTone(current: ApiUsage): Color {
    val dark = TradingColors.Surface.luminance() < .5f
    return when (current.pressure) {
        ApiPressure.NORMAL -> if (dark) Color(0xFF63DAB3) else Color(0xFF067852)
        ApiPressure.YELLOW -> if (dark) Color(0xFFFFDA55) else Color(0xFF806400)
        ApiPressure.ORANGE -> if (dark) Color(0xFFFFA44D) else Color(0xFFAF4E00)
        ApiPressure.RED -> if (dark) Color(0xFFFF7373) else Color(0xFFC52029)
    }
}

/** Rithmic has no configured warning threshold. Do not apply Tradovate's budget here. */
@Composable
internal fun RithmicApiCount(usage: StateFlow<RithmicApiUsage>) {
    val current by usage.collectAsState()
    Metric("API", "${current.total}/h", valueTag = "api-hourly")
}

/** A trade with an unknown outcome needs an independent, persistent warning. */
@Composable
internal fun UnknownTradeNotice(unknown: StateFlow<Boolean>) {
    if (!unknown.collectAsState().value) return
    val message = if (LocalLanguage.current == UiLanguage.ENGLISH)
        "Trade outcome unknown. Check with your broker before sending another order."
    else "交易结果未知，请立即通过券商官方平台核对，勿重复下单。"
    Text(message, Modifier.fillMaxWidth().testTag("trade-outcome-unknown")
        .background(Color(0xFF85202B), RoundedCornerShape(8.dp)).padding(horizontal = 14.dp, vertical = 9.dp),
        color = Color.White, style = MaterialTheme.typography.bodySmall)
}
