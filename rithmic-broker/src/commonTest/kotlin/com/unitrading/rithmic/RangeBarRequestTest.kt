package com.unitrading.rithmic

import com.unitrading.broker.Instrument
import com.unitrading.broker.RangeSeries
import kotlin.test.*

class RangeBarRequestTest {
    @Test fun subscriptionsKeepSymbolExchangeAndRangeSpecifierSeparate() {
        for (subscribing in listOf(true, false)) {
            val request = ProtoWriter().apply { rangeBarSubscription("MESZ6", "CME", "8", subscribing) }
            val decoded = decodeProto(request.toByteArray())
            assertEquals("MESZ6", decoded.str(Rf.SYMBOL))
            assertEquals("CME", decoded.str(Rf.EXCHANGE))
            assertEquals(2, decoded.int(Rf.BAR_TYPE))
            assertEquals(1, decoded.int(RangeBarFields.SUBTYPE))
            assertEquals("8", decoded.str(RangeBarFields.SPECIFIER))
            assertEquals(if (subscribing) 1 else 2, decoded.int(Rf.REQUEST))
        }
        assertFailsWith<IllegalArgumentException> { ProtoWriter().rangeBarIdentity("MESZ6", "CME", "") }
    }

    @Test fun replayPreservesIdenticalBarsWhenSequenceIsUnavailable() {
        val spec = RithmicSpec(Instrument("MESZ6", "MES", "CME", 2, 25, 1_250_000), "CME", PriceScale(2), "MES", null)
        val stream = RithmicRangeStream(RithmicRangeRequest(RangeSeries("MESZ6", 4), spec), 0)
        val bar = decodeProto(ProtoWriter().apply {
            int32(Rf.TEMPLATE_ID, Rt.RESPONSE_TICK_BAR_REPLAY)
            rangeTestBar("MESZ6", "1.00", 1_762_300_000, 0, "", 5500.75)
        }.toByteArray())

        stream.completeHistory(listOf(bar, bar))

        assertEquals(2, stream.snapshot.historyBars)
        assertEquals(2, stream.snapshot.candles.size)
        assertEquals(2, stream.snapshot.candles.map { it.key }.distinct().size)
    }
}
