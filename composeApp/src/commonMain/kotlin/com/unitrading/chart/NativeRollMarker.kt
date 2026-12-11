package com.unitrading.chart

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Candle
import com.unitrading.broker.DatedFuturesContract
import com.unitrading.broker.FuturesRollBoundary
import com.unitrading.broker.Timeframe
import com.unitrading.broker.lowerBound
import com.unitrading.broker.nativeBucketStart
import com.unitrading.broker.nativeDateStamp
import com.unitrading.ui.AppIcons
import com.unitrading.ui.TradingColors

internal val nativeRollMarkerSize = 18.dp

internal fun nativeRollMarkerSlots(candles: List<Candle>, visible: IntRange, frame: Timeframe,
    rolls: List<FuturesRollBoundary>): Map<Int, List<FuturesRollBoundary>> =
    rolls.mapNotNull { roll ->
        val event = if (frame.isDaily) nativeDateStamp(roll.tradingDate) else roll.effectiveAt
        val stamp = if (frame.isDaily) nativeBucketStart(frame, event, roll.tradingDate, event) else event
        val index = lowerBound(candles, stamp)
        val bar = candles.getOrNull(index) ?: return@mapNotNull null
        val covers = if (frame.isDaily) bar.timeMs == stamp else bar.timeMs - stamp in 0 until Timeframe.D1.millis
        (index to roll).takeIf { covers && index in visible }
    }.groupBy({ it.first }, { it.second })

private fun DatedFuturesContract.deliveryMonth(): String = "${year}年${month}月"

private fun FuturesRollBoundary.labelDate(): String =
    "周${"一二三四五六日"[tradingDate.dayOfWeek.ordinal]} $tradingDate"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NativeRollMarker(rolls: List<FuturesRollBoundary>, modifier: Modifier) {
    val colors = TradingColors
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        state = rememberTooltipState(),
        focusable = false,
        modifier = modifier,
        tooltip = {
            PlainTooltip {
                Column(Modifier.widthIn(min = 180.dp).padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("合约换月", style = MaterialTheme.typography.titleSmall)
                    for (roll in rolls) {
                        RollDetail("日期", roll.labelDate())
                        RollDetail("来自合约", "${roll.old.broker.symbol} · ${roll.old.deliveryMonth()}")
                        RollDetail("到达合约", "${roll.next.broker.symbol} · ${roll.next.deliveryMonth()}")
                    }
                }
            }
        },
    ) {
        Box(Modifier.size(nativeRollMarkerSize).background(colors.Brand, CircleShape).testTag("native-roll-marker")
            .semantics {
                contentDescription = rolls.joinToString("，") {
                    "合约换月 ${it.labelDate()}，${it.old.broker.symbol}至${it.next.broker.symbol}"
                }
            },
            contentAlignment = Alignment.Center) {
            Icon(AppIcons.Sync, contentDescription = null, tint = colors.OnBrand, modifier = Modifier.size(12.dp))
        }
    }
}

@Composable
private fun RollDetail(title: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, Modifier.widthIn(min = 52.dp))
        Text(value)
    }
}
