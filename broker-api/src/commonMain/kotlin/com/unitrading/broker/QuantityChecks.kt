package com.unitrading.broker

import kotlinx.coroutines.flow.Flow

/** Public, non-identifying view. A native rule quantity is never an OrderCapacity. */
data class CapacityReference(
    val status: String,
    val message: String,
    val remainingNative: Long? = null,
    val explicitDenial: Boolean = false,
    val revision: Long = 0,
)

data class QuantityCheck(val order: OrderRequest)
enum class QuantityDecision { NOT_SENT, UNKNOWN, REJECTED, LOCKED, ACCEPTED }
data class QuantityCheckResult(
    val decision: QuantityDecision,
    val lotsHundredths: Long,
    val message: String,
    val quota: CapacityQuota? = null,
)

/** Opt-in capability. The account guard delegates this along with the rest of AccountSession. */
interface QuantityChecks {
    /** Collect only while a ticket is mounted. Never starts a dry run. */
    fun reference(order: OrderRequest): Flow<CapacityReference>
    /** null means no automatic attempt is due. Explicit confirmation is always a separate user action. */
    suspend fun firstDeniedCheck(order: OrderRequest, hint: Long?): OrderCapacity?
    /** A session-local result for this exact input and account state. Never sends a probe.
     * After remainingMs reaches zero this is a display hint only, even on a newly mounted ticket. */
    suspend fun cachedMaximum(order: OrderRequest): OrderCapacity? = null
    /** A visible ticket changed. Shares the normal search but observes background budgets. */
    suspend fun preflight(order: OrderRequest, hint: Long?): OrderCapacity?
    suspend fun check(check: QuantityCheck): QuantityCheckResult
    fun remainingMs(order: OrderRequest, proof: OrderCapacity): Long
    fun remainingMs(order: OrderRequest, result: QuantityCheckResult): Long
}

/** Only installed for an explicitly reviewed, risk-sized opening order.
 * A suspending guard or REST queue must not extend the broker proof's lifetime. */
class ReviewedCapacity(val order: OrderRequest, val proof: OrderCapacity) :
    kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<ReviewedCapacity>
}
