package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sqrt

internal fun taReferenceCandles(count: Int): List<Candle> {
    val oscillation = intArrayOf(0, -120, 60, 205, -20, -145, 110, 175, 36, -115, -83)
    return List(count) { i ->
        val close = 10_000L + 4 * i + oscillation[i % oscillation.size]
        val open = close + (i % 6 - 3) * 27L
        val high = maxOf(close, open) + 31 + i % 9
        val low = minOf(close, open) - 21 - i % 8
        val volume = when {
            i % 13 == 9 -> null
            i % 11 == 5 -> 0L
            else -> 250L + 15 * (i % 13)
        }
        // Cross UTC midnight during the fixture to exercise the session VWAP reset.
        Candle(1_728_000_000_000L - 7_200_000L + i * 300_000L, open, high, low, close, volume)
    }
}

/** Direct window scans and reference equations, independent of the interpreter's rolling state. */
internal class PineTaReference(private val candles: List<Candle>, includeMissing: Boolean = true) {
    private val count = candles.size
    private val open = series { candles[it].open / 100.0 }
    private val close = series { candles[it].close / 100.0 }
    private val high = series { candles[it].high / 100.0 }
    private val low = series { candles[it].low / 100.0 }
    private val volume = series { candles[it].volume?.toDouble() ?: Double.NaN }
    private val x = series { if (includeMissing && it % 13 in 4..5) Double.NaN else close[it] }
    private val y = series { if (includeMissing && it % 17 == 7) Double.NaN else open[it] }
    private val integers = series { if (includeMissing && it % 13 == 4) Double.NaN else (it % 7 - 3).toDouble() }
    private val typicalPrice = series { (high[it] + low[it] + close[it]) / 3 }
    private val strictRange = series {
        if (it == 0) Double.NaN else maxOf(high[it] - low[it], abs(high[it] - close[it - 1]), abs(low[it] - close[it - 1]))
    }
    private val trueRange = series { if (it == 0) high[it] - low[it] else strictRange[it] }
    private fun length(i: Int) = if (i % 2 == 0) 5 else 7
    private fun flag(i: Int) = i % 4 == 2
    private fun anchor(i: Int) = i % 9 == 2
    private fun series(math: (Int) -> Double) = DoubleArray(count, math)
    private fun truth(value: Boolean) = if (value) 1.0 else 0.0
    private fun DoubleArray.at(index: Int) = getOrElse(index) { Double.NaN }
    private fun finite(value: Double) = if (value.isFinite()) value else Double.NaN

    fun expected(api: String): List<DoubleArray> = when (api) {
        "ta.alma()" -> listOf(
            series { alma(it, length(it), false) },
            series { alma(it, 6, true) },
        )
        "ta.atr()" -> listOf(smooth(trueRange, 5, true))
        "ta.barssince()" -> listOf(series { i -> (i downTo 0).firstOrNull(::flag)?.let { (i - it).toDouble() } ?: Double.NaN })
        "ta.bb()" -> bands(rolling(x, ::length) { it.average() }, deviation(x, ::length) { true }, 1.5)
        "ta.bbw()" -> listOf(width(bands(rolling(x, ::length) { it.average() }, deviation(x, ::length) { true }, 1.5))
            .map { 100 * it }.toDoubleArray())
        "ta.cci()" -> listOf(series { i ->
            val data = strict(x, i, length(i))
            val mean = data.average()
            finite((x[i] - mean) / (0.015 * data.map { abs(it - mean) }.average()))
        })
        "ta.change()" -> listOf(
            series { x[it] - x.at(it - 1) },
            series { if (it < 2) Double.NaN else 2.0 },
            series { truth(flag(it) != (it > 0 && flag(it - 1))) },
        )
        "ta.cmo()" -> listOf(momentum())
        "ta.cog()" -> listOf(series { i ->
            val data = strict(x, i, length(i))
            finite(-data.reversed().mapIndexed { index, value -> (index + 1) * value }.sum() / data.sum())
        })
        "ta.correlation()" -> listOf(series(::correlation))
        "ta.cross()" -> listOf(series { i -> truth(cross(i, true, true) || cross(i, false, true)) })
        "ta.crossover()" -> listOf(series { i -> truth(cross(i, true)) })
        "ta.crossunder()" -> listOf(series { i -> truth(cross(i, false)) })
        "ta.cum()" -> listOf(cumulative(x))
        "ta.dev()" -> listOf(series { i ->
            val data = strict(x, i, length(i))
            data.map { abs(it - data.average()) }.average()
        })
        "ta.dmi()" -> dmi()
        "ta.ema()" -> listOf(smooth(x, 5))
        "ta.falling()" -> listOf(runs(rising = false))
        "ta.highest()", "ta.highestbars()", "ta.lowest()", "ta.lowestbars()" -> {
            val highest = "highest" in api
            val offsets = "bars" in api
            listOf(
                series { extreme(x, it, length(it), highest, offsets) },
                series { extreme(if (highest) high else low, it, 5, highest, offsets) },
            )
        }
        "ta.hma()" -> {
            val short = wma(x) { 4 }
            val long = wma(x) { 9 }
            listOf(wma(series { 2 * short[it] - long[it] }) { 3 })
        }
        "ta.kc()" -> {
            val mid = smooth(x, 5)
            bands(mid, smooth(strictRange, 5), 1.5) + bands(mid, smooth(series { high[it] - low[it] }, 5), 1.5).drop(1)
        }
        "ta.kcw()" -> {
            val mid = smooth(x, 5)
            listOf(width(bands(mid, smooth(series { high[it] - low[it] }, 5), 1.5)),
                width(bands(mid, smooth(strictRange, 5), 1.5)))
        }
        "ta.linreg()" -> listOf(series { i -> regression(i, length(i)) })
        "ta.macd()" -> {
            val short = smooth(x, 3)
            val long = smooth(x, 7)
            val macd = series { short[it] - long[it] }
            val signal = smooth(macd, 4)
            listOf(macd, signal, series { macd[it] - signal[it] })
        }
        "ta.max()" -> listOf(series { i -> x.take(i + 1).filter { it.isFinite() }.maxOrNull() ?: Double.NaN })
        "ta.median()" -> listOf(rolling(x, { 4 }, ::median), rolling(integers, { 4 }, ::median))
        "ta.mfi()" -> listOf(mfi())
        "ta.min()" -> listOf(series { i -> x.take(i + 1).filter { it.isFinite() }.minOrNull() ?: Double.NaN })
        "ta.mode()" -> listOf(rolling(x, ::length, ::mode), rolling(integers, { 6 }, ::mode))
        "ta.mom()" -> listOf(series { x[it] - x.at(it - length(it)) })
        "ta.percentile_linear_interpolation()" -> listOf(series { i ->
            val data = if (i + 1 < length(i)) emptyList() else x.slice(i - length(i) + 1..i).sorted()
            if (data.isEmpty()) Double.NaN else {
                val rank = (data.size * 0.37 - 0.5).coerceIn(0.0, (data.size - 1).toDouble())
                val lower = floor(rank).toInt()
                val upper = ceil(rank).toInt()
                data[lower] * (1 - rank + lower) + data[upper] * (rank - lower)
            }
        })
        "ta.percentile_nearest_rank()" -> listOf(series { i ->
            val n = length(i)
            if (i + 1 < n) Double.NaN else x.slice(i - n + 1..i).sorted()[ceil(0.37 * n).toInt() - 1]
        })
        "ta.percentrank()" -> listOf(series { i ->
            val n = length(i)
            if (i < n) Double.NaN else 100.0 * x.slice(i - n until i).count { it <= x[i] } / n
        })
        "ta.pivot_point_levels()" -> pivotLevels()
        "ta.pivothigh()" -> listOf(series { pivot(x, it, true) }, series { pivot(high, it, true) })
        "ta.pivotlow()" -> listOf(series { pivot(x, it, false) }, series { pivot(low, it, false) })
        "ta.range()" -> listOf(rolling(x, ::length, ::range), rolling(integers, { 4 }, ::range))
        "ta.rci()" -> listOf(series { i ->
            val data = valid(x, i, 5)
            val ranks = data.map { value -> data.count { it < value } + 0.5 * (data.count { it == value } - 1) }
            if (i < 5 || ranks.isEmpty()) Double.NaN else 100 * pearson(ranks, data.indices.map { it.toDouble() })
        })
        "ta.rising()" -> listOf(runs(rising = true))
        "ta.rma()" -> listOf(smooth(x, 5, true))
        "ta.roc()" -> listOf(series { finite(100 * (x[it] - x.at(it - length(it))) / x.at(it - length(it))) })
        "ta.rsi()" -> {
            val change = differences(x)
            val up = smooth(series { maxOf(change[it], 0.0) }, 5, true)
            val down = smooth(series { maxOf(-change[it], 0.0) }, 5, true)
            listOf(series { if (up[it].isNaN()) Double.NaN else if (down[it] == 0.0) 100.0 else 100 - 100 / (1 + up[it] / down[it]) })
        }
        "ta.sar()" -> listOf(sar())
        "ta.sma()" -> listOf(rolling(x, ::length) { it.average() })
        "ta.stdev()" -> listOf(deviation(x, ::length) { true }, deviation(x, ::length) { false })
        "ta.stoch()" -> listOf(series { i -> (i downTo 0).asSequence().map { stoch(x[it], it) }
            .firstOrNull { it.isFinite() } ?: Double.NaN })
        "ta.supertrend()" -> supertrend()
        "ta.swma()" -> listOf(series { i -> (x.at(i - 3) + 2 * x.at(i - 2) + 2 * x.at(i - 1) + x[i]) / 6 })
        "ta.tr()" -> listOf(strictRange, trueRange)
        "ta.tsi()" -> {
            val change = differences(x)
            val top = smooth(smooth(change, 5), 3)
            val bottom = smooth(smooth(series { abs(change[it]) }, 5), 3)
            listOf(series { finite(top[it] / bottom[it]) })
        }
        "ta.valuewhen()" -> listOf(
            series { i -> event(i, 1)?.let { x[it] } ?: Double.NaN },
            series { i -> event(i, 0)?.toDouble() ?: Double.NaN },
            series { i -> truth(event(i, 1)?.let { it % 8 == 2 } == true) },
            series { i -> event(i, 1)?.let { (it % 255).toDouble() } ?: 0.0 },
        )
        "ta.variance()" -> listOf(
            series { i -> variance(valid(x, i, length(i)), true) },
            series { i -> variance(valid(x, i, length(i)), i % 3 != 0) },
        )
        "ta.vwap()" -> {
            val anchored = vwap(x, true)
            listOf(vwap(x, false).first(), anchored.first()) + anchored
        }
        "ta.vwma()" -> {
            val product = rolling(series { x[it] * volume[it] }, ::length) { it.average() }
            val average = rolling(volume, ::length) { it.average() }
            listOf(series { finite(product[it] / average[it]) })
        }
        "ta.wma()" -> listOf(wma(x, ::length))
        "ta.wpr()" -> listOf(series { stoch(close[it], it) - 100 })
        "ta.accdist" -> listOf(cumulative(series {
            if (!volume[it].isFinite() || high[it] == low[it]) 0.0 else (2 * close[it] - high[it] - low[it]) / (high[it] - low[it]) * volume[it]
        }))
        "ta.iii" -> listOf(series { finite((2 * close[it] - high[it] - low[it]) / (high[it] - low[it]) * volume[it]) })
        "ta.nvi" -> listOf(volumeIndex(false))
        "ta.obv" -> listOf(cumulative(series { sign(close[it] - close.at(it - 1)) * volume[it] }))
        "ta.pvi" -> listOf(volumeIndex(true))
        "ta.pvt" -> listOf(cumulative(series { finite((close[it] - close.at(it - 1)) / close.at(it - 1) * volume[it]) }))
        "ta.tr" -> listOf(strictRange)
        "ta.vwap" -> listOf(vwap(typicalPrice, false).first())
        "ta.wad" -> listOf(cumulative(series { i ->
            val previous = close.at(i - 1)
            when {
                close[i] > previous -> close[i] - minOf(low[i], previous)
                close[i] < previous -> close[i] - maxOf(high[i], previous)
                else -> 0.0
            }
        }))
        "ta.wvad" -> listOf(series { finite((close[it] - open[it]) / (high[it] - low[it]) * volume[it]) })
        else -> error("Missing reference for $api")
    }

    private fun valid(values: DoubleArray, index: Int, length: Int): List<Double> {
        val recent = values.take(index + 1).filter { it.isFinite() }.takeLast(length)
        return if (recent.size == length) recent else emptyList()
    }

    private fun strict(values: DoubleArray, index: Int, length: Int): List<Double> {
        if (index + 1 < length) return emptyList()
        return values.slice(index - length + 1..index).takeIf { list -> list.all { it.isFinite() } }.orEmpty()
    }

    private fun rolling(values: DoubleArray, period: (Int) -> Int, math: (List<Double>) -> Double) = series { i ->
        val data = valid(values, i, period(i))
        if (data.isEmpty()) Double.NaN else math(data)
    }

    private fun smooth(values: DoubleArray, length: Int, wilder: Boolean = false): DoubleArray {
        var previous = Double.NaN
        val weight = if (wilder) 1.0 / length else 2.0 / (length + 1)
        return series { i ->
            if (previous.isNaN()) {
                previous = valid(values, i, length).average()
            } else if (values[i].isFinite()) {
                previous += weight * (values[i] - previous)
            }
            if (values[i].isFinite()) previous else Double.NaN
        }
    }

    private fun weighted(data: List<Double>): Double =
        data.mapIndexed { index, price -> price * (index + 1) }.sum() / (data.size * (data.size + 1) / 2.0)

    private fun wma(values: DoubleArray, period: (Int) -> Int): DoubleArray {
        val filled = series { i -> (i downTo 0).firstOrNull { values[it].isFinite() }?.let { values[it] } ?: Double.NaN }
        return series { i ->
            val n = period(i)
            if (!values[i].isFinite() || valid(values, i, n).isEmpty()) Double.NaN
            else weighted(filled.slice(i - n + 1..i))
        }
    }

    private fun variance(data: List<Double>, biased: Boolean): Double {
        if (data.isEmpty() || !biased && data.size == 1) return Double.NaN
        val mean = data.average()
        return finite(data.sumOf { (it - mean).pow(2) } / if (biased) data.size else data.size - 1)
    }

    private fun deviation(values: DoubleArray, period: (Int) -> Int, biased: (Int) -> Boolean) =
        series { i -> sqrt(variance(valid(values, i, period(i)), biased(i))) }

    private fun range(values: List<Double>) = values.max() - values.min()

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        return (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
    }

    private fun mode(values: List<Double>): Double {
        val counts = values.groupingBy { it }.eachCount()
        val count = counts.values.max()
        return counts.keys.filter { counts[it] == count }.min()
    }

    private fun pearson(a: List<Double>, b: List<Double>): Double {
        val centerA = a.average()
        val centerB = b.average()
        val numerator = a.indices.sumOf { (a[it] - centerA) * (b[it] - centerB) }
        return finite(numerator / sqrt(a.sumOf { (it - centerA).pow(2) } * b.sumOf { (it - centerB).pow(2) }))
    }

    private fun correlation(i: Int): Double {
        val n = length(i)
        val a = valid(x, i, n)
        val b = valid(y, i, n)
        val product = (0..i).map { x[it] * y[it] }.filter { it.isFinite() }.takeLast(n)
        return if (product.size < n) Double.NaN else
            finite((product.average() - a.average() * b.average()) / sqrt(variance(a, true) * variance(b, true)))
    }

    private fun alma(i: Int, length: Int, floorCenter: Boolean): Double {
        val data = strict(x, i, length)
        if (data.isEmpty()) return Double.NaN
        val midpoint = 0.73 * (length - 1)
        val center = if (floorCenter) floor(midpoint) else midpoint
        val weights = data.indices.map { exp(-(it - center).pow(2) / (2 * (length / 4.0).pow(2))) }
        return data.zip(weights).sumOf { (price, weight) -> price * weight } / weights.sum()
    }

    private fun differences(values: DoubleArray): DoubleArray = series { i -> values[i] - values.at(i - 1) }

    private fun momentum(): DoubleArray {
        val changes = differences(x)
        val gains = series { if (changes[it] >= 0) changes[it] else 0.0 }
        val losses = series { if (changes[it] >= 0) 0.0 else -changes[it] }
        return series { i ->
            val up = valid(gains, i, length(i)).average()
            val down = valid(losses, i, length(i)).average()
            finite(100 * (up - down) / (up + down))
        }
    }

    private fun runs(rising: Boolean): DoubleArray {
        val changes = differences(x)
        return series { i ->
            val recent = valid(changes, i, length(i))
            truth(x[i].isFinite() && recent.isNotEmpty() && recent.all { if (rising) it > 0 else it < 0 })
        }
    }

    private fun cross(i: Int, upward: Boolean, strict: Boolean = false): Boolean {
        val last = (i - 1 downTo 0).firstOrNull { x[it].isFinite() && y[it].isFinite() && (!strict || x[it] != y[it]) } ?: return false
        return if (upward) x[i] > y[i] && x[last] <= y[last] else x[i] < y[i] && x[last] >= y[last]
    }

    private fun cumulative(input: DoubleArray): DoubleArray {
        var total = 0.0
        return series {
            if (input[it].isNaN()) Double.NaN else {
                total += input[it]
                total
            }
        }
    }

    private fun bands(middle: DoubleArray, deviation: DoubleArray, scale: Double): List<DoubleArray> =
        listOf(middle, series { middle[it] + scale * deviation[it] }, series { middle[it] - scale * deviation[it] })

    private fun width(bands: List<DoubleArray>) = series { i -> finite((bands[1][i] - bands[2][i]) / bands[0][i]) }

    private fun extreme(values: DoubleArray, i: Int, length: Int, highest: Boolean, offsets: Boolean): Double {
        if (i + 1 < length) return Double.NaN
        val candidates = (i downTo 0).filter { values[it].isFinite() }.take(length)
        val index = if (highest) candidates.maxByOrNull { values[it] } else candidates.minByOrNull { values[it] }
        return index?.let { if (offsets) (it - i).toDouble() else values[it] } ?: Double.NaN
    }

    private fun regression(i: Int, length: Int): Double {
        val data = strict(x, i, length)
        if (data.isEmpty()) return Double.NaN
        val meanY = data.average()
        val meanX = (data.size - 1) / 2.0
        val slope = data.indices.sumOf { (it - meanX) * (data[it] - meanY) } / data.indices.sumOf { (it - meanX).pow(2) }
        return meanY + slope * (meanX - 2)
    }

    private fun mfi(): DoubleArray {
        val up = rolling(series { if (x[it] <= x.at(it - 1)) 0.0 else x[it] * volume[it] }, ::length) { it.sum() }
        val down = rolling(series { if (x[it] >= x.at(it - 1)) 0.0 else x[it] * volume[it] }, ::length) { it.sum() }
        return series { if (up[it].isFinite() && down[it] == 0.0) 100.0 else 100 - 100 / (1 + up[it] / down[it]) }
    }

    private fun dmi(): List<DoubleArray> {
        val rise = series { high[it] - high.at(it - 1) }
        val fall = series { low.at(it - 1) - low[it] }
        val tr = smooth(strictRange, 5, true)
        fun index(a: DoubleArray, b: DoubleArray): DoubleArray {
            val moved = smooth(series { i -> if (a[i].isNaN()) Double.NaN else if (a[i] > maxOf(0.0, b[i])) a[i] else 0.0 }, 5, true)
            return series { finite(100 * moved[it] / tr[it]) }
        }
        val plus = index(rise, fall)
        val minus = index(fall, rise)
        val distance = series { i ->
            val sum = plus[i] + minus[i]
            if (sum == 0.0) 0.0 else 100 * abs(plus[i] - minus[i]) / sum
        }
        return listOf(plus, minus, smooth(distance, 4, true))
    }

    private fun pivot(values: DoubleArray, i: Int, highest: Boolean): Double {
        val offset = extreme(values, i, 5, highest, offsets = true)
        return if (offset == -2.0) values[i - 2] else Double.NaN
    }

    private fun pivotLevels(): List<DoubleArray> {
        val rows = List(count) { i ->
            val next = (i downTo 0).firstOrNull(::anchor) ?: return@List List(11) { Double.NaN }
            val start = (next - 1 downTo 0).firstOrNull(::anchor) ?: 0
            val h = high.slice(start until next).max()
            val l = low.slice(start until next).min()
            val p = (h + l + close[next - 1]) / 3
            listOf(p, 2 * p - l, 2 * p - h, p + h - l, p - h + l,
                2 * (p - l) + h, 2 * (p - h) + l, 3 * (p - l) + h, 3 * (p - h) + l,
                4 * (p - l) + h, 4 * (p - h) + l)
        }
        return List(11) { col -> series { rows[it][col] } }
    }

    private fun stoch(value: Double, i: Int): Double {
        val period = length(i)
        if (i + 1 < period) return Double.NaN
        val highValue = high.slice(i - period + 1..i).max()
        val lowValue = low.slice(i - period + 1..i).min()
        return finite(100 * (value - lowValue) / (highValue - lowValue))
    }

    private fun sar(): DoubleArray {
        val stops = DoubleArray(count) { Double.NaN }
        if (count < 2) return stops
        var rising = close[1] > close[0]
        var peak = if (rising) high[1] else low[1]
        var stop = if (rising) low[0] else high[0]
        var rate = 0.02
        for (i in 1 until count) {
            stop += (peak - stop) * rate
            if (rising && stop > low[i] || !rising && stop < high[i]) {
                stop = if (rising) maxOf(peak, high[i]) else minOf(peak, low[i])
                rising = !rising
                peak = if (rising) high[i] else low[i]
                rate = 0.02
            } else if (if (rising) high[i] > peak else low[i] < peak) {
                peak = if (rising) high[i] else low[i]
                rate = minOf(rate + 0.02, 0.2)
            }
            for (j in maxOf(0, i - 2) until i) stop = if (rising) minOf(stop, low[j]) else maxOf(stop, high[j])
            stops[i] = stop
        }
        return stops
    }

    private fun supertrend(): List<DoubleArray> {
        val atr = smooth(trueRange, 5, true)
        val upper = DoubleArray(count) { Double.NaN }
        val lower = DoubleArray(count) { Double.NaN }
        val trend = DoubleArray(count) { Double.NaN }
        if (count > 0) trend[0] = 0.0
        val direction = DoubleArray(count) { 1.0 }
        for (i in atr.indices) {
            if (atr[i].isNaN()) continue
            val center = (high[i] + low[i]) / 2
            val up = center + 2 * atr[i]
            val down = center - 2 * atr[i]
            val lastUp = upper.at(i - 1).takeIf { it.isFinite() } ?: 0.0
            val lastDown = lower.at(i - 1).takeIf { it.isFinite() } ?: 0.0
            upper[i] = if (up < lastUp || close.at(i - 1) > lastUp) up else lastUp
            lower[i] = if (down > lastDown || close.at(i - 1) < lastDown) down else lastDown
            direction[i] = when {
                atr.at(i - 1).isNaN() -> 1.0
                trend[i - 1] == lastUp -> if (close[i] > upper[i]) -1.0 else 1.0
                else -> if (close[i] < lower[i]) 1.0 else -1.0
            }
            trend[i] = if (direction[i] > 0) upper[i] else lower[i]
        }
        return listOf(trend, direction)
    }

    private fun event(i: Int, occurrence: Int) = (i downTo 0).filter(::flag).getOrNull(occurrence)

    private fun vwap(values: DoubleArray, anchored: Boolean): List<DoubleArray> {
        val rows = List(count) { i ->
            val start = if (anchored) (i downTo 0).firstOrNull(::anchor) else
                (0..i).first { candles[it].timeMs / 86_400_000 == candles[i].timeMs / 86_400_000 }
            val data = if (start == null || (start..i).any { !values[it].isFinite() }) emptyList() else
                (start..i).filter { volume[it].isFinite() && volume[it] > 0 }
            val weight = data.sumOf { volume[it] }
            val mean = data.sumOf { values[it] * volume[it] } / weight
            val halfWidth = 1.5 * sqrt(data.sumOf { volume[it] * (values[it] - mean).pow(2) } / weight)
            listOf(mean, mean + halfWidth, mean - halfWidth)
        }
        return List(3) { col -> series { rows[it][col] } }
    }

    private fun volumeIndex(positive: Boolean): DoubleArray {
        var value = 1.0
        return series { i ->
            val previous = volume.at(i - 1).takeIf { it.isFinite() } ?: 0.0
            if (value == 0.0) value = 1.0
            val changed = if (positive) volume[i] > previous else volume[i] < previous
            if (i > 0 && changed && close[i - 1] != 0.0 && close[i] != 0.0) value *= close[i] / close[i - 1]
            value
        }
    }
}
