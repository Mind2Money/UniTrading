package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*

/** Exactly one owner for a delivery outside the configured pairs. A position,
 * its post-arm executions and the account identity must agree before a close.
 * No symbol search, quote subscription, trial, polling or blind retry. */
internal class CopyOutside(
    private val plugin: BrokerPlugin,
    private val session: GuardedAccountSession,
    private val queue: CopyWriteQueue,
    private val account: CopyAccount,
    private val exits: CopyExitBook,
    private val baseline: (String) -> List<Execution>,
    private val enabled: (String) -> Boolean,
    private val trace: (String, String) -> Unit,
    private val log: (String, String, Boolean) -> Unit,
) {
    private class Book(val ledger: CopyLedger) {
        var sent = false
        var closing: Position? = null
        var seen = emptySet<String>()
        var exitId: String? = null
        var warned = false
        var failed = false
    }
    private val books = mutableMapOf<String, Book>()

    suspend fun observe(snapshot: AccountSnapshot, subscribed: Set<String>) {
        // The pending keys also see the final empty frame. An alias of a selected
        // delivery cannot be treated as an unrelated, independently owned net.
        val symbols = snapshot.positions.map { it.symbol }.toSet() +
            books.filterValues { it.sent || it.ledger.net != 0L }.keys
        for (code in symbols) {
            if (code in subscribed || code.isBlank()) continue
            val book = books.getOrPut(code) { Book(CopyLedger(baseline(code))) }
            if (book.failed) continue
            try {
                val fills = snapshot.executions.filter { it.symbol == code }
                book.ledger.observe(fills) { true }
                val held = snapshot.positions.filter { it.symbol == code }
                val orders = snapshot.orders.filter { it.request.symbol == code }
                val position = held.singleOrNull()
                if (held.isEmpty() && book.ledger.net == 0L && orders.none { it.isProtection || it.role == OrderRole.UNRESOLVED }) {
                    if (book.sent) {
                        if (!exits.reconcile(CopyRouteKey(account, code), CopyFrame(null, orders, fills))) continue
                        log(code, "范围外独立仓已核对平仓，继续复制", false)
                    }
                    book.sent = false
                    book.warned = false
                    continue
                }
                if (book.sent) {
                    val original = book.closing ?: continue
                    val after = CopyFrame(position, orders, fills)
                    if (after.closingFills(original, book.seen, book.exitId) == null) continue
                    exits.reconcile(CopyRouteKey(account, code), after)
                    book.sent = false
                    book.warned = false
                    log(code, "原独立仓已平，继续核对新成交", false)
                }
                if (position == null || position.lotsHundredths <= 0L || position.net != book.ledger.net ||
                    orders.any { it.role == OrderRole.UNRESOLVED } || !enabled(code)) {
                    if (!book.warned) log(code, "独立仓位、合约或委托尚未确认，未发送平仓，请核对", true)
                    book.warned = true
                    continue
                }
                val job = currentCoroutineContext().job
                fun valid(): Boolean {
                    val now = session.state.value
                    return job.isActive && enabled(code) && now.accountId == snapshot.accountId && now.holdingsComplete &&
                        now.positions.filter { it.symbol == code } == held &&
                        now.orders.filter { it.request.symbol == code } == orders &&
                        now.executions.filter { it.symbol == code } == fills
                }
                // Check idle state before queuing, not from the transport fence:
                // at that point the broker has already registered this command.
                val exit = CopyLiquidation(account.account, position, orders)
                if (!plugin.copyReady(account.account, exit)) continue
                val result = queue.withLock(CopyPriority.CLOSE) {
                    if (!plugin.copyReady(account.account, exit) || !valid()) return@withLock null
                    val id = requestId()
                    trace(code, id)
                    val fence = CopyWriteFence(::valid) {
                        val now = session.state.value
                        job.isActive && enabled(code) && now.accountId == snapshot.accountId && now.holdingsComplete &&
                            now.positions.none { it.symbol == code }
                    }
                    if (!valid()) return@withLock null
                    book.sent = true
                    book.closing = position
                    book.seen = fills.mapTo(hashSetOf()) { it.id }
                    book.exitId = null
                    withContext(CopyOrderOrigin + fence) { exits.close(account, session, id, position) }
                } ?: continue
                book.exitId = result.exitOrder(position)
                if (result.outcome == CommandOutcome.NOT_SENT && !valid()) {
                    book.sent = false
                    continue
                }
                if (!result.accepted || result.outcome != CommandOutcome.ACCEPTED)
                    log(code, "独立仓平仓未确认，未重复提交，请核对 · ${result.message.take(80)}", true)
                else log(code, "独立仓平仓已受理 · ${position.lotsHundredths / 100} 张，等待核对", false)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                book.failed = true
                log(code, "独立仓平仓待核对，未重试 · ${e.message.orEmpty().take(80)}", true)
            }
        }
    }
}

// A symbol or contract ID is sometimes returned in place of an actual order ID.
internal fun TradeResult.exitOrder(position: Position) = entityId?.takeIf {
    it.isNotBlank() && it != position.symbol && it != position.id && it != position.id.substringAfter(':')
}

/** Accept a coalesced close + new position only with an exact exit ID, a
 * zero crossing, and independent fills explaining the entire current net.
 * Return only the old cycle's exit fills. Never guess from a changed side. */
internal fun CopyFrame.closingFills(previous: Position, seen: Set<String>, exitId: String?): List<Execution>? {
    val added = fills.filterNot { it.id in seen }
    if (added.isEmpty() || added.distinctBy { it.id }.size != added.size ||
        added.any { !it.sideKnown || it.id.isBlank() || it.lotsHundredths <= 0L || it.lotsHundredths % 100L != 0L }) return null
    if (position == null && orders.all { it.role == OrderRole.ENTRY && it.id != exitId } &&
        added.all { it.side != previous.side } &&
        added.sumOf { it.lotsHundredths } == previous.lotsHundredths) return added
    if (exitId == null || orders.any { it.role == OrderRole.UNRESOLVED || it.id == exitId }) return null
    val exits = added.takeWhile { it.orderId == exitId && it.side != previous.side }
    if (exits.sumOf { it.lotsHundredths } != previous.lotsHundredths || exits.size == added.size) return null
    val tail = added.drop(exits.size)
    if (tail.any { it.orderId.isBlank() || it.orderId == exitId } ||
        tail.sumOf { it.lotsHundredths * it.side.direction } != net) return null
    if (position == null && !clean()) return null
    return exits
}
