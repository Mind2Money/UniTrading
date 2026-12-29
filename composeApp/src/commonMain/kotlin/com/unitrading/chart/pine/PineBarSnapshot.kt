package com.unitrading.chart.pine

import com.unitrading.broker.Candle

/**
 * Input lists are the immutable publications of the market feed. Keep their identity so
 * several charts can reuse one comparison. Only retain the preceding raw list and token,
 * never a linked history of snapshots. Workers perform the comparison on first demand.
 */
internal class PineBarSnapshot private constructor(
    private val revision: Revision, private val start: Int, override val size: Int,
) : AbstractList<Candle>(), RandomAccess {
    private class Revision(val bars: List<Candle>, previous: List<Candle>?, val parent: Any?) {
        val token = Any()
        val firstChange: Int by lazy {
            if (previous == null) 0 else {
                val stop = minOf(previous.size, bars.size)
                var i = 0
                while (i < stop && previous[i] == bars[i]) i++
                i
            }
        }
        val ordered by lazy { (1 until bars.size).all { bars[it - 1].timeMs < bars[it].timeMs } }
    }

    constructor(bars: List<Candle>, previous: PineBarSnapshot? = null) :
        this(Revision(bars, previous?.revision?.bars?.takeIf { it.size <= bars.size },
            previous?.revision?.token), 0, bars.size)

    internal val retainedRows: Int get() = revision.bars.size
    val cacheable: Boolean get() = start == 0 && revision.bars.size == size

    val strictlyOrdered: Boolean get() = revision.ordered || (start != 0 || size != revision.bars.size) &&
        (1 until size).all { this[it - 1].timeMs < this[it].timeMs }

    fun wraps(raw: List<Candle>) = revision.bars === raw && start == 0 && raw.size == size

    /** The displayed input has not changed since this result was calculated. */
    fun displayOffset(raw: List<Candle>): Int? {
        val bars = revision.bars
        if (bars === raw) return start
        if (bars is PineWarmBars && start + size > bars.extra &&
            (bars.displayed === raw || (bars.displayed as? PineBarSnapshot)?.wraps(raw) == true))
            return start - bars.extra
        return null
    }

    override fun get(index: Int): Candle {
        if (index !in indices) throw IndexOutOfBoundsException("$index of $size")
        return revision.bars[start + index]
    }

    override fun subList(fromIndex: Int, toIndex: Int): PineBarSnapshot {
        if (fromIndex < 0 || toIndex > size) throw IndexOutOfBoundsException()
        require(fromIndex <= toIndex)
        return if (fromIndex == 0 && toIndex == size) this
            else PineBarSnapshot(revision, start + fromIndex, toIndex - fromIndex)
    }

    fun matches(previous: PineBarSnapshot, end: Int): Boolean? {
        if (start != previous.start) return null
        if (revision === previous.revision) return true
        if (revision.parent !== previous.revision.token) return null
        val first = revision.firstChange
        // A repair before a sliced window says nothing about the contents of the slice.
        return if (first < start) null else first >= start + end
    }

    override fun equals(other: Any?): Boolean {
        if (other === this) return true
        if (other !is PineBarSnapshot) return super.equals(other)
        if (size != other.size || lastOrNull() != other.lastOrNull()) return false
        return matches(other, size) ?: other.matches(this, size) ?: super.equals(other)
    }

    override fun hashCode(): Int = super.hashCode()
}

/** Versions can be skipped by a busy worker. Never guess from endpoints or a hash. */
internal fun pineSamePrefix(before: List<Candle>, after: List<Candle>, endExclusive: Int): Boolean {
    if (endExclusive !in 0..minOf(before.size, after.size)) return false
    if (before === after || endExclusive == 0) return true
    if (before is PineBarSnapshot && after is PineBarSnapshot)
        after.matches(before, endExclusive)?.let { return it }
    return (0 until endExclusive).all { before[it] == after[it] }
}

/** Warm-up rows are strictly older than the first displayed candle. No history is copied. */
internal class PineWarmBars(private val older: List<Candle>, val displayed: List<Candle>) : AbstractList<Candle>(), RandomAccess {
    val extra = older.size
    override val size = extra + displayed.size
    override fun get(index: Int) = if (index < extra) older[index] else displayed[index - extra]
}
