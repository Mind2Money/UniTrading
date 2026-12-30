package com.unitrading.broker

import kotlinx.coroutines.flow.StateFlow

/** Timestamp from the live broker connection. Never use the local receipt time, replay data
 * or a simulated clock here. Disconnects and staleness are checked by the consumer. */
interface BrokerExchangeClock {
    val exchangeTimeMs: StateFlow<Long?>
}
