package com.unitrading.chart.pine

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

internal const val PINE_MATRIX_EPSILON = 2.220446049250313e-16

internal fun pineMatrixWork(work: Long, charge: (Int) -> Unit) = charge(work.coerceAtMost(1_000_000).toInt())

internal fun pineMatrixIdentity(size: Int): DoubleArray =
    DoubleArray(size * size).also { values -> for (i in 0 until size) values[i * (size + 1)] = 1.0 }

internal fun pineMatrixPower(values: DoubleArray, size: Int, power: Int, charge: (Int) -> Unit): DoubleArray {
    fun multiply(left: DoubleArray, right: DoubleArray): DoubleArray {
        pineMatrixWork(size.toLong() * size * size, charge)
        val result = DoubleArray(values.size)
        for (row in 0 until size) for (k in 0 until size) {
            val value = left[row * size + k]
            for (column in 0 until size) result[row * size + column] += value * right[k * size + column]
        }
        return result
    }
    var exponent = power
    var base = values
    var result: DoubleArray? = null
    while (exponent > 0) {
        if (exponent and 1 != 0) result = result?.let { multiply(it, base) } ?: base
        exponent = exponent ushr 1
        if (exponent > 0) base = multiply(base, base)
    }
    return result ?: pineMatrixIdentity(size)
}

/** LU factorization with partial pivoting. The row permutation also applies to each right-hand side. */
internal class PineMatrixFactor(private val size: Int, private val values: DoubleArray, charge: (Int) -> Unit) {
    private val permutation = IntArray(size) { it }
    private var sign = 1.0
    private val finite = values.all(Double::isFinite)
    private var singular = false

    init {
        if (finite) {
            for (k in 0 until size) {
                val width = size - k
                pineMatrixWork(width.toLong() * width, charge)
                var pivot = k
                for (row in k + 1 until size) {
                    if (abs(values[row * size + k]) > abs(values[pivot * size + k])) pivot = row
                }
                if (values[pivot * size + k] == 0.0) {
                    singular = true
                    break
                }
                if (pivot != k) {
                    for (column in 0 until size) {
                        val a = k * size + column
                        val b = pivot * size + column
                        val value = values[a]; values[a] = values[b]; values[b] = value
                    }
                    val index = permutation[k]; permutation[k] = permutation[pivot]; permutation[pivot] = index
                    sign = -sign
                }
                val diagonal = values[k * size + k]
                for (row in k + 1 until size) {
                    val entry = row * size + k
                    val multiplier = values[entry] / diagonal
                    values[entry] = multiplier
                    for (column in k + 1 until size) values[row * size + column] -= multiplier * values[k * size + column]
                }
            }
        }
    }

    fun determinant(): Double {
        if (!finite) return Double.NaN
        if (singular) return 0.0
        var product = sign
        for (k in 0 until size) product *= values[k * (size + 1)]
        return product
    }

    fun inverse(args: PineArgs, charge: (Int) -> Unit): DoubleArray {
        if (singular) args.error("奇异矩阵没有逆矩阵")
        if (!finite) return DoubleArray(values.size) { Double.NaN }
        pineMatrixWork(size.toLong() * size * size, charge)
        val result = DoubleArray(values.size)
        val solution = DoubleArray(size)
        for (column in 0 until size) {
            for (row in 0 until size) {
                var value = if (permutation[row] == column) 1.0 else 0.0
                for (k in 0 until row) value -= values[row * size + k] * solution[k]
                solution[row] = value
            }
            for (row in size - 1 downTo 0) {
                var value = solution[row]
                for (k in row + 1 until size) value -= values[row * size + k] * solution[k]
                solution[row] = value / values[row * (size + 1)]
                result[row * size + column] = solution[row]
            }
        }
        return result
    }
}

/** One-sided Jacobi SVD works on the matrix itself, avoiding the squared condition number of AᵀA. */
internal class PineMatrixSvd(
    values: DoubleArray, private val rows: Int, private val columns: Int, vectors: Boolean,
    private val args: PineArgs, charge: (Int) -> Unit,
) {
    private val transposed = rows < columns
    private val height = maxOf(rows, columns)
    private val width = minOf(rows, columns)
    private val finite = values.all(Double::isFinite)
    private val scale = if (finite) values.maxOfOrNull(::abs) ?: 0.0 else 0.0
    private val tall = DoubleArray(values.size) { index ->
        if (scale == 0.0) 0.0
        else if (transposed) values[(index % width) * columns + index / width] / scale
        else values[index] / scale
    }
    private val rotation = if (vectors) pineMatrixIdentity(width) else null
    private val squaredValues = DoubleArray(width)
    private val cutoff: Double

    init {
        if (scale > 0.0) orthogonalize(charge)
        for (column in 0 until width) {
            for (row in 0 until height) {
                val value = tall[row * width + column]
                squaredValues[column] += value * value
            }
        }
        val tolerance = height * PINE_MATRIX_EPSILON
        cutoff = (squaredValues.maxOrNull() ?: 0.0) * tolerance * tolerance
    }

    private fun orthogonalize(charge: (Int) -> Unit) {
        repeat(64) {
            var changed = false
            for (p in 0 until width) for (q in p + 1 until width) {
                charge(height)
                var pp = 0.0; var qq = 0.0; var pq = 0.0
                for (row in 0 until height) {
                    val left = tall[row * width + p]; val right = tall[row * width + q]
                    pp += left * left; qq += right * right; pq += left * right
                }
                if (abs(pq) <= 8 * PINE_MATRIX_EPSILON * sqrt(pp) * sqrt(qq)) continue
                val zeta = (qq - pp) / (2 * pq)
                val tangent = (if (zeta < 0) -1.0 else 1.0) / (abs(zeta) + hypot(1.0, zeta))
                val cosine = 1 / hypot(1.0, tangent)
                val sine = tangent * cosine
                charge(height + if (rotation == null) 0 else width)
                rotate(tall, height, p, q, cosine, sine)
                rotation?.let { rotate(it, width, p, q, cosine, sine) }
                changed = true
            }
            if (!changed) return
        }
        args.error("矩阵奇异值分解未收敛")
    }

    private fun rotate(data: DoubleArray, rowCount: Int, p: Int, q: Int, cosine: Double, sine: Double) {
        for (row in 0 until rowCount) {
            val left = row * width + p; val right = row * width + q
            val x = data[left]; val y = data[right]
            data[left] = cosine * x - sine * y
            data[right] = sine * x + cosine * y
        }
    }

    fun rank(): Double = if (finite) squaredValues.count { it > cutoff }.toDouble() else Double.NaN

    fun pseudoinverse(charge: (Int) -> Unit): DoubleArray {
        if (!finite) return DoubleArray(rows * columns) { Double.NaN }
        val right = requireNotNull(rotation)
        pineMatrixWork(rows.toLong() * columns * width, charge)
        return DoubleArray(rows * columns) { index ->
            val row = index / rows
            val column = index % rows
            val v = if (transposed) column else row
            val u = if (transposed) row else column
            var result = 0.0
            for (k in 0 until width) if (squaredValues[k] > cutoff) {
                result += right[v * width + k] * tall[u * width + k] / squaredValues[k]
            }
            if (scale == 0.0) 0.0 else result / scale
        }
    }
}
