package com.unitrading.tradovate

import com.unitrading.broker.RangeSeries
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Range chart requests are separate from time intervals and must use the resolved dated contract. */
internal fun rangeChartRequest(series: RangeSeries, count: Int, timeRange: JsonObject? = null): JsonObject {
    require(count in 1..10_000)
    return buildJsonObject {
        put("symbol", series.symbol)
        put("chartDescription", buildJsonObject {
            put("underlyingType", "Tick")
            put("elementSize", series.ticks)
            put("elementSizeUnit", "Range")
            put("withHistogram", false)
        })
        put("timeRange", timeRange ?: buildJsonObject { put("asMuchAsElements", count) })
    }
}
