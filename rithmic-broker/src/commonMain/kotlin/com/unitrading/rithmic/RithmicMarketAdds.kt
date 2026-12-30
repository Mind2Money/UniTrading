package com.unitrading.rithmic

import com.unitrading.broker.*

/**
 * Proof for a plain, locally submitted market add. All calls hold the broker lock.
 * Receipts, exchange fills and the PnL net can arrive in any order. Neither a
 * position change alone nor a copied/foreign fill can authorize a larger exit.
 */
internal class RithmicMarketAdds(private val resizePending: (String, String) -> Boolean) {
    private val books = mutableMapOf<Pair<String, String>, Book>()

    class Book(val before: AccountSnapshot, val position: Position) {
        val key = before.accountId to position.symbol
        val accepted = mutableMapOf<String, Long>()
        val filled = mutableMapOf<String, Long>()
        var awaitingReceipt = false
        var reducing = false
        var confirmed = position.lotsHundredths
    }

    fun reset() = books.clear()
    fun forget(account: String, symbol: String) { books.remove(account to symbol) }

    fun begin(state: AccountSnapshot, request: OrderRequest): Book? {
        if (!state.holdingsComplete || request.kind != OrderKind.MARKET) return null
        val p = state.positions.singleOrNull { it.symbol == request.symbol } ?: return null
        if (p.side != request.side) return null
        val previous = books[state.accountId to p.symbol]
        if (previous?.reducing == true) return null
        if (previous != null && !previous.awaitingReceipt && previous.position.id == p.id &&
            previous.position.side == p.side && previous.position.openedAtMs == p.openedAtMs &&
            (previous.accepted != previous.filled || !p.protectionEditable || p.lotsHundredths != previous.confirmed)) {
            // A second click or the next partial can beat the first resize report.
            previous.awaitingReceipt = true
            return previous
        }
        if (!p.protectionEditable) return null
        val legs = state.orders.filter { it.request.symbol == p.symbol && it.request.side != p.side }
        val named = listOfNotNull(p.stopLossOrderId, p.takeProfitOrderId)
        if (legs.isEmpty() || legs.size != named.size || legs.any {
                it.id !in named || !it.isProtection || it.positionId != p.id || it.filledLotsHundredths != 0L ||
                    it.request.lotsHundredths != p.lotsHundredths
            }) return null
        // Do not retain the account's complete order/fill history while a report is pending.
        val baseline = AccountSnapshot(state.accountId, 0, positions = listOf(p), orders = legs)
        return Book(baseline, p).also { it.awaitingReceipt = true; books[it.key] = it }
    }

    fun receipt(book: Book, basket: String?, quantity: Long) {
        if (books[book.key] !== book) return
        book.awaitingReceipt = false
        if (basket != null) book.accepted[basket] = quantity
        if (book.accepted.isEmpty()) books.remove(book.key)
    }

    /** Called only for newly inserted fill IDs, never on repeated notifications. */
    fun fill(fill: RithmicFill) {
        val key = fill.accountId to fill.symbol
        val book = books[key] ?: return
        if (fill.side != book.position.side) {
            // Freeze unsent edits until the PnL feed tells us the remaining size.
            book.reducing = true
            return
        }
        if (fill.quantity !in 1L..Int.MAX_VALUE.toLong() ||
            !book.awaitingReceipt && fill.basketId !in book.accepted) {
            books.remove(key)
            return
        }
        book.filled[fill.basketId] = (book.filled[fill.basketId] ?: 0L) + fill.quantity * 100
    }

    fun netChanged(before: AccountSnapshot, after: AccountSnapshot, symbol: String, resizer: ProtectionResizer) {
        val account = after.accountId
        val book = books[account to symbol]
        val id = "$account:$symbol"
        if (book == null) {
            resizer.changed(before, after, id)
            return
        }
        val old = before.positions.singleOrNull { it.id == id }
        val p = after.positions.singleOrNull { it.id == id }
        val same = old != null && p != null && p.side == old.side && p.openedAtMs == book.position.openedAtMs
        if (!same || p.lotsHundredths < old.lotsHundredths || book.reducing) {
            forget(account, symbol)
            // Carry only edits already put on the wire into the normal reduction plan.
            val manualReduction = same && p.lotsHundredths < old.lotsHundredths &&
                old.lotsHundredths == book.confirmed && book.confirmed > book.position.lotsHundredths &&
                old.stopLossOrderId == book.position.stopLossOrderId && old.takeProfitOrderId == book.position.takeProfitOrderId
            resizer.changed(before, after, id, followGrowth = manualReduction)
            return
        }
        // The default growth path drops any old plan. Keep a verified plan so the
        // next partial can recognize a late acknowledgement of its previous size.
        if (book.confirmed == book.position.lotsHundredths) resizer.changed(before, after, id)
        check(after, symbol, resizer)
    }

    fun check(state: AccountSnapshot, symbol: String, resizer: ProtectionResizer) {
        val key = state.accountId to symbol
        val book = books[key] ?: return
        if (!state.holdingsComplete || book.awaitingReceipt || book.reducing) return
        val old = book.position
        val p = state.positions.singleOrNull { it.symbol == symbol }
        if (p == null || p.id != old.id || p.side != old.side || p.openedAtMs != old.openedAtMs ||
            p.lotsHundredths < book.confirmed ||
            book.filled.any { (basket, size) -> size > (book.accepted[basket] ?: 0L) }) {
            books.remove(key)
            return
        }
        if (p.lotsHundredths != old.lotsHundredths + book.filled.values.sum()) return
        if (p.lotsHundredths > book.confirmed) {
            val prior = book.confirmed
            book.confirmed = p.lotsHundredths
            resizer.changed(book.before, state, old.id, followGrowth = true,
                fence = CopyWriteFence {
                    // While an accepted edit awaits its order report, the normal command
                    // barrier blocks all writes but we still need its dispatched quantity.
                    books[key] === book && book.confirmed == p.lotsHundredths &&
                        (!book.reducing || resizePending(book.before.accountId, symbol))
                },
                priorCoverage = prior)
        }
        if (p.protectionEditable && book.accepted == book.filled &&
            p.stopLossOrderId == old.stopLossOrderId && p.takeProfitOrderId == old.takeProfitOrderId)
            books.remove(key)
    }

    fun onResizeWarning(state: AccountSnapshot?, message: String): String {
        if (state == null || !state.holdingsComplete) return message
        val gaps = state.positions.flatMap { p ->
            val book = books[state.accountId to p.symbol]
            if (book == null || !message.startsWith(p.symbol + " 加仓后") || book.confirmed != p.lotsHundredths)
                return@flatMap emptyList()
            // A later market order must establish fresh full coverage after a failed adjustment.
            books.remove(book.key)
            book.before.orders.mapNotNull { leg ->
                val current = state.orders.singleOrNull { it.id == leg.id && it.positionId == p.id } ?: return@mapNotNull null
                val missing = p.lotsHundredths - (current.request.lotsHundredths - current.filledLotsHundredths)
                if (missing <= 0) return@mapNotNull null
                val label = if (leg.role == OrderRole.STOP_LOSS) "止损" else "止盈"
                "$label 尚缺 ${missing / 100} 张"
            }
        }
        return if (gaps.isEmpty()) message else message + "按当前回报，" + gaps.joinToString("、") + "。"
    }
}
