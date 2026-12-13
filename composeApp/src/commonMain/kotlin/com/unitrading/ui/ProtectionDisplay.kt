package com.unitrading.ui

import androidx.compose.runtime.Composable
import com.unitrading.app.FloatingUnit
import com.unitrading.broker.Instrument
import com.unitrading.broker.Side
import com.unitrading.chart.tickDistance
import com.unitrading.chart.ticksText

/** Use the entry side even when the broker stores a bracket as an opposite-side order. */
internal class ProtectionDisplay(
    private val instrument: Instrument,
    private val side: Side,
    private val entry: Long?,
    val ticks: Boolean,
) {
    fun distance(exit: Long?) = tickDistance(instrument, side, entry, exit)

    /** Keep executable prices visible on reviews, lists and confirmation dialogs. */
    fun price(exit: Long?, empty: String = "—"): String {
        if (exit == null) return empty
        val price = instrument.formatPrice(exit)
        if (!ticks) return price
        val distance = distance(exit) ?: return price
        return "$price (${ticksText(distance)})"
    }

    @Composable
    fun Estimates(stop: Long?, target: Long?, moneyStop: String, moneyTarget: String) {
        val net = instrument.estimatesIncludeFees
        fun value(exit: Long?, money: String) = when {
            !ticks -> money
            exit == null -> "未设置"
            else -> ticksText(distance(exit))
        }
        EstimateRow(if (ticks) "止损 SL" else if (net) "止损净盈亏" else "止损毛盈亏", value(stop, moneyStop))
        EstimateRow(if (ticks) "止盈 TP" else if (net) "止盈净盈亏" else "止盈毛盈亏", value(target, moneyTarget))
    }
}

@Composable
internal fun protectionDisplay(instrument: Instrument, side: Side, entry: Long?) =
    ProtectionDisplay(instrument, side, entry, LocalFloatingUnit.current == FloatingUnit.TICKS)
