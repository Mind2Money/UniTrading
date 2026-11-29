package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateRegularMinutes
import com.unitrading.broker.isRegularSessionTime
import com.unitrading.broker.supportsRegularHistory
import com.unitrading.broker.supportsRegularSymbol

internal fun isRegularChartTime(timeMs: Long): Boolean = isRegularSessionTime(timeMs)

internal fun chartSessionSource(symbol: String, timeframe: Timeframe, regular: Boolean): Timeframe =
    if (regular && supportsRegularHistory(symbol, timeframe)) Timeframe.M1 else timeframe

internal fun chartSessionCandles(candles: List<Candle>, symbol: String, timeframe: Timeframe, regular: Boolean,
    checkActive: () -> Unit = {}): Pair<List<Candle>, String?> {
    if (!regular || timeframe.seconds >= Timeframe.DAY) return candles to null
    if (!supportsRegularSymbol(symbol)) return emptyList<Candle>() to "该品种暂无常规时段模板，请切换电子交易时间。"
    if (!supportsRegularHistory(symbol, timeframe)) return emptyList<Candle>() to "秒线暂不支持常规时段，请切换分钟周期或电子交易时间。"
    val result = aggregateRegularMinutes(symbol, timeframe, candles, checkActive = checkActive)
    return result to if (result.isEmpty() && candles.isNotEmpty()) "常规时段历史尚未完整加载，请稍候或切换电子交易时间。" else null
}
