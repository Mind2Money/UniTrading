package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

/** Last fully attributed, settled cycle. Never persisted or reused by a new binding. */
internal data class CopyHolding(val source: CopyFrame, val follower: CopyFrame)

private fun CopyEndpoint.unambiguous(): Boolean {
    val state = session.state.value
    fun alias(symbol: String) = symbol != spec.symbol && copyDelivery(symbol) == copyDelivery(spec.symbol)
    return state.holdingsComplete && state.positions.none { alias(it.symbol) } &&
        state.orders.none { alias(it.request.symbol) } && state.executions.none { alias(it.symbol) }
}

/** A bounded, read-only wait on the existing feeds. It cannot recreate an entry,
 * restart a worker, or turn an old position into a new liquidation on a timer. */
internal suspend fun recoverCopyExit(
    src: CopyEndpoint, dst: CopyEndpoint, held: CopyHolding,
    allowed: () -> Boolean, intent: (String) -> Unit,
): Boolean {
    val leader = requireNotNull(held.source.position)
    val original = requireNotNull(held.follower.position)
    val seen = held.source.fills.mapTo(hashSetOf()) { it.id }
    val job = currentCoroutineContext().job
    fun active() = job.isActive && allowed()
    val m = withTimeoutOrNull(90_000) {
        combine(src.plugin.market, dst.plugin.market) { a, b -> a.connected && b.connected }.first { it }
        // A connected socket can precede the authoritative post-login snapshots.
        delay(600)
        withTimeoutOrNull(12_000) evidence@{
            while (job.isActive) {
                if (src.ready && dst.exitReady(held.follower) && src.current() && dst.current() &&
                    src.session.state.value.holdingsComplete && dst.session.state.value.holdingsComplete) {
                    if (!active()) return@evidence null
                    if (!dst.unambiguous() || !src.unambiguous() || dst.frame() != held.follower) return@evidence null
                    val now = src.frame()
                    if (now.position == null && copyExposure(false, now.orders).leaderReady &&
                        now.fills.toHashSet().containsAll(held.source.fills) && now.closingFills(leader, seen, null) != null)
                        return@evidence now
                }
                delay(150)
            }
            null
        }
    } ?: return false
    fun valid() = active() && src.ready && src.unambiguous() && dst.unambiguous() &&
        src.frame() == m && dst.frame() == held.follower
    val result = dst.queue.withLock(CopyPriority.CLOSE) {
        if (!src.ready || !dst.exitReady(held.follower) || !valid()) return@withLock null
        val id = requestId()
        intent(id)
        val fence = CopyWriteFence(::valid) {
            active() && dst.unambiguous() && dst.frame().position == null
        }
        if (!valid()) return@withLock null
        withContext(CopyOrderOrigin + fence) { dst.exits.close(dst.key, dst.session, id, original) }
    } ?: return false
    if (result.outcome != CommandOutcome.UNKNOWN) result.requireCopyAccepted()
    waitForCopy("重连残仓平仓待确认") {
        val frame = dst.frame()
        frame.clean() && dst.exitReady(held.follower) &&
            dst.exits.reconcile(CopyRouteKey(dst.key, original.symbol), frame)
    }
    return true
}
