package com.unitrading.chart.pine

import com.unitrading.broker.Candle

/**
 * Only explicit ticker.heikinashi feeds use synthetic prices. Keep the source candles intact
 * for nested standard requests, session windows, replay cutoffs and raw volume. Prices stay in
 * broker units as doubles: rounding every intermediate open would accumulate a tick bias.
 */
internal class PineHeikinPrices private constructor(private val opens: PinePlotSamples, private var nextOpen: Double) {
    companion object {
        fun close(raw: Candle): Double = (raw.open.toDouble() + raw.high + raw.low + raw.close) * .25

        fun start(bars: List<Candle>, first: Int, budget: PineWorkBudget, line: Int,
            checkCancelled: () -> Unit): PineHeikinPrices {
            // calc_bars_count limits evaluation, not the definition of the synthetic candle.
            var open = (bars.first().open.toDouble() + bars.first().close) * .5
            for (i in 0 until first) {
                budget.charge(1, line, checkCancelled)
                open = (open + close(bars[i])) * .5
            }
            return PineHeikinPrices(PinePlotSamples(bars.size - first), open)
        }
    }

    fun step(index: Int, raw: Candle) {
        opens.write(index, nextOpen, null)
        nextOpen = (nextOpen + close(raw)) * .5
    }

    fun open(index: Int) = opens[index]
    fun checkpoint(size: Int) = PineHeikinPrices(opens.checkpoint(size), nextOpen)
    fun checkpointBytes() = 128L + ((opens.size + 127) / 128) * 2112L
}
