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

/** Search hints in whole contracts, never evidence. Keep a flat and a held sample for each
 * exact ticket. Position changes retire approvals immediately, but can guide the next search. */
internal class CapacityHints {
    private data class Key(val owner: RuleOwner, val contract: Long, val input: OrderRequest)
    private data class Sample(val held: Long, val maximum: Long)
    private class History(val route: Any?, val ruleVersion: Long?) {
        var flat: Sample? = null
        var open: Sample? = null
    }
    data class Start(val known: Long, val projected: Long)
    private val history = linkedMapOf<Key, History>()

    fun clear() = history.clear()

    private fun key(c: CapacityContext) = Key(c.owner, c.contractId, c.input)
    private fun matching(c: CapacityContext) = history[key(c)]?.takeIf {
        it.route === c.route && it.ruleVersion == c.ruleVersion
    }

    private fun held(c: CapacityContext, account: AccountSnapshot?): Long? {
        if (account == null || !account.holdingsComplete || account.accountId != c.owner.account.toString()) return null
        val positions = account.positions.filter { it.symbol == c.input.symbol }
        if (positions.isEmpty()) return 0
        val p = positions.singleOrNull() ?: return null
        if (p.side != c.input.side || p.lotsHundredths <= 0 || p.lotsHundredths % 100 != 0L) return null
        return (p.lotsHundredths / 100).takeIf { it <= Int.MAX_VALUE }
    }

    fun start(c: CapacityContext, account: AccountSnapshot?): Start? {
        val samples = matching(c) ?: return null
        val size = held(c, account) ?: return null
        val prior = if (size == 0L) samples.flat ?: samples.open else samples.open ?: samples.flat
        prior ?: return null
        return Start(prior.maximum, prior.maximum + prior.held - size)
    }

    fun remember(c: CapacityContext, account: AccountSnapshot?, maximum: Long) {
        val size = held(c, account) ?: return
        if (maximum !in 100L until Int.MAX_VALUE * 100L || maximum % 100 != 0L) return
        val k = key(c)
        val samples = matching(c) ?: History(c.route, c.ruleVersion)
        val sample = Sample(size, maximum / 100)
        if (size == 0L) samples.flat = sample else samples.open = sample
        history.remove(k)
        if (history.size >= 128) history.remove(history.keys.first())
        history[k] = samples
    }
}
