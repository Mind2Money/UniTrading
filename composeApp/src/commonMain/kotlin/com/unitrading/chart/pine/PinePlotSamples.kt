package com.unitrading.chart.pine

/**
 * A plot is written in bar order. A checkpoint shares completed pages, including the
 * partial page at the end. Either branch must acquire its own page before writing again.
 * Published snapshots also carry the show_last boundary, without erasing history.
 */
internal class PinePlotSamples private constructor(
    val size: Int, private val pages: Array<Page?>, val firstVisible: Int,
) {
    constructor(size: Int) : this(size, arrayOfNulls(pageCount(size)), 0)

    private class Page {
        val values = DoubleArray(PAGE_SIZE) { Double.NaN }
        val colors = arrayOfNulls<Int>(PAGE_SIZE)
        var finiteCount = 0

        fun duplicate(count: Int = PAGE_SIZE) = Page().also {
            values.copyInto(it.values, endIndex = count)
            colors.copyInto(it.colors, endIndex = count)
            it.finiteCount = if (count == PAGE_SIZE) finiteCount else (0 until count).count { i -> values[i].isFinite() }
        }
    }

    // Flatten only when explicitly requested. Style copies share the same snapshot.
    private var exportedValues: DoubleArray? = null
    private var exportedColors: Array<Int?>? = null
    val values: DoubleArray get() = exportedValues ?: DoubleArray(size) { get(it) }.also { exportedValues = it }
    val colors: Array<Int?> get() = exportedColors ?: Array(size) { color(it) }.also { exportedColors = it }

    private var owned = -1
    val lastIndex: Int get() = size - 1

    fun write(index: Int, value: Double, color: Int?) {
        require(index in 0 until size)
        exportedValues = null
        exportedColors = null
        val pageIndex = index / PAGE_SIZE
        if (owned != pageIndex) {
            pages[pageIndex] = pages[pageIndex]?.duplicate() ?: Page()
            owned = pageIndex
        }
        val page = pages[pageIndex]!!
        val slot = index % PAGE_SIZE
        if (page.values[slot].isFinite() != value.isFinite()) page.finiteCount += if (value.isFinite()) 1 else -1
        page.values[slot] = value
        page.colors[slot] = color
    }

    fun checkpoint(nextSize: Int = size, first: Int = firstVisible): PinePlotSamples {
        owned = -1
        val next = pages.copyOf(pageCount(nextSize))
        // A later expansion of a truncated checkpoint must not reveal a discarded suffix.
        if (nextSize < size && nextSize % PAGE_SIZE != 0) {
            next[next.lastIndex] = next.last()?.duplicate(nextSize % PAGE_SIZE)
        }
        return PinePlotSamples(nextSize, next, first.coerceIn(0, nextSize))
    }

    operator fun get(index: Int): Double {
        if (index < firstVisible || index >= size) return Double.NaN
        return pages[index / PAGE_SIZE]?.values?.get(index % PAGE_SIZE) ?: Double.NaN
    }

    fun color(index: Int): Int? {
        if (index < firstVisible || index >= size) return null
        return pages[index / PAGE_SIZE]?.colors?.get(index % PAGE_SIZE)
    }

    fun lastFinite(from: Int = lastIndex): Int {
        var i = minOf(from, lastIndex)
        while (i >= firstVisible) {
            val start = i / PAGE_SIZE * PAGE_SIZE
            val page = pages[i / PAGE_SIZE]
            if (page != null && page.finiteCount > 0) {
                for (j in i downTo maxOf(start, firstVisible)) if (page.values[j - start].isFinite()) return j
            }
            i = start - 1
        }
        return -1
    }

    fun firstFinite(from: Int): Int {
        var i = maxOf(from, firstVisible)
        while (i < size) {
            val start = i / PAGE_SIZE * PAGE_SIZE
            val page = pages[i / PAGE_SIZE]
            if (page != null && page.finiteCount > 0) {
                for (j in i until minOf(start + PAGE_SIZE, size)) if (page.values[j - start].isFinite()) return j
            }
            i = start + PAGE_SIZE
        }
        return -1
    }

    private companion object {
        const val PAGE_SIZE = 128
        fun pageCount(size: Int) = (size + PAGE_SIZE - 1) / PAGE_SIZE
    }
}
