package com.unitrading.tradovate

import com.unitrading.broker.RangeSeries
import kotlin.test.*
import kotlinx.serialization.json.*

class RangeChartRequestTest {
    @Test fun rangeRequestsDoNotUseATimeInterval() {
        val request = rangeChartRequest(RangeSeries("MESZ6", 8), 1000)
        assertEquals("MESZ6", request.getValue("symbol").jsonPrimitive.content)
        val desc = request.getValue("chartDescription").jsonObject
        assertEquals("Tick", desc.getValue("underlyingType").jsonPrimitive.content)
        assertEquals("Range", desc.getValue("elementSizeUnit").jsonPrimitive.content)
        assertEquals(8, desc.getValue("elementSize").jsonPrimitive.int)
        assertFalse(desc.getValue("withHistogram").jsonPrimitive.boolean)
        assertEquals(1000, request.getValue("timeRange").jsonObject.getValue("asMuchAsElements").jsonPrimitive.int)
        assertFailsWith<IllegalArgumentException> { rangeChartRequest(RangeSeries("MESZ6", 8), 0) }
    }
}
