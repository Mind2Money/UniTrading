package com.unitrading.chart.drawing

import com.unitrading.chart.shortLabel
import com.unitrading.chart.chartBarDateTime

internal const val CAPTION_GAP = "captionGap"

internal val Drawing.captionGap: Int
    get() = param(CAPTION_GAP, 2.0).toInt().coerceIn(0, 36)

private val variable = Regex("""\{\{(price|date|symbol|timeframe|价格|日期|品种|周期)\}\}""")

/** Resolve once per scene. The editor, clipboard, templates and undo stack keep the original tokens. */
internal fun Drawing.captionFor(ctx: DrawingContext): String {
    if ("{{" !in text || points.isEmpty() || !tool.hasText) return text
    val anchor = points.first()
    val frame = ctx.timeframe
    return variable.replace(text) { match ->
        when (match.groupValues[1]) {
            "price", "价格" -> ctx.price(anchor.price)
            "date", "日期" -> chartBarDateTime(anchor.timeMs, frame, ctx.zoneId).take(10)
            "symbol", "品种" -> ctx.instrument.symbol
            else -> ctx.coords.rangeIntervalLabel ?: frame.shortLabel
        }
    }
}
