package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Position
import com.unitrading.broker.Side
import com.unitrading.broker.OrderKind
import com.unitrading.broker.breakEvenStop
import com.unitrading.broker.checkedAdd
import com.unitrading.broker.commission
import com.unitrading.broker.grossPnl
import com.unitrading.broker.multiplyDivide

/** The replay ledger is deliberately independent of every broker account and order route. */
internal data class ReplayTrade(val position: Position, val exit: Long, val exitTimeMs: Long, val pnlMicros: Long, val reason: String)
internal data class ReplayPending(val id: Long, val symbol: String, val side: Side, val kind: OrderKind, val quantity: Long,
    val price: Long, val stop: Long?, val target: Long?)
/** Monetary cost relative to the first fill, retained independently from the rounded display price. */
internal data class ReplayEntryCost(val anchor: Long, val adjustmentMicros: Long)
private fun displayEntryPrice(spec: Instrument, cost: ReplayEntryCost, quantity: Long): Long {
    if (spec.tickValueMicrosPerLot <= 0) return cost.anchor
    val priceQuantity = multiplyDivide(cost.adjustmentMicros, spec.tickSize, 100, spec.tickValueMicrosPerLot)
    val whole = priceQuantity / quantity
    val fraction = priceQuantity % quantity
    // The anchor is a positive price: an exact half rounds toward the higher
    // price, even when the adjustment relative to the anchor is negative.
    val rounded = when {
        fraction > 0 && fraction >= quantity / 2 + quantity % 2 -> whole + 1
        fraction < 0 && -fraction > quantity / 2 -> whole - 1
        else -> whole
    }
    return checkedAdd(cost.anchor, rounded)
}
internal data class ReplayState(
    val index: Int, val positions: List<Position> = emptyList(), val trades: List<ReplayTrade> = emptyList(), val nextId: Long = 1,
    val pending: List<ReplayPending> = emptyList(), val lastNotice: String? = null,
    val entryCosts: Map<String, ReplayEntryCost> = emptyMap(),
) {
    /** Return cost-adjusted gross P&L for the complete position or a proportion of it. */
    fun positionGrossPnl(spec: Instrument, position: Position, exit: Long, quantity: Long = position.lotsHundredths): Long {
        val current = positions.firstOrNull { it.id == position.id } ?: position
        require(quantity > 0 && quantity <= current.lotsHundredths)
        val cost = entryCosts[current.id] ?: ReplayEntryCost(current.entryPrice, 0)
        val adjustment = if (quantity == current.lotsHundredths) cost.adjustmentMicros
            else multiplyDivide(cost.adjustmentMicros, quantity, 1, current.lotsHundredths)
        val gross = grossPnl(spec, current.side, quantity, cost.anchor, exit)
        require(adjustment != Long.MIN_VALUE) { "数值超过支持范围" }
        return checkedAdd(gross, if (current.side == Side.BUY) -adjustment else adjustment)
    }

    fun enqueue(spec: Instrument, side: Side, kind: OrderKind, quantity: Long, price: Long, stop: Long?, target: Long?, current: Long): ReplayState {
        require(kind != OrderKind.MARKET) { "市价单应立即成交" }
        require(spec.tickSize > 0 && price > 0 && price % spec.tickSize == 0L) { "挂单价格无效" }
        require(if (kind == OrderKind.LIMIT) { if (side == Side.BUY) price < current else price > current }
            else { if (side == Side.BUY) price > current else price < current }) { "挂单价格方向不正确" }
        // Reuse the same contract, quantity and protection checks at the intended entry price.
        open(spec, Candle(0, price, price, price, price), side, quantity, stop, target)
        return copy(pending = pending + ReplayPending(nextId, spec.replayOrderSymbol, side, kind, quantity, price, stop, target), nextId = nextId + 1)
    }
    fun modifyPending(spec: Instrument, id: Long, price: Long, stop: Long?, target: Long?, current: Long): ReplayState {
        val existing = pending.firstOrNull { it.id == id && it.symbol == spec.replayOrderSymbol } ?: error("模拟挂单不存在")
        enqueue(spec, existing.side, existing.kind, existing.quantity, price, stop, target, current)
        return copy(pending = pending.map { if (it.id == id) it.copy(price = price, stop = stop, target = target) else it })
    }
    fun open(spec: Instrument, candle: Candle, side: Side, quantity: Long, stop: Long?, target: Long?): ReplayState {
        require(spec.lotStepHundredths > 0 && quantity > 0 && quantity >= spec.minLotsHundredths && quantity <= spec.maxLotsHundredths && quantity % spec.lotStepHundredths == 0L) { "数量不符合合约手数限制" }
        val entry = candle.close
        require(entry > 0 && spec.tickSize > 0 && entry % spec.tickSize == 0L) { "当前 K 线价格无效" }
        var remaining = quantity
        var state = this
        // Futures accounts are netted: opposite orders reduce existing lots in opening order before reversing.
        val symbol = spec.replayOrderSymbol
        for (position in positions.filter { it.symbol == symbol && it.side != side }) {
            if (remaining == 0L) break
            val closedLots = minOf(remaining, position.lotsHundredths)
            val entryFee = if (closedLots == position.lotsHundredths) position.entryFeeMicros
                else multiplyDivide(position.entryFeeMicros, closedLots, 1, position.lotsHundredths)
            val part = position.copy(lotsHundredths = closedLots, entryFeeMicros = entryFee)
            val gross = state.positionGrossPnl(spec, position, entry, closedLots)
            val net = checkedAdd(gross, -checkedAdd(entryFee, commission(spec, closedLots)))
            val rest = position.lotsHundredths - closedLots
            val cost = state.entryCosts[position.id]
            val remainingCost = if (rest == 0L || cost == null) null else {
                val allocated = multiplyDivide(cost.adjustmentMicros, closedLots, 1, position.lotsHundredths)
                cost.copy(adjustmentMicros = cost.adjustmentMicros - allocated)
            }
            state = state.copy(positions = state.positions.mapNotNull {
                if (it.id != position.id) it else if (rest == 0L) null
                else it.copy(lotsHundredths = rest, entryFeeMicros = it.entryFeeMicros - entryFee,
                    entryPrice = remainingCost?.let { cost -> displayEntryPrice(spec, cost, rest) } ?: it.entryPrice,
                    version = checkedAdd(it.version, 1))
            }, trades = state.trades + ReplayTrade(part, entry, candle.timeMs, net, "反向减仓"),
                entryCosts = if (remainingCost == null) state.entryCosts - position.id else state.entryCosts + (position.id to remainingCost))
            remaining -= closedLots
        }
        if (remaining == 0L) return state
        require(stop == null || stop > 0 && stop % spec.tickSize == 0L && (if (side == Side.BUY) stop < entry else stop > entry)) { "止损价格无效或方向不正确" }
        require(target == null || target > 0 && target % spec.tickSize == 0L && (if (side == Side.BUY) target > entry else target < entry)) { "止盈价格无效或方向不正确" }
        val fee = commission(spec, remaining)
        val existing = state.positions.firstOrNull { it.symbol == symbol && it.side == side }
        if (existing != null) {
            val cost = state.entryCosts[existing.id] ?: ReplayEntryCost(existing.entryPrice, 0)
            var total = checkedAdd(existing.lotsHundredths, remaining)
            var fees = checkedAdd(existing.entryFeeMicros, fee)
            var adjustment = checkedAdd(cost.adjustmentMicros, grossPnl(spec, Side.BUY, remaining, cost.anchor, entry))
            // Earlier in-memory versions could have several positions. Combine only those with the
            // same protection so an existing stop or target is never silently discarded.
            val peers = state.positions.filter { it.id != existing.id && it.symbol == symbol && it.side == side &&
                it.stopLoss == existing.stopLoss && it.takeProfit == existing.takeProfit }
            for (peer in peers) {
                val peerCost = state.entryCosts[peer.id] ?: ReplayEntryCost(peer.entryPrice, 0)
                total = checkedAdd(total, peer.lotsHundredths)
                fees = checkedAdd(fees, peer.entryFeeMicros)
                adjustment = checkedAdd(adjustment, grossPnl(spec, Side.BUY, peer.lotsHundredths, cost.anchor, peerCost.anchor))
                adjustment = checkedAdd(adjustment, peerCost.adjustmentMicros)
            }
            val nextCost = ReplayEntryCost(cost.anchor, adjustment)
            val merged = existing.copy(lotsHundredths = total, entryPrice = displayEntryPrice(spec, nextCost, total),
                stopLoss = stop ?: existing.stopLoss, takeProfit = target ?: existing.takeProfit,
                entryFeeMicros = fees, version = checkedAdd(existing.version, 1))
            val peerIds = peers.map { it.id }.toSet()
            return state.copy(positions = state.positions.mapNotNull { if (it.id == existing.id) merged else it.takeUnless { p -> p.id in peerIds } },
                entryCosts = (state.entryCosts - peerIds) + (existing.id to nextCost))
        }
        val position = Position("replay-${state.nextId}", symbol, side, remaining, entry, candle.timeMs,
            stopLoss = stop, takeProfit = target, marginMicros = 0, entryFeeMicros = fee)
        return state.copy(positions = state.positions + position, nextId = checkedAdd(state.nextId, 1),
            entryCosts = state.entryCosts + (position.id to ReplayEntryCost(entry, 0)))
    }

    fun breakEvenPrice(spec: Instrument, position: Position): Long? {
        val stop = position.breakEvenStop(spec) ?: return null
        // A displayed average can round onto a tick while the exact cost still shows a loss there.
        if (stop != position.entryPrice) return stop
        return runCatching {
            if (positionGrossPnl(spec, position, stop) >= 0L) stop
            else checkedAdd(stop, if (position.side == Side.BUY) spec.tickSize else -spec.tickSize).takeIf { it > 0L }
        }.getOrNull()
    }

    fun protect(spec: Instrument, position: Position, current: Long, stop: Long?, target: Long?): ReplayState {
        val active = positions.firstOrNull { it.id == position.id && it.symbol == spec.replayOrderSymbol } ?: error("模拟仓位已平仓")
        require(spec.tickSize > 0)
        require(stop == null || stop > 0 && stop % spec.tickSize == 0L && (if (active.side == Side.BUY) stop < current else stop > current)) { "止损价格无效或方向不正确" }
        require(target == null || target > 0 && target % spec.tickSize == 0L && (if (active.side == Side.BUY) target > current else target < current)) { "止盈价格无效或方向不正确" }
        return copy(positions = positions.map { if (it.id == position.id) it.copy(stopLoss = stop, takeProfit = target) else it })
    }

    fun close(spec: Instrument, position: Position, price: Long, timeMs: Long, reason: String): ReplayState {
        val active = positions.firstOrNull { it.id == position.id && it.symbol == spec.replayOrderSymbol } ?: error("模拟仓位已平仓")
        val gross = positionGrossPnl(spec, active, price)
        val fees = checkedAdd(active.entryFeeMicros, commission(spec, active.lotsHundredths))
        val trade = ReplayTrade(active, price, timeMs, checkedAdd(gross, -fees), reason)
        return copy(positions = positions.filterNot { it.id == active.id }, trades = trades + trade,
            entryCosts = entryCosts - active.id)
    }

    /** OHLC does not reveal the intrabar path: when both exits touch, assume the stop happens first. */
    fun advance(spec: Instrument, next: Candle): ReplayState {
        var state = copy(index = index + 1, lastNotice = null)
        for (p in positions.filter { it.symbol == spec.replayOrderSymbol }) {
            val stopHit = p.stopLoss?.let { if (p.side == Side.BUY) next.low <= it else next.high >= it } == true
            val targetHit = p.takeProfit?.let { if (p.side == Side.BUY) next.high >= it else next.low <= it } == true
            val openStop = p.stopLoss?.let { if (p.side == Side.BUY) next.open <= it else next.open >= it } == true
            val openTarget = p.takeProfit?.let { if (p.side == Side.BUY) next.open >= it else next.open <= it } == true
            if (openStop || (!openTarget && stopHit)) {
                val price = if (p.side == Side.BUY) minOf(next.open, p.stopLoss!!) else maxOf(next.open, p.stopLoss!!)
                state = state.close(spec, p, price, next.timeMs, "止损")
            } else if (openTarget || targetHit) state = state.close(spec, p, p.takeProfit!!, next.timeMs, "止盈")
        }
        // Within a source candle the entry/exit path is unknown. Conservatively assume a touched stop
        // may occur after the entry; only take profit in this candle when the entry happened at its open.
        for (order in pending.filter { it.symbol == spec.replayOrderSymbol }) {
            val hit = when (order.kind) {
                OrderKind.LIMIT -> if (order.side == Side.BUY) next.low <= order.price else next.high >= order.price
                OrderKind.STOP -> if (order.side == Side.BUY) next.high >= order.price else next.low <= order.price
                OrderKind.MARKET -> false
            }
            if (!hit) continue
            val fill = when (order.kind) {
                OrderKind.STOP -> if (order.side == Side.BUY) maxOf(next.open, order.price) else minOf(next.open, order.price)
                else -> order.price
            }
            state = state.copy(pending = state.pending.filterNot { it.id == order.id })
            val beforePositions = state.positions.associateBy { it.id }
            val opened = runCatching { state.open(spec, next.copy(close = fill), order.side, order.quantity, order.stop, order.target) }
            state = opened.getOrElse { state.copy(lastNotice = "挂单触发时保护价无效，已取消该模拟挂单") }
            val newPosition = state.positions.firstOrNull { position ->
                val before = beforePositions[position.id]
                before == null || position.side == before.side && position.lotsHundredths > before.lotsHundredths
            }
            if (newPosition != null) {
                val openedAtBarOpen = when (order.kind) {
                    OrderKind.LIMIT -> if (order.side == Side.BUY) next.open <= order.price else next.open >= order.price
                    OrderKind.STOP -> if (order.side == Side.BUY) next.open >= order.price else next.open <= order.price
                    OrderKind.MARKET -> false
                }
                val hitStop = newPosition.stopLoss?.let { if (newPosition.side == Side.BUY) next.low <= it else next.high >= it } == true
                val hitTarget = newPosition.takeProfit?.let { if (newPosition.side == Side.BUY) next.high >= it else next.low <= it } == true
                if (hitStop) {
                    val stop = newPosition.stopLoss!!
                    val exit = if (!openedAtBarOpen) stop else if (newPosition.side == Side.BUY) minOf(next.open, stop) else maxOf(next.open, stop)
                    state = state.close(spec, newPosition, exit, next.timeMs, "止损")
                } else if (openedAtBarOpen && hitTarget) state = state.close(spec, newPosition, newPosition.takeProfit!!, next.timeMs, "止盈")
            }
        }
        return state
    }
}

internal val Instrument.replayOrderSymbol: String get() = executionSymbol ?: symbol

/** Risk calculations for one candle use its instrument's prices and the rest of the account's latest marks. */
internal fun ReplayState.forInstrument(spec: Instrument): ReplayState {
    val symbol = spec.replayOrderSymbol
    val local = positions.filter { it.symbol == symbol }
    val localPending = pending.filter { it.symbol == symbol }
    if (local.size == positions.size && localPending.size == pending.size) return this
    val ids = local.mapTo(mutableSetOf()) { it.id }
    return copy(positions = local, pending = localPending, entryCosts = entryCosts.filterKeys { it in ids })
}

internal fun ReplayState.replaceInstrument(spec: Instrument, updated: ReplayState): ReplayState {
    val symbol = spec.replayOrderSymbol
    val other = positions.filter { it.symbol != symbol }
    val ids = other.mapTo(mutableSetOf()) { it.id }
    return updated.copy(positions = other + updated.positions, pending = pending.filter { it.symbol != symbol } + updated.pending,
        entryCosts = entryCosts.filterKeys { it in ids } + updated.entryCosts)
}
