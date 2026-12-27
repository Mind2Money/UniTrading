package com.unitrading.broker

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Set only on execution of a follower command, including child orders and replacement legs.
 * A context element (rather than a broker/account switch) keeps parallel manual requests manual.
 * This is an origin tag, never authorization to bypass account checks or request budgets.
 */
object CopyOrderOrigin : CoroutineContext.Element {
    object Key : CoroutineContext.Key<CopyOrderOrigin>
    override val key: CoroutineContext.Key<CopyOrderOrigin> get() = Key
}

/**
 * Last check for a new follower order after queueing. This callback is invoked under broker locks,
 * so it must only read state, must be side-effect free, and must tolerate repeated checks.
 * A broker may already show itself busy for this very order at that point.
 */
class CopyWriteFence(val valid: () -> Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CopyWriteFence>

    fun allowsSend(): Boolean = try { valid() } catch (_: Exception) { false }
}
