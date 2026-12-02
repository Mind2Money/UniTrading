package com.unitrading.rithmic

import com.unitrading.broker.Instrument
import com.unitrading.broker.RangeChartIssue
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

    @Test fun ambiguousUnsequencedLiveBarsLeaveExistingDataAndReportIssue() {
        val spec = RithmicSpec(Instrument("MESZ6", "MES", "CME", 2, 25, 1_250_000), "CME", PriceScale(2), "MES", null)
        fun message(micros: Int, sequence: String, close: Double) = decodeProto(ProtoWriter().apply {
            int32(Rf.TEMPLATE_ID, Rt.TICK_BAR)
            rangeTestBar("MESZ6", "1.00", 1_762_300_000, micros, sequence, close)
        }.toByteArray())
        val stream = RithmicRangeStream(RithmicRangeRequest(RangeSeries("MESZ6", 4), spec), 0)
        stream.live(message(2, "", 5500.75), 1)
        val first = stream.snapshot.candles.single()

        // Even identical rows can be a retransmission or a distinct bar.
        stream.live(message(2, "", 5500.75), 2)
        assertEquals(listOf(first), stream.snapshot.candles)
        assertEquals(RangeChartIssue.AMBIGUOUS_UPDATE, stream.snapshot.issue)
        assertEquals(1, stream.snapshot.rejectedPackets)

        // Both a changed snapshot and a distinct bar may share the same opening microsecond.
        stream.live(message(2, "", 5501.0), 2)
        assertEquals(listOf(first), stream.snapshot.candles)
        assertEquals(RangeChartIssue.AMBIGUOUS_UPDATE, stream.snapshot.issue)
        assertEquals(2, stream.snapshot.rejectedPackets)

        // A distinct opening microsecond is sufficient to retain the next bar.
        stream.live(message(3, "", 5501.0), 3)
        assertEquals(2, stream.snapshot.candles.size)
    }

    @Test fun overlappingUnsequencedHistoryCannotOverwriteOrDuplicateLiveData() {
        val spec = RithmicSpec(Instrument("MESZ6", "MES", "CME", 2, 25, 1_250_000), "CME", PriceScale(2), "MES", null)
        fun message(template: Int, close: Double, micros: Int = 2) = decodeProto(ProtoWriter().apply {
            int32(Rf.TEMPLATE_ID, template)
            rangeTestBar("MESZ6", "1.00", 1_762_300_000, micros, "", close)
        }.toByteArray())
        for (historyClose in listOf(5500.75, 5501.0)) {
            val stream = RithmicRangeStream(RithmicRangeRequest(RangeSeries("MESZ6", 4), spec), 0)
            stream.live(message(Rt.TICK_BAR, 5500.75), 1)
            val live = stream.snapshot.candles.single()
            stream.completeHistory(listOf(message(Rt.RESPONSE_TICK_BAR_REPLAY, 5500.0, 1),
                message(Rt.RESPONSE_TICK_BAR_REPLAY, historyClose)))
            assertEquals(2, stream.snapshot.candles.size)
            assertEquals(550000L, stream.snapshot.candles.first().close)
            assertEquals(live, stream.snapshot.candles.last())
            assertEquals(1, stream.snapshot.historyBars)
            assertEquals(RangeChartIssue.AMBIGUOUS_UPDATE, stream.snapshot.issue)
        }
    }

    @Test fun sequenceDisambiguatesUpdatesAndNewBarsAtSameMicrosecond() {
        val spec = RithmicSpec(Instrument("MESZ6", "MES", "CME", 2, 25, 1_250_000), "CME", PriceScale(2), "MES", null)
        fun message(sequence: String, close: Double) = decodeProto(ProtoWriter().apply {
            int32(Rf.TEMPLATE_ID, Rt.TICK_BAR)
            rangeTestBar("MESZ6", "1.00", 1_762_300_000, 2, sequence, close)
        }.toByteArray())
        val stream = RithmicRangeStream(RithmicRangeRequest(RangeSeries("MESZ6", 4), spec), 0)
        stream.live(message("first", 5500.75), 1)
        stream.live(message("first", 5501.0), 2)
        assertEquals(1, stream.snapshot.candles.size)
        assertEquals(550100L, stream.snapshot.candles.single().close)

        stream.live(message("second", 5501.25), 3)
        assertEquals(2, stream.snapshot.candles.size)
        assertNull(stream.snapshot.issue)
    }
}
