package com.unitrading.app

import java.math.BigDecimal
import java.math.MathContext
import kotlin.math.abs
import kotlin.math.sign

/** Only the not-yet-submitted portion of this leader cycle contributes to the
 * entry price guard. A reduction consumes the newest pending units first.
 * Preserve the original deadline for any still-outstanding earlier fill. */
internal class CopyGrowth(private val plan: CopyPlan) {
    private data class Part(val cause: CopyTrigger, var quantity: Long)
    private val parts = ArrayDeque<Part>()
    private var notional = BigDecimal.ZERO
    private var volume = 0L
    var trigger: CopyTrigger? = null
        private set

    fun clear() {
        parts.clear()
        trigger = null
        notional = BigDecimal.ZERO
        volume = 0
    }

    fun observe(before: Long, after: Long, event: CopyTrigger) {
        val flipped = before.sign != after.sign
        if (flipped) clear()
        val delta = abs(after) - if (flipped) 0L else abs(before)
        if (delta > 0) {
            parts.addLast(Part(event, delta))
            if (event.seen < (trigger?.seen ?: Long.MAX_VALUE)) trigger = event
            volume += delta
            notional += event.fill.price.toBigDecimal() * delta.toBigDecimal()
            return
        }
        var remainder = -delta
        while (remainder > 0 && parts.isNotEmpty()) {
            val last = parts.last()
            val quantity = minOf(last.quantity, remainder)
            notional -= last.cause.fill.price.toBigDecimal() * quantity.toBigDecimal()
            volume -= quantity
            remainder -= quantity
            last.quantity -= quantity
            if (last.quantity == 0L) parts.removeLast()
        }
        if (parts.isEmpty()) clear()
    }

    private fun scaled() = notional.movePointRight(plan.dest.priceDecimals - plan.source.priceDecimals)

    fun fillIds(): List<String> = parts.map { it.cause.fill.id }

    fun average(): BigDecimal? = if (volume == 0L) null
        else scaled().divide(volume.toBigDecimal(), MathContext.DECIMAL128)

    /** Preserve the last-fill check and compare the exact weighted price too.
     * Avoid rounding sub-tick averages or overflowing integer price * quantity. */
    fun within(quote: Long, ticks: Int): Boolean {
        if (quote <= 0L || volume == 0L) return false
        val price = quote.toBigDecimal()
        val limit = plan.dest.tickSize.toBigDecimal() * ticks.toBigDecimal()
        val latest = plan.price(parts.last().cause.fill.price).toBigDecimal()
        return (price - latest).abs() <= limit &&
            (price * volume.toBigDecimal() - scaled()).abs() <= limit * volume.toBigDecimal()
    }
}
