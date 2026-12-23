package com.unitrading.ui

import com.unitrading.app.*
import com.unitrading.broker.*

internal data class ReplayTicket(
    val order: OrderRequest?, val chart: OrderRequest?, val capacity: QuantityCapacityState, val error: String?,
)

/** Use the main ticket's integer pricing and sizing rules with the replay ledger alone. */
internal fun replayTicket(
    spec: Instrument, quote: Quote?, draft: OrderDraft, terms: TicketTerms, snapshot: AccountSnapshot,
): ReplayTicket {
    val settings = terms.brackets(AccountBrackets(), spec)
    val risk = terms.risk != null
    val reducible = if (risk) spec.executionSymbol?.let { symbolExposure(snapshot, it).closable(draft.side) }
        ?.takeIf { it > 0 } else null
    val sizing = risk && reducible == null
    val input = draft.copy(
        stopLossEnabled = reducible == null && terms.sl == TicketUnit.PRICE && (sizing || draft.stopLossEnabled && draft.stopLoss.isNotBlank()),
        takeProfitEnabled = reducible == null && terms.tp == TicketUnit.PRICE && draft.takeProfitEnabled,
    )
    val priced = runCatching {
        if (sizing && terms.sl == TicketUnit.PRICE) require((spec.parsePrice(input.stopLoss) ?: 0) > 0) { "请输入有效止损价 SL" }
        val base = input.request(spec, if (sizing) spec.minLotsHundredths else null) ?: return@runCatching null
        if (reducible != null) require(base.lotsHundredths in 1..reducible) { "减仓数量不能超过持仓数量" }
        if (terms.active) terms.price(base, spec, spec.currency, quote, AccountRiskRule(), snapshot, false, null) else base
    }
    val order = priced.getOrNull()
    val capacity = QuantityCapacityState(spec.maxLotsHundredths, reducible = reducible,
        sizedUnder = order?.takeIf { sizing }?.let { settings.sizingLimit(it, spec, quote) })
    // An incomplete risk draft can still be dragged to a stop. It is never a submittable order.
    val chart = order ?: if (sizing) input.copy(
        stopLossEnabled = input.stopLossEnabled && spec.parsePrice(input.stopLoss) != null,
        takeProfitEnabled = input.takeProfitEnabled && spec.parsePrice(input.takeProfit) != null,
    ).request(spec, 0L) else null
    return ReplayTicket(order, chart, capacity, priced.exceptionOrNull()?.message)
}
