package com.unitrading.ui

import com.unitrading.broker.*

/** Only a confirmed snapshot for the routed contract can enable new-order chart lines. */
internal fun AccountSnapshot.flatForTicket(expectedAccount: String, instrument: Instrument): Boolean {
    val contract = instrument.executionSymbol ?: return false
    return accountId == expectedAccount && holdingsComplete &&
        positions.none { it.symbol == contract && it.lotsHundredths != 0L }
}

internal class TicketChartControl(val visible: Boolean, val available: Boolean, val display: (Boolean) -> Unit)
