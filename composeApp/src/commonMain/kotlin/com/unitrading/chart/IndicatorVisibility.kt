package com.unitrading.chart

import com.unitrading.broker.Timeframe
import kotlinx.serialization.Serializable

/** The interval types exposed by the chart toolbar. Range bars use a separate switch. */
@Serializable
enum class IndicatorInterval(val label: String, val unitSeconds: Int, val maximum: Int) {
    SECONDS("秒", 1, Timeframe.MAX_SECONDS),
    MINUTES("分钟", Timeframe.MINUTE, Timeframe.DAY / Timeframe.MINUTE - 1),
    HOURS("小时", Timeframe.HOUR, 23),
    DAYS("日", Timeframe.DAY, Timeframe.MAX_SECONDS / Timeframe.DAY);

    companion object {
        internal fun of(frame: Timeframe): IndicatorInterval = when {
            frame.isSeconds -> SECONDS
            frame.isDaily -> DAYS
            frame.seconds % Timeframe.HOUR == 0 -> HOURS
            else -> MINUTES
        }
    }
}

@Serializable
data class IndicatorIntervalRange(val enabled: Boolean = true, val from: Int = 1, val through: Int? = null) {
    internal fun includes(count: Int): Boolean = enabled && count >= from && (through == null || count <= through)
}

@Serializable
data class IndicatorVisibility(
    val intervals: Map<IndicatorInterval, IndicatorIntervalRange> = emptyMap(),
    val rangeBars: Boolean = true,
) {
    fun range(interval: IndicatorInterval): IndicatorIntervalRange = intervals[interval] ?: IndicatorIntervalRange()

    internal fun includes(frame: Timeframe, rangeChart: Boolean): Boolean {
        if (rangeChart) return rangeBars
        val interval = IndicatorInterval.of(frame)
        return range(interval).includes(frame.seconds / interval.unitSeconds)
    }

    internal fun validate() {
        intervals.forEach { (interval, range) ->
            require(range.from in 1..interval.maximum && (range.through == null || range.through in range.from..interval.maximum)) {
                "指标可见范围无效：${interval.label}"
            }
        }
    }
}
