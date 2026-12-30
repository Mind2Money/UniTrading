package com.unitrading.chart.pine

private const val PAGE = 128
private fun pageCount(size: Int) = (size + PAGE - 1) / PAGE

/**
 * The outer directory and the data pages have separate ownership. Publishing a result
 * normally shares both. The first subsequent write on either branch copies the directory
 * and one data page. No locks are needed: each worker writes only its own branch.
 */
private interface OutputPage<P> {
    fun duplicate(count: Int): P
}

private class OutputPages<P : OutputPage<P>>(
    val size: Int, private var pages: Array<P?>, private var shared: Boolean = false,
) {
    private var owned = -1

    operator fun get(index: Int): P? = pages[index / PAGE]

    inline fun edit(index: Int, create: () -> P): P {
        require(index in 0 until size)
        val at = index / PAGE
        if (owned != at) {
            if (shared) {
                pages = pages.copyOf()
                shared = false
            }
            pages[at] = pages[at]?.duplicate(PAGE) ?: create()
            owned = at
        }
        return pages[at]!!
    }

    fun checkpoint(nextSize: Int): OutputPages<P> {
        owned = -1
        val count = pageCount(nextSize)
        val truncate = nextSize < size && nextSize % PAGE != 0
        if (count == pages.size && !truncate) {
            shared = true
            return OutputPages(nextSize, pages, true)
        }
        val next = pages.copyOf(count)
        // Discard the tail even when the view subsequently grows within the same page.
        if (truncate) next[next.lastIndex] = next.last()?.duplicate(nextSize % PAGE)
        return OutputPages(nextSize, next)
    }
}

/** A tint with a shorter show_last can temporarily hide an earlier, longer-lived tint. */
private class Tint(val color: Int, val through: Int, val below: Tint?)

private class ColorPage : OutputPage<ColorPage> {
    val values = arrayOfNulls<Int>(PAGE)
    var temporary: Array<Tint?>? = null
    override fun duplicate(count: Int) = ColorPage().also {
        values.copyInto(it.values, endIndex = count)
        temporary?.let { t -> it.temporary = t.copyInto(arrayOfNulls(PAGE), endIndex = count) }
    }
}

/** Empty backgrounds don't need even a page directory. All flat exports are on demand. */
internal class PineColorSamples private constructor(
    val size: Int, private var pages: OutputPages<ColorPage>?, private val firstVisible: Int,
    private var lastSolid: Int, private var latestExpiry: Int,
) {
    constructor(size: Int) : this(size, null, 0, -1, -1)
    constructor(values: Array<Int?>) : this(values.size) {
        values.forEachIndexed { i, color -> if (color != null) write(i, color) }
    }

    val indices get() = firstVisible until size
    val lastIndex get() = size - 1
    val hasColor get() = lastSolid >= firstVisible || latestExpiry >= size
    private var exported: Array<Int?>? = null
    val colors get() = exported ?: Array(size) { get(it) }.also { exported = it }

    operator fun get(index: Int): Int? {
        if (index < firstVisible || index >= size) return null
        val page = pages?.get(index) ?: return null
        val slot = index % PAGE
        var tint = page.temporary?.get(slot)
        while (tint != null) {
            if (tint.through >= size) return tint.color
            tint = tint.below
        }
        return page.values[slot]
    }

    fun write(index: Int, color: Int?, through: Int = Int.MAX_VALUE) {
        if (color == null && pages?.get(index) == null) return
        exported = null
        val directory = pages ?: OutputPages<ColorPage>(size, arrayOfNulls(pageCount(size))).also { pages = it }
        val page = directory.edit(index) { ColorPage() }
        val slot = index % PAGE
        if (color != null && through != Int.MAX_VALUE) {
            val temporary = page.temporary ?: arrayOfNulls<Tint>(PAGE).also { page.temporary = it }
            var previous = temporary[slot]
            while (previous != null && previous.through <= through) previous = previous.below
            temporary[slot] = Tint(color, through, previous)
            latestExpiry = maxOf(latestExpiry, through)
        } else {
            page.temporary?.set(slot, null)
            page.values[slot] = color
            if (color != null) lastSolid = maxOf(lastSolid, index)
            else if (lastSolid == index) recount()
        }
    }

    private fun recount() {
        lastSolid = -1
        latestExpiry = -1
        for (index in indices) {
            val page = pages?.get(index) ?: continue
            val slot = index % PAGE
            if (page.values[slot] != null) lastSolid = index
            var tint = page.temporary?.get(slot)
            while (tint != null) {
                latestExpiry = maxOf(latestExpiry, tint.through)
                tint = tint.below
            }
        }
    }

    fun checkpoint(nextSize: Int = size, first: Int = firstVisible): PineColorSamples {
        val copy = PineColorSamples(nextSize, pages?.checkpoint(nextSize), first.coerceIn(0, nextSize), lastSolid, latestExpiry)
        if (pages != null && (nextSize < size || first != firstVisible && latestExpiry >= 0)) copy.recount()
        return copy
    }
}

private class CandlePage : OutputPage<CandlePage> {
    val opens = DoubleArray(PAGE) { Double.NaN }
    val highs = DoubleArray(PAGE) { Double.NaN }
    val lows = DoubleArray(PAGE) { Double.NaN }
    val closes = DoubleArray(PAGE) { Double.NaN }
    val colors = arrayOfNulls<Int>(PAGE)
    val wicks = arrayOfNulls<Int>(PAGE)
    val borders = arrayOfNulls<Int>(PAGE)

    override fun duplicate(count: Int) = CandlePage().also {
        opens.copyInto(it.opens, endIndex = count)
        highs.copyInto(it.highs, endIndex = count)
        lows.copyInto(it.lows, endIndex = count)
        closes.copyInto(it.closes, endIndex = count)
        colors.copyInto(it.colors, endIndex = count)
        wicks.copyInto(it.wicks, endIndex = count)
        borders.copyInto(it.borders, endIndex = count)
    }
}

/** A candle's seven channels always change together, so they share a single directory. */
internal class PineCandleSamples private constructor(
    private val pages: OutputPages<CandlePage>, val firstVisible: Int,
) {
    constructor(size: Int) : this(OutputPages(size, arrayOfNulls(pageCount(size))), 0)
    val size get() = pages.size
    private fun page(i: Int) = if (i in firstVisible until size) pages[i] else null

    fun open(i: Int) = page(i)?.opens?.get(i % PAGE) ?: Double.NaN
    fun high(i: Int) = page(i)?.highs?.get(i % PAGE) ?: Double.NaN
    fun low(i: Int) = page(i)?.lows?.get(i % PAGE) ?: Double.NaN
    fun close(i: Int) = page(i)?.closes?.get(i % PAGE) ?: Double.NaN
    fun color(i: Int) = page(i)?.colors?.get(i % PAGE)
    fun wickColor(i: Int) = page(i)?.wicks?.get(i % PAGE)
    fun borderColor(i: Int) = page(i)?.borders?.get(i % PAGE)

    private var opensCache: DoubleArray? = null
    val opens get() = opensCache ?: DoubleArray(size) { open(it) }.also { opensCache = it }
    private var highsCache: DoubleArray? = null
    val highs get() = highsCache ?: DoubleArray(size) { high(it) }.also { highsCache = it }
    private var lowsCache: DoubleArray? = null
    val lows get() = lowsCache ?: DoubleArray(size) { low(it) }.also { lowsCache = it }
    private var closesCache: DoubleArray? = null
    val closes get() = closesCache ?: DoubleArray(size) { close(it) }.also { closesCache = it }
    private var colorsCache: Array<Int?>? = null
    val colors get() = colorsCache ?: Array(size) { color(it) }.also { colorsCache = it }
    private var wickColorsCache: Array<Int?>? = null
    val wickColors get() = wickColorsCache ?: Array(size) { wickColor(it) }.also { wickColorsCache = it }
    private var borderColorsCache: Array<Int?>? = null
    val borderColors get() = borderColorsCache ?: Array(size) { borderColor(it) }.also { borderColorsCache = it }

    fun write(i: Int, open: Double, high: Double, low: Double, close: Double, color: Int?, wick: Int?, border: Int?) {
        opensCache = null
        highsCache = null
        lowsCache = null
        closesCache = null
        colorsCache = null
        wickColorsCache = null
        borderColorsCache = null
        val p = pages.edit(i) { CandlePage() }
        val slot = i % PAGE
        p.opens[slot] = open
        p.highs[slot] = high
        p.lows[slot] = low
        p.closes[slot] = close
        p.colors[slot] = color
        p.wicks[slot] = wick
        p.borders[slot] = border
    }

    fun checkpoint(nextSize: Int = size, first: Int = firstVisible) =
        PineCandleSamples(pages.checkpoint(nextSize), first.coerceIn(0, nextSize))
}

private class AlertPage : OutputPage<AlertPage> {
    val values = BooleanArray(PAGE)
    override fun duplicate(count: Int) = AlertPage().also { values.copyInto(it.values, endIndex = count) }
}

internal class PineAlertSamples private constructor(private val pages: OutputPages<AlertPage>) {
    constructor(size: Int) : this(OutputPages(size, arrayOfNulls(pageCount(size))))
    val lastIndex get() = pages.size - 1
    private var exported: BooleanArray? = null
    val values get() = exported ?: BooleanArray(pages.size) { get(it) }.also { exported = it }

    operator fun get(index: Int): Boolean = index in 0 until pages.size && pages[index]?.values?.get(index % PAGE) == true
    fun write(index: Int, value: Boolean) {
        if (get(index) == value) return
        exported = null
        pages.edit(index) { AlertPage() }.values[index % PAGE] = value
    }
    fun checkpoint(nextSize: Int = pages.size) = PineAlertSamples(pages.checkpoint(nextSize))
}
