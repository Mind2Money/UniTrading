package com.unitrading.app

import java.math.RoundingMode

internal data class CopyDisconnect(
    val time: Long, val group: String, val leader: CopyBook, val follower: CopyBook,
    val fillsBefore: Set<String>, val newFills: List<String> = emptyList(),
)

internal enum class CopyProblem(val urgent: Boolean) {
    OFFLINE(false), REVIEW(false), MISMATCH(false), EXTERNAL(true), RESIDUAL(true), STOP(true), EXIT(true)
}
internal data class CopyAlert(val key: CopyRouteKey, val issue: CopyProblem)

internal data class CopyDifference(val expected: Long, val actual: Long) {
    val difference get() = actual - expected
}

private fun CopyBook.verifiedNet(delivery: String): Long? {
    if (!complete) return null
    val matches = rows.filter { copyDelivery(it.symbol) == delivery }
    if (matches.size > 1 || matches.any { it.unresolved }) return null
    return matches.singleOrNull()?.net ?: 0L
}

/** Display only. Never issue orders from a comparison or combine Mini/Micro positions. */
internal fun CopyView.difference(g: CopyGroup, f: CopyFollower, symbol: String): CopyDifference? {
    if (f.paused || g.id !in active || f.account !in runningFollowers[g.id].orEmpty() ||
        trialSetups[g.id]?.allows(symbol) != true || !f.size.supported) return null
    val d = copyDelivery(symbol) ?: return null
    val route = routes.keys.singleOrNull { it.account == f.account && copyDelivery(it.symbol) == d } ?: return null
    if (route in busyRoutes || route in waitingRoutes || routes[route]?.mode == CopyRouteMode.STOPPED) return null
    val source = books[g.master]?.verifiedNet(d) ?: return null
    val book = books[f.account] ?: return null
    if (book.rows.any { copyDelivery(it.symbol) == d && it.entries > 0 }) return null
    val actual = book.verifiedNet(d) ?: return null
    val ratio = if (f.size == CopySize.SAME) 1.0 else f.value
    val expected = runCatching {
        source.toBigDecimal().movePointLeft(2).multiply(ratio.toBigDecimal())
            .setScale(0, RoundingMode.DOWN).movePointRight(2).longValueExact()
    }.getOrNull() ?: return null
    return CopyDifference(expected, actual)
}

/** Confirm a passive discrepancy across refreshes. Explicit failures are immediate.
 * A paused account can be inspected, but differences never re-arm its worker. */
internal class CopySignalFilter {
    private val observed = mutableMapOf<CopyAlert, Long>()

    fun update(view: CopyView, now: Long = System.nanoTime()): Set<CopyAlert> {
        val active = mutableSetOf<CopyAlert>()
        val result = mutableSetOf<CopyAlert>()
        fun flag(route: CopyRouteKey, problem: CopyProblem, delayed: Boolean = false) {
            val alert = CopyAlert(route, problem)
            active += alert
            if (!delayed || now - observed.getOrPut(alert) { now } >= 2_000_000_000L) result += alert
        }
        for (g in view.groups) for (f in g.followers) {
            val account = f.account
            val id = CopyRouteKey(account, "")
            val status = view.status[account].orEmpty()
            if (account in view.disconnects) flag(id, CopyProblem.OFFLINE)
            if (status.startsWith("暂停 ·") && listOf("非复制", "非跟单", "外部交易", "单独修改", "其他委托").any { it in status })
                flag(id, CopyProblem.EXTERNAL)
            if (f.paused) continue
            val lost = account in view.disconnects
            if (!lost && account !in view.runningFollowers[g.id].orEmpty()) continue
            val follower = view.books[account] ?: continue
            if (!follower.complete) continue
            for (row in follower.rows.filter { it.net != 0L }) {
                if (!row.inScope) {
                    if (!lost) flag(CopyRouteKey(account, row.symbol), CopyProblem.EXTERNAL, delayed = true)
                    continue
                }
                val key = CopyRouteKey(account, row.symbol)
                if (key in view.busyRoutes) continue
                val delivery = copyDelivery(row.symbol) ?: continue
                val leader = view.books[g.master]
                if (leader?.verifiedNet(delivery) == 0L) flag(key, CopyProblem.RESIDUAL, true)
                val hasLeaderStop = leader?.rows?.any { copyDelivery(it.symbol) == delivery && it.stopLots != null } == true
                if (!row.covered && (!row.noStop || g.requireStop || hasLeaderStop)) flag(key, CopyProblem.STOP, true)
            }
            for ((key, route) in view.routes) if (key.account == account) {
                if (route.mode != CopyRouteMode.READY) {
                    flag(key, if ("平仓" in route.note) CopyProblem.EXIT else CopyProblem.REVIEW)
                }
                val diff = view.difference(g, f, key.symbol) ?: continue
                if (diff.difference != 0L && diff.expected != 0L) flag(key, CopyProblem.MISMATCH, true)
            }
        }
        observed.keys.retainAll(active)
        return result
    }
}
