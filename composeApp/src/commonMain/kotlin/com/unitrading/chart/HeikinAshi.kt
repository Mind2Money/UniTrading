package com.unitrading.chart

import com.unitrading.broker.Candle
import kotlin.math.roundToLong

/** Derived display candles. The original prices remain the source for orders and market quotes. */
internal class HeikinAshiCache {
    private var source: List<Candle> = emptyList()
    private val derived = mutableListOf<Candle>()

    fun update(input: List<Candle>): List<Candle> {
        var unchanged = 0
        val common = minOf(source.size, input.size)
        while (unchanged < common && source[unchanged] == input[unchanged]) unchanged++
        while (derived.size > unchanged) derived.removeAt(derived.lastIndex)
        for (i in unchanged until input.size) derived.add(next(input[i]))
        source = input
        return derived
    }

    /** Compute a display-only successor without advancing the cache. */
    fun next(raw: Candle): Candle {
        val previous = derived.lastOrNull()
        val close = (raw.open / 4.0 + raw.high / 4.0 + raw.low / 4.0 + raw.close / 4.0).roundToLong()
        val open = if (previous == null) (raw.open / 2.0 + raw.close / 2.0).roundToLong()
            else (previous.open / 2.0 + previous.close / 2.0).roundToLong()
        return Candle(raw.timeMs, open, maxOf(raw.high, open, close), minOf(raw.low, open, close), close, raw.volume)
    }
}
