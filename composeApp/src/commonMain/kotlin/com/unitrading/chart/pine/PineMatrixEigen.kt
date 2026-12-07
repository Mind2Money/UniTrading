package com.unitrading.chart.pine

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

private data class Complex(val real: Double, val imag: Double = 0.0) {
    val magnitude: Double get() = hypot(real, imag)
    operator fun plus(other: Complex) = Complex(real + other.real, imag + other.imag)
    operator fun minus(other: Complex) = Complex(real - other.real, imag - other.imag)
    operator fun times(other: Complex) = Complex(real * other.real - imag * other.imag, real * other.imag + imag * other.real)
    operator fun times(factor: Double) = Complex(real * factor, imag * factor)
    operator fun div(other: Complex): Complex {
        val scale = other.magnitude
        val a = other.real / scale
        val b = other.imag / scale
        return Complex((real * a + imag * b) / scale, (imag * a - real * b) / scale)
    }
    fun conjugate() = Complex(real, -imag)
    fun sqrt(): Complex {
        if (magnitude == 0.0) return this
        val root = sqrt((magnitude + abs(real)) * 0.5)
        return if (real >= 0.0) Complex(root, imag / (2 * root))
        else Complex(abs(imag) / (2 * root), if (imag < 0.0) -root else root)
    }

    companion object { val ZERO = Complex(0.0) }
}

/** Givens similarity on interleaved rows/columns of the Schur form and their accumulated basis. */
private class EigenRotation(a: Complex, b: Complex) {
    private val norm = hypot(a.magnitude, b.magnitude)
    val c = if (norm == 0.0) 1.0 else a.magnitude / norm
    val s = if (norm == 0.0) Complex.ZERO else {
        val phase = if (a.magnitude == 0.0) Complex(1.0) else a * (1 / a.magnitude)
        phase * (b.conjugate() * (1 / norm))
    }
}

private class ComplexMatrix(val size: Int, val real: DoubleArray, val imag: DoubleArray = DoubleArray(real.size)) {
    operator fun get(row: Int, column: Int): Complex {
        val index = row * size + column
        return Complex(real[index], imag[index])
    }
    fun clear(row: Int, column: Int) {
        val index = row * size + column
        real[index] = 0.0
        imag[index] = 0.0
    }

    fun left(row: Int, fromColumn: Int, rotation: EigenRotation) {
        val c = rotation.c; val sr = rotation.s.real; val si = rotation.s.imag
        for (column in fromColumn until size) {
            val a = row * size + column; val b = a + size
            val ar = real[a]; val ai = imag[a]; val br = real[b]; val bi = imag[b]
            real[a] = c * ar + sr * br - si * bi
            imag[a] = c * ai + sr * bi + si * br
            real[b] = c * br - sr * ar - si * ai
            imag[b] = c * bi - sr * ai + si * ar
        }
    }

    fun right(column: Int, throughRow: Int, rotation: EigenRotation) {
        val c = rotation.c; val sr = rotation.s.real; val si = rotation.s.imag
        for (row in 0..throughRow) {
            val a = row * size + column; val b = a + 1
            val ar = real[a]; val ai = imag[a]; val br = real[b]; val bi = imag[b]
            real[a] = c * ar + sr * br + si * bi
            imag[a] = c * ai + sr * bi - si * br
            real[b] = c * br - sr * ar + si * ai
            imag[b] = c * bi - sr * ai - si * ar
        }
    }
}

/** Hessenberg reduction followed by implicit shifted QR. Complex conjugates share a real vector pair. */
internal class PineMatrixEigen(
    values: DoubleArray, private val size: Int, private val args: PineArgs, private val charge: (Int) -> Unit,
    vectors: Boolean,
) {
    private val finite = values.all(Double::isFinite)
    private val scale = if (finite) (values.maxOfOrNull(::abs) ?: 0.0).takeIf { it > 0.0 } ?: 1.0 else 1.0
    private val h = ComplexMatrix(size, values)
    private val basis = if (vectors) ComplexMatrix(size, pineMatrixIdentity(size)) else null
    private val tolerance = PINE_MATRIX_EPSILON * maxOf(8, size * 2)
    private data class Root(val index: Int, val value: Complex, val paired: Boolean)
    private val roots: List<Root>

    init {
        if (finite) {
            for (i in values.indices) values[i] /= scale
            reduceToHessenberg()
            schur()
        }
        roots = if (finite) schurRoots() else emptyList()
    }

    private fun reduceToHessenberg() {
        for (column in 0 until size - 2) {
            for (row in size - 1 downTo column + 2) {
                val entry = h[row, column]
                if (entry.magnitude == 0.0) continue
                rotate(row - 1, column, size - 1, EigenRotation(h[row - 1, column], entry))
                h.clear(row, column)
            }
        }
    }

    private fun schur() {
        var end = size - 1
        var iterations = 0
        while (end > 0) {
            var start = end
            while (start > 0) {
                val pair = h[start, start].magnitude + h[start - 1, start - 1].magnitude
                if (h[start, start - 1].magnitude <= tolerance * maxOf(pair, PINE_MATRIX_EPSILON)) {
                    h.clear(start, start - 1)
                    break
                }
                start--
            }
            if (start == end) {
                end--
                iterations = 0
                continue
            }
            if (++iterations > 80) args.error("矩阵特征值分解未收敛")
            val bottom = h[end, end]
            val shift = if (iterations % 16 == 0) {
                bottom + Complex(0.75, 0.4375) * h[end, end - 1].magnitude
            } else {
                val previous = h[end - 1, end - 1]
                val center = (bottom + previous) * 0.5
                val halfDifference = (previous - bottom) * 0.5
                val radius = (halfDifference * halfDifference + h[end - 1, end] * h[end, end - 1]).sqrt()
                val upper = center + radius
                val lower = center - radius
                if ((upper - bottom).magnitude <= (lower - bottom).magnitude) upper else lower
            }
            for (row in start until end) {
                val first = row == start
                val column = if (first) start else row - 1
                val a = if (first) h[row, row] - shift else h[row, column]
                rotate(row, column, minOf(end, row + 2), EigenRotation(a, h[row + 1, column]))
                if (!first) h.clear(row + 1, column)
            }
        }
    }

    private fun rotate(row: Int, fromColumn: Int, throughRow: Int, rotation: EigenRotation) {
        charge(size - fromColumn + throughRow + 1 + if (basis == null) 0 else size)
        h.left(row, fromColumn, rotation)
        h.right(row, throughRow, rotation)
        basis?.right(row, size - 1, rotation)
    }

    private fun schurRoots(): List<Root> {
        val values = List(size) { h[it, it] }
        val used = BooleanArray(size)
        return buildList {
            for (index in values.indices.sortedBy { values[it].real }) {
                if (used[index]) continue
                val root = values[index]
                if (abs(root.imag) <= tolerance) {
                    add(Root(index, Complex(root.real), false))
                } else {
                    val paired = values.indices.filter { !used[it] && it != index && values[it].imag * root.imag < 0.0 }
                        .minByOrNull { (values[it] - root.conjugate()).magnitude }
                        ?: args.error("矩阵特征值分解未得到共轭对")
                    used[paired] = true
                    val positive = if (root.imag > 0.0) index else paired
                    add(Root(positive, values[positive], true))
                }
                used[index] = true
            }
        }
    }

    fun eigenvalues(): List<Double> = if (!finite) List(size) { Double.NaN } else buildList(size) {
        for (root in roots) {
            val value = root.value.real * scale
            add(value)
            if (root.paired) add(value)
        }
    }

    fun eigenvectors(): DoubleArray {
        if (!finite) return DoubleArray(size * size) { Double.NaN }
        val q = requireNotNull(basis)
        val result = DoubleArray(size * size)
        var column = 0
        for (root in roots) {
            pineMatrixWork(size.toLong() * size + root.index.toLong() * root.index / 2, charge)
            val x = Array(size) { Complex.ZERO }
            x[root.index] = Complex(1.0)
            for (row in root.index - 1 downTo 0) {
                var value = Complex.ZERO
                for (k in row + 1..root.index) value -= h[row, k] * x[k]
                val divisor = h[row, row] - root.value
                x[row] = if (divisor.magnitude > tolerance) value / divisor else value * (1 / tolerance)
                val largest = x[row].magnitude
                if (largest > 1e50) for (k in row..root.index) x[k] = x[k] * (1 / largest)
            }
            val vector = Array(size) { row ->
                var value = Complex.ZERO
                for (k in 0..root.index) value += q[row, k] * x[k]
                value
            }
            val reference = vector.maxByOrNull { it.magnitude } ?: Complex(1.0)
            val norm = if (root.paired) reference.magnitude else sqrt(vector.sumOf { it.magnitude * it.magnitude })
            val phase = if (root.paired) reference.conjugate() * (-1 / reference.magnitude)
                else if (reference.magnitude > 0.0) reference.conjugate() * (1 / reference.magnitude) else Complex(1.0)
            for (row in 0 until size) {
                val entry = vector[row] * phase * (1 / norm)
                result[row * size + column] = entry.real
                if (root.paired) result[row * size + column + 1] = entry.imag
            }
            column += if (root.paired) 2 else 1
        }
        return result
    }
}
