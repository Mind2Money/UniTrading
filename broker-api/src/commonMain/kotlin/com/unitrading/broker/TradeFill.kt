package com.unitrading.broker

/** A live, confirmed entry or protection fill, emitted once per order, never from history. */
data class TradeFill(
    val accountId: String,
    val orderId: String,
    val executionId: String,
    val role: OrderRole,
    /** Captured at execution, never inferred from a chart or selected account. */
    val symbol: String? = null,
    val side: Side? = null,
    val kind: OrderKind? = null,
    /** A sell can also close a long. Only an independently verified entry can announce long/short. */
    val opensPosition: Boolean = false,
    val partial: Boolean? = null,
) {
    init { require(role != OrderRole.UNRESOLVED) }
}
