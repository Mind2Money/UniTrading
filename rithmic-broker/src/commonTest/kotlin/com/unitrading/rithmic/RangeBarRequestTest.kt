package com.unitrading.rithmic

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
}
