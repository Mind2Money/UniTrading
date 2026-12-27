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
 * Last check for a follower write after queueing. This callback is invoked under broker locks,
 * so it must only read state, must be side-effect free, and must tolerate repeated checks.
 * A broker may already show itself busy for this very order at that point.
 */
class CopyWriteFence(val valid: () -> Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CopyWriteFence>

    // Guarded closes may have to clear surviving protection after the confirmed flat
    // snapshot replaces the one used at the liquidation gate.
    private var cleanup: (() -> Boolean)? = null
    constructor(valid: () -> Boolean, cleanup: () -> Boolean) : this(valid) { this.cleanup = cleanup }

    fun allowsSend(kind: String): Boolean = try {
        if (kind == "cancel") cleanup?.invoke() ?: valid() else valid()
    } catch (_: Exception) { false }

    fun allowsSend(): Boolean = try { valid() } catch (_: Exception) { false }
}
