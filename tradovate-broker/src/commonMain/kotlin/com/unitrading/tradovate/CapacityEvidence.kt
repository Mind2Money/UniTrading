package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow

internal const val CAPACITY_FRESH_MS = 15_000L

// The wire body takes its quantity from the boundary search. A market order has no entry price.
internal fun OrderRequest.capacityInput() = copy(lotsHundredths = 0,
    entryPrice = entryPrice.takeUnless { kind == OrderKind.MARKET }, stopLoss = null, takeProfit = null,
    fromPositionDrawing = false)

internal enum class CapacityOutcome { NOT_SENT, UNKNOWN, REJECTED, LOCKED, CONFIRMED }
internal data class CapacityContext(val owner: RuleOwner, val generation: Long, val revision: Long, val ruleVersion: Long?,
    val contractId: Long, val input: OrderRequest, val basis: List<Any?>, val funds: List<Long?>, val route: Any?)
internal data class CapacityEvidence(val context: CapacityContext, val at: Long, val result: OrderCapacity,
    val outcome: CapacityOutcome, val fallback: Boolean, val sends: Int, val localEstimate: Long? = null) {
    val source get() = if (sends > 0) "DRYRUN" else "LOCAL"
    val unit = "ADDITIONAL_LOTS_HUNDREDTHS"
    val failureReason get() = result.message
    // Upper bound on *display/validation* freshness, aligned with the broker quote age.
    // Automatic preflight may reuse a matching proof. Manual refresh and final admission are independent.
    fun fresh(now: Long) = outcome in setOf(CapacityOutcome.CONFIRMED, CapacityOutcome.REJECTED, CapacityOutcome.LOCKED) &&
        now - at in 0L until CAPACITY_FRESH_MS
}
internal class CapacityFlight<T>(val context: CapacityContext, val task: Deferred<T>, var waiters: Int = 1,
    val automatic: MutableStateFlow<Boolean>? = null)
