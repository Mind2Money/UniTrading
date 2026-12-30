package com.unitrading.app

import com.unitrading.chart.IndicatorLinePattern
import kotlinx.serialization.Serializable

/** Application colours and line patterns stay independent of the scale and visibility stored in chart templates. */
@Serializable
data class AxisColors(
    val label: String? = null,
    val countdown: String? = null,
    val priceLine: String? = null,
    val askLine: String? = null,
    val reference: String? = null,
    val priceLinePattern: IndicatorLinePattern = IndicatorLinePattern.DOTTED,
    val askLinePattern: IndicatorLinePattern = IndicatorLinePattern.DASHED,
)
