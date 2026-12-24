package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.SpreadDisplay
import com.unitrading.app.UiLanguage
import com.unitrading.broker.Instrument
import com.unitrading.broker.Quote
import com.unitrading.broker.futuresProductCode

internal val LocalSpreadDisplay = compositionLocalOf { SpreadDisplay.BOTH }

internal fun spreadLabel(spec: Instrument, quote: Quote?, mode: SpreadDisplay, english: Boolean): String? {
    if (mode == SpreadDisplay.OFF) return null
    if (spec.executionSymbol == null || quote == null || quote.bid <= 0 || quote.ask < quote.bid) return "—"
    val distance = quote.ask - quote.bid
    val unit = when (futuresProductCode(spec.symbol)) {
        "MNQ", "NQ", "ES", "MES", "YM", "MYM", "RTY", "M2K" -> if (english) " pts" else " 点"
        else -> ""
    }
    val price = spec.formatPrice(distance) + unit
    if (mode == SpreadDisplay.PRICE || spec.tickSize <= 0 || distance % spec.tickSize != 0L) return price
    val n = distance / spec.tickSize
    val ticks = if (!english) "$n 跳" else if (n == 1L) "1 tick" else "$n ticks"
    return if (mode == SpreadDisplay.TICKS) ticks else "$price  ·  $ticks"
}

@Composable
internal fun OrderSpread(spec: Instrument, quote: Quote?, session: MarketSessionState?, replay: Boolean) {
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    val current = quote.takeIf { replay || session == null || session == MarketSessionState.OPEN }
    val detail = spreadLabel(spec, current, LocalSpreadDisplay.current, english) ?: return
    Row(Modifier.fillMaxWidth().testTag("order-spread").padding(vertical = if (LocalLandscapeTicket.current) 1.dp else 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider(Modifier.weight(1f), color = TradingColors.Border)
        Text(if (english) "Spread" else "点差", color = TradingColors.Muted, fontSize = 13.sp)
        Text(detail, color = TradingColors.Ink, fontSize = 14.sp)
        HorizontalDivider(Modifier.weight(1f), color = TradingColors.Border)
    }
}
